// SPDX-License-Identifier: GPL-3.0-only
package com.tvdrama.player.data.source.hongguo

import android.content.Context
import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 匿名播放设备注册、持久化与 CookieJar 会话管理。
 * 移植自 hongguo-open-player/src/server/native/{playback-device.js, device-session.js}。
 */
class HongguoDeviceManager(
    context: Context,
    private val gson: Gson = Gson()
) {
    data class DeviceIdentity(
        val deviceId: String,
        val iid: String,
        val cdid: String,
        val cookie: String,
        val createdAt: Long
    ) {
        fun key(): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest("$deviceId:$iid:$cdid".toByteArray(Charsets.UTF_8))
            return HongguoSigners.bytesToHexLower(digest).take(12)
        }
    }

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val mutex = Mutex()
    private val rng = SecureRandom()

    @Volatile
    private var currentDevice: DeviceIdentity? = null

    private val cookieStore = ConcurrentHashMap<String, MutableMap<String, Cookie>>()

    fun clearCookies() {
        cookieStore.clear()
    }

    /** 按域名维护的 CookieJar，自动丢弃一次性 ttreq */
    val cookieJar: CookieJar = object : CookieJar {

        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            val hostKey = rootDomain(url.host)
            val bucket = cookieStore.getOrPut(hostKey) { ConcurrentHashMap() }
            val now = System.currentTimeMillis()
            for (cookie in cookies) {
                if (cookie.name.equals("ttreq", ignoreCase = true)) continue
                if (cookie.expiresAt <= now) {
                    bucket.remove(cookie.name)
                } else {
                    bucket[cookie.name] = cookie
                }
            }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            // 设备注册请求不携带旧设备的 install_id，避免服务端返回旧设备 ID
            if (url.encodedPath.contains("/service/2/device_register")) return emptyList()
            val now = System.currentTimeMillis()
            val result = mutableListOf<Cookie>()
            val hostKey = rootDomain(url.host)
            val bucket = cookieStore[hostKey]
            if (bucket != null) {
                val it = bucket.entries.iterator()
                while (it.hasNext()) {
                    val entry = it.next()
                    if (entry.value.expiresAt <= now) {
                        it.remove()
                    } else if (entry.value.matches(url)) {
                        result += entry.value
                    }
                }
            }
            if (result.isEmpty()) {
                val dev = currentDevice ?: loadPersisted()
                if (dev != null) {
                    parseCookiePairs(dev.cookie, hostKey).forEach { result += it }
                }
            }
            return result
        }

        private fun rootDomain(host: String): String {
            val lower = host.lowercase()
            return when {
                lower.endsWith("fqnovel.com") -> "fqnovel.com"
                lower.endsWith("snssdk.com") -> "snssdk.com"
                else -> lower
            }
        }

        private fun parseCookiePairs(raw: String, domain: String): List<Cookie> {
            if (raw.isBlank()) return emptyList()
            return raw.split(';').mapNotNull { part ->
                val idx = part.indexOf('=')
                if (idx <= 0) return@mapNotNull null
                val k = part.substring(0, idx).trim()
                val v = part.substring(idx + 1).trim()
                if (k.isEmpty() || k.equals("ttreq", ignoreCase = true)) return@mapNotNull null
                runCatching {
                    Cookie.Builder().name(k).value(v).domain(domain).path("/").build()
                }.getOrNull()
            }
        }
    }

    fun getCurrentDeviceOrNull(): DeviceIdentity? {
        currentDevice?.let { return it }
        val loaded = loadPersisted()
        if (loaded != null && loaded.deviceId != DEFAULT_VERIFIED_DEVICE.deviceId) {
            currentDevice = loaded
            return loaded
        }
        return loaded
    }

    suspend fun getOrRegisterDevice(httpClient: OkHttpClient): DeviceIdentity {
        currentDevice?.let { return it }
        return mutex.withLock {
            currentDevice?.let { return@withLock it }
            val loaded = loadPersisted()
            if (loaded != null && loaded.deviceId != DEFAULT_VERIFIED_DEVICE.deviceId) {
                currentDevice = loaded
                return@withLock loaded
            }
            val registered = runCatching { registerOnline(httpClient) }.getOrNull()
            val resolved = registered ?: DEFAULT_VERIFIED_DEVICE
            currentDevice = resolved
            if (registered != null) savePersisted(resolved)
            resolved
        }
    }

    suspend fun rotateDevice(httpClient: OkHttpClient): DeviceIdentity = mutex.withLock {
        clearCookies()
        val registered = registerOnline(httpClient)
        currentDevice = registered
        savePersisted(registered)
        registered
    }

    private suspend fun registerOnline(httpClient: OkHttpClient): DeviceIdentity = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val cdid = UUID.randomUUID().toString()
        val openudidBytes = ByteArray(8).also { rng.nextBytes(it) }

        val customObj = JsonObject().apply {
            addProperty("account_region_src", "fallback")
            addProperty("account_region", "cn")
            addProperty("host_bit", 64)
            addProperty("dragon_device_type", "phone")
        }
        val headerObj = JsonObject().apply {
            addProperty("display_name", "红果免费短剧")
            addProperty("update_version_code", 74332)
            addProperty("manifest_version_code", 74332)
            addProperty("app_version_minor", "7.4.3.32")
            addProperty("aid", 8662)
            addProperty("channel", "update_64")
            addProperty("package", "com.phoenix.read")
            addProperty("app_version", "7.4.3.32")
            addProperty("version_code", 74332)
            addProperty("sdk_version", "3.7.0-rc.34-fanqie-xiaoshuo")
            addProperty("sdk_target_version", 29)
            addProperty("git_hash", "3a88f4e")
            addProperty("os", "Android")
            addProperty("os_version", "16")
            addProperty("os_api", 36)
            addProperty("device_model", "25053RT47C")
            addProperty("device_brand", "Redmi")
            addProperty("device_manufacturer", "Redmi")
            addProperty("cpu_abi", "arm64-v8a")
            addProperty("release_build", "b5e187f")
            addProperty("density_dpi", 520)
            addProperty("display_density", "mdpi")
            addProperty("resolution", "1280x2772")
            addProperty("language", "zh")
            addProperty("timezone", 8)
            addProperty("access", "wifi")
            addProperty("not_request_sender", 0)
            addProperty("carrier", "CHINA MOBILE")
            addProperty("mcc_mnc", "46000")
            addProperty("rom", "eng.root.20231116.160340")
            addProperty("rom_version", "W528JS release-keys")
            addProperty("cdid", cdid)
            addProperty("sig_hash", "56a962410c494bbaf0b58dba20cae56f")
            addProperty("openudid", HongguoSigners.bytesToHexLower(openudidBytes))
            addProperty("clientudid", UUID.randomUUID().toString())
            add("ipv6_list", com.google.gson.JsonArray())
            addProperty("region", "CN")
            addProperty("tz_name", "Asia/Shanghai")
            addProperty("tz_offset", 28800)
            addProperty("sim_region", "cn")
            add("sim_serial_number", com.google.gson.JsonArray())
            addProperty("oaid_may_support", false)
            addProperty("req_id", UUID.randomUUID().toString())
            addProperty("device_platform", "android")
            add("custom", customObj)
            addProperty("pre_installed_channel", "")
            addProperty("apk_first_install_time", now)
            addProperty("is_system_app", 0)
            addProperty("sdk_flavor", "china")
            addProperty("guest_mode", 0)
        }
        val payloadObj = JsonObject().apply {
            addProperty("magic_tag", "ss_app_log")
            add("header", headerObj)
            addProperty("_gen_time", now)
        }

        val compressed = gzip(gson.toJson(payloadObj).toByteArray(Charsets.UTF_8))
        val random32 = ByteArray(32).also { rng.nextBytes(it) }
        val h1 = HongguoSigners.sha512(random32)
        val derived = HongguoSigners.sha512(h1 + KDF_SALT)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(derived.copyOfRange(0, 16), "AES"),
            IvParameterSpec(derived.copyOfRange(16, 32))
        )
        val plaintext = HongguoSigners.sha512(compressed) + compressed
        val encrypted = cipher.doFinal(plaintext)
        val bodyBytes = REGISTER_MAGIC + random32 + encrypted

        var lastErr: Throwable? = null
        for (attempt in 0 until 3) {
            try {
                val req = Request.Builder()
                    .url(REGISTER_URL)
                    .post(bodyBytes.toRequestBody("application/octet-stream;tt-data=a".toMediaType()))
                    .header("User-Agent", PLAYBACK_UA)
                    .header("Accept", "application/json")
                    .header("log-encode-type", "gzip")
                    .header("x-ss-dp", "8662")
                    .header("x-ss-req-ticket", now.toString())
                    .header("x-vc-bdturing-sdk-version", "4.0.3.cn")
                    .header("lc", "101")
                    .header("sdk-version", "2")
                    .header("passport-sdk-version", "5051452")
                    .header("x-neptune", "-8|50:51:59:30:40:47:49:39")
                    .header("x-ss-stub", HongguoSigners.md5UpperHex(bodyBytes))
                    .build()

                httpClient.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful || raw.isBlank()) {
                        throw IllegalStateException("设备注册失败 HTTP ${resp.code}")
                    }
                    val guarded = guardBigIds(raw, listOf("device_id", "install_id"))
                    val obj = gson.fromJson(guarded, JsonObject::class.java)
                    val deviceId = extractId(obj, "device_id")
                    val iid = extractId(obj, "install_id")
                    if (deviceId.isEmpty() || iid.isEmpty()) {
                        throw IllegalStateException("设备注册返回无效 ID")
                    }
                    val setCookies = resp.headers("Set-Cookie")
                    val cookie = sanitizeCookie(
                        setCookies.map { it.substringBefore(';').trim() }.joinToString("; "),
                        iid
                    )
                    Log.i(TAG, "匿名设备注册成功: device_id=$deviceId, iid=$iid")
                    return@withContext DeviceIdentity(
                        deviceId = deviceId,
                        iid = iid,
                        cdid = cdid,
                        cookie = cookie,
                        createdAt = System.currentTimeMillis()
                    )
                }
            } catch (e: Throwable) {
                lastErr = e
                if (attempt < 2) delay(250L * (attempt + 1))
            }
        }
        throw lastErr ?: IllegalStateException("匿名设备注册失败")
    }

    private fun extractId(obj: JsonObject?, name: String): String {
        if (obj == null) return ""
        val strEl = obj.get("${name}_str") ?: obj.get(name) ?: return ""
        if (strEl.isJsonNull) return ""
        val s = runCatching { strEl.asString.trim() }.getOrDefault("")
        return if (Regex("^\\d{1,30}$").matches(s) && s.any { it in '1'..'9' }) s else ""
    }

    private fun sanitizeCookie(raw: String, fallbackIid: String): String {
        val clean = raw.split(';')
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.lowercase().startsWith("ttreq=") }
            .joinToString("; ")
        return clean.ifEmpty { "store-region=cn-bj; store-region-src=did; install_id=$fallbackIid" }
    }

    private fun loadPersisted(): DeviceIdentity? {
        val did = prefs.getString("device_id", null)?.trim().orEmpty()
        val iid = prefs.getString("iid", null)?.trim().orEmpty()
        val cdid = prefs.getString("cdid", null)?.trim().orEmpty()
        if (!Regex("^\\d{10,30}$").matches(did) || !Regex("^\\d{10,30}$").matches(iid) || cdid.isEmpty()) {
            return null
        }
        val cookie = sanitizeCookie(prefs.getString("cookie", "").orEmpty(), iid)
        val createdAt = prefs.getLong("created_at", System.currentTimeMillis())
        return DeviceIdentity(did, iid, cdid, cookie, createdAt)
    }

    private fun savePersisted(device: DeviceIdentity) {
        prefs.edit()
            .putString("device_id", device.deviceId)
            .putString("iid", device.iid)
            .putString("cdid", device.cdid)
            .putString("cookie", device.cookie)
            .putLong("created_at", device.createdAt)
            .apply()
    }

    companion object {
        private const val TAG = "HongguoDevice"
        private const val PREFS_NAME = "hongguo_device_identity"
        private const val REGISTER_URL =
            "https://log5-applog-lf.fqnovel.com/service/2/device_register/?tt_data=a&cronet_version=8d40f833_2026-03-03&ttnet_version=4.2.243.31-douyin&use_store_region_cookie=1"
        private val REGISTER_MAGIC = HongguoSigners.hexToBytes("746305100000")
        private val KDF_SALT = HongguoSigners.hexToBytes(
            "4dd4c2e6b83162090e52b3c7a6733ba41cb2462b829ab58a196b39db57177524f49baf7f08e8d68d26a72e37c1a95a2f1f05a51892aef2949732b62a38aadd58"
        )
        const val PLAYBACK_UA =
            "com.phoenix.read/74332 (Linux; U; Android 16; zh_CN; 25053RT47C; Build/BP2A.250605.031.A3; Cronet/TTNetVersion:04657795 2026-01-23 QuicVersion:c67e9834 2025-09-08)"

        val DEFAULT_VERIFIED_DEVICE = DeviceIdentity(
            deviceId = "1624456208323876",
            iid = "1624456208327972",
            cdid = "91d56f7e-c027-4ce9-9a3c-229d59a13c3b",
            cookie = "install_id=1624456208327972; store-region=cn-bj; store-region-src=did",
            createdAt = 1794307248831L
        )

        internal fun gzip(input: ByteArray): ByteArray {
            val bos = ByteArrayOutputStream()
            GZIPOutputStream(bos).use { it.write(input) }
            return bos.toByteArray()
        }

        internal fun guardBigIds(raw: String, keys: List<String>): String {
            if (keys.isEmpty()) return raw
            val pattern = Regex("(\"(?:${keys.joinToString("|")})\"\\s*:\\s*)(\\d{16,})")
            return pattern.replace(raw, "$1\"$2\"")
        }
    }
}
