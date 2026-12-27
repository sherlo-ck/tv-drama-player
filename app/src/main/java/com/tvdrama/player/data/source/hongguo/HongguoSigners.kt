// SPDX-License-Identifier: GPL-3.0-only
package com.tvdrama.player.data.source.hongguo

import android.util.Base64
import java.io.ByteArrayOutputStream
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 统一移植自 hongguo-open-player/src/server/native/{playback-signature.js, v5-sign.js, app-source.js}：
 * 1) PlaybackSignature: 551 Argus/Ladon 签名（用于 video_tab 播放取址）
 * 2) V5Signer: mobileV5 签名（用于 video_detail/v1 分集详情）
 * 3) V3Signer: v3 Gorgon/Helios/Medusa 签名（用于 App 分类/榜单与 App 搜索）
 */
object HongguoSigners {

    private val rng = SecureRandom()
    private val processNonce: String = randomUrlSafeBase64(18)
    private val processStarted: Long = System.currentTimeMillis()

    // -------------------- 通用字节/哈希/编码工具 --------------------

    private fun randomUrlSafeBase64(byteCount: Int): String {
        val raw = ByteArray(byteCount)
        rng.nextBytes(raw)
        return Base64.encodeToString(raw, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    internal fun base64Encode(data: ByteArray): String =
        Base64.encodeToString(data, Base64.NO_WRAP)

    internal fun base64Decode(text: String): ByteArray =
        Base64.decode(text, Base64.DEFAULT)

    internal fun hexToBytes(hex: String): ByteArray {
        val clean = hex.replace(" ", "").trim()
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            out[i] = ((Character.digit(clean[i * 2], 16) shl 4) or
                Character.digit(clean[i * 2 + 1], 16)).toByte()
        }
        return out
    }

    internal fun bytesToHexLower(data: ByteArray): String {
        val hex = "0123456789abcdef"
        val sb = StringBuilder(data.size * 2)
        for (b in data) {
            val v = b.toInt() and 0xFF
            sb.append(hex[v ushr 4]).append(hex[v and 0x0F])
        }
        return sb.toString()
    }

    internal fun bytesToHexUpper(data: ByteArray): String = bytesToHexLower(data).uppercase()

    internal fun md5Bytes(data: ByteArray): ByteArray =
        MessageDigest.getInstance("MD5").digest(data)

    internal fun md5UpperHex(data: ByteArray): String = bytesToHexUpper(md5Bytes(data))

    internal fun md5LowerHex(data: ByteArray): String = bytesToHexLower(md5Bytes(data))

    internal fun sha512(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-512").digest(data)

    internal fun sha256(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(data)

    private fun rol32(value: Int, count: Int): Int {
        val n = count and 31
        return if (n == 0) value else (value shl n) or (value ushr (32 - n))
    }

    private fun ror32(value: Int, count: Int): Int {
        val n = count and 31
        return if (n == 0) value else (value ushr n) or (value shl (32 - n))
    }

    private fun rol64(value: Long, bits: Int): Long {
        val n = bits and 63
        return if (n == 0) value else (value shl n) or (value ushr (64 - n))
    }

    private fun ror64(value: Long, bits: Int): Long {
        val n = bits and 63
        return if (n == 0) value else (value ushr n) or (value shl (64 - n))
    }

    private fun le32(value: Int): ByteArray = byteArrayOf(
        (value and 0xFF).toByte(),
        ((value ushr 8) and 0xFF).toByte(),
        ((value ushr 16) and 0xFF).toByte(),
        ((value ushr 24) and 0xFF).toByte()
    )

    private fun be32(value: Int): ByteArray = byteArrayOf(
        ((value ushr 24) and 0xFF).toByte(),
        ((value ushr 16) and 0xFF).toByte(),
        ((value ushr 8) and 0xFF).toByte(),
        (value and 0xFF).toByte()
    )

    private fun le64(value: Long): ByteArray = ByteArray(8) { i ->
        ((value ushr (i * 8)) and 0xFFL).toByte()
    }

    private fun readU32LE(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xFF) or
            ((data[offset + 1].toInt() and 0xFF) shl 8) or
            ((data[offset + 2].toInt() and 0xFF) shl 16) or
            ((data[offset + 3].toInt() and 0xFF) shl 24)

    private fun readU32BE(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 24) or
            ((data[offset + 1].toInt() and 0xFF) shl 16) or
            ((data[offset + 2].toInt() and 0xFF) shl 8) or
            (data[offset + 3].toInt() and 0xFF)

    private fun readU64LE(data: ByteArray, offset: Int): Long {
        var acc = 0L
        for (i in 0 until 8) {
            acc = acc or ((data[offset + i].toLong() and 0xFFL) shl (i * 8))
        }
        return acc
    }

    private fun writeU32LE(dst: ByteArray, offset: Int, value: Int) {
        dst[offset] = (value and 0xFF).toByte()
        dst[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        dst[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        dst[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    private fun writeU32BE(dst: ByteArray, offset: Int, value: Int) {
        dst[offset] = ((value ushr 24) and 0xFF).toByte()
        dst[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        dst[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        dst[offset + 3] = (value and 0xFF).toByte()
    }

    private fun writeU64LE(dst: ByteArray, offset: Int, value: Long) {
        for (i in 0 until 8) {
            dst[offset + i] = ((value ushr (i * 8)) and 0xFFL).toByte()
        }
    }

    private fun concat(vararg arrays: ByteArray): ByteArray {
        val total = arrays.sumOf { it.size }
        val out = ByteArray(total)
        var pos = 0
        for (a in arrays) {
            System.arraycopy(a, 0, out, pos, a.size)
            pos += a.size
        }
        return out
    }

    private fun pad16(data: ByteArray): ByteArray {
        val pad = 16 - (data.size % 16)
        val out = ByteArray(data.size + pad)
        System.arraycopy(data, 0, out, 0, data.size)
        for (i in data.size until out.size) out[i] = pad.toByte()
        return out
    }

    private fun xorBytes(a: ByteArray, b: ByteArray): ByteArray =
        ByteArray(a.size) { i -> (a[i].toInt() xor b[i % b.size].toInt()).toByte() }

    private fun bxor(a: ByteArray, b: ByteArray): ByteArray {
        val len = minOf(a.size, b.size)
        return ByteArray(len) { i -> (a[i].toInt() xor b[i].toInt()).toByte() }
    }

    private fun zigzag(value: Long): Long = if (value < 0L) ((-value) * 2L - 1L) else (value * 2L)

    private fun varintUnsigned(value: Long): ByteArray {
        var n = value
        val out = ByteArrayOutputStream(10)
        while ((n and 0x7FL.inv()) != 0L) {
            out.write(((n and 0x7FL) or 0x80L).toInt())
            n = n ushr 7
        }
        out.write((n and 0x7FL).toInt())
        return out.toByteArray()
    }

    private fun varint32(value: Long): ByteArray = varintUnsigned(value and 0xFFFFFFFFL)

    /** 模仿 JS `encodeURIComponent` + `replace(/[!'()]/g, %XX)` 编码语义 */
    internal fun pythonUrlEncode(values: Map<String, String>): String {
        fun encodeComponent(raw: String): String {
            val encoded = URLEncoder.encode(raw, "UTF-8")
                .replace("+", "%20")
                .replace("%2A", "*")
                .replace("%7E", "~")
            val sb = StringBuilder(encoded.length)
            for (ch in encoded) {
                when (ch) {
                    '!' -> sb.append("%21")
                    '\'' -> sb.append("%27")
                    '(' -> sb.append("%28")
                    ')' -> sb.append("%29")
                    else -> sb.append(ch)
                }
            }
            return sb.toString()
        }
        return values.entries.joinToString("&") { (k, v) -> "${encodeComponent(k)}=${encodeComponent(v)}" }
    }

    private fun queryParam(query: String, name: String): String? {
        for (part in query.split('&')) {
            val at = part.indexOf('=')
            val rawKey = if (at < 0) part else part.substring(0, at)
            val key = runCatching { URLDecoder.decode(rawKey, "UTF-8") }.getOrDefault(rawKey)
            if (key == name) {
                val rawVal = if (at < 0) "" else part.substring(at + 1)
                return runCatching { URLDecoder.decode(rawVal, "UTF-8") }.getOrDefault(rawVal)
            }
        }
        return null
    }

    private fun aesCbcNoPadding(key: ByteArray, iv: ByteArray, plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(plaintext)
    }

    // -------------------- 轻量 ProtoBuf 编码器 --------------------

    private class ProtoBuilder {
        private val out = ByteArrayOutputStream()

        fun putVarint32(tag: Int, value: Long): ProtoBuilder {
            out.write(varint32(tag.toLong() shl 3))
            out.write(varint32(value))
            return this
        }

        fun putVarint(tag: Int, value: Long): ProtoBuilder {
            out.write(varintUnsigned(tag.toLong() shl 3))
            out.write(varintUnsigned(value))
            return this
        }

        fun putSint(tag: Int, value: Long): ProtoBuilder {
            out.write(varintUnsigned(tag.toLong() shl 3))
            out.write(varintUnsigned(zigzag(value)))
            return this
        }

        fun putFloat(tag: Int, value: Float): ProtoBuilder {
            out.write(varintUnsigned((tag.toLong() shl 3) or 5L))
            val b = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(value).array()
            out.write(b)
            return this
        }

        fun putBytes(tag: Int, bytes: ByteArray): ProtoBuilder {
            if (bytes.isEmpty()) return this
            out.write(varintUnsigned((tag.toLong() shl 3) or 2L))
            out.write(varintUnsigned(bytes.size.toLong()))
            out.write(bytes)
            return this
        }

        fun putBytesAllowEmpty(tag: Int, bytes: ByteArray): ProtoBuilder {
            out.write(varint32((tag.toLong() shl 3) or 2L))
            out.write(varint32(bytes.size.toLong()))
            out.write(bytes)
            return this
        }

        fun putUtf8(tag: Int, value: String): ProtoBuilder {
            if (value.isEmpty()) return this
            return putBytes(tag, value.toByteArray(Charsets.UTF_8))
        }

        fun putUtf8AllowEmpty(tag: Int, value: String): ProtoBuilder =
            putBytesAllowEmpty(tag, value.toByteArray(Charsets.UTF_8))

        fun toBytes(): ByteArray = out.toByteArray()
    }

    // ==================== 1. 551 播放签名 (playback-signature.js) ====================

    object Playback551 {
        private const val LICENSE_ID = 1611921764L
        private val SIGN_KEY = hexToBytes("fc78e0a9657a0c748ce51559903ccf03510e51d3cff232d71343e88a321c5304")
        private val AES_KEY = hexToBytes("d31e3718288a1027baab59f146a09a9c")
        private val AES_IV = hexToBytes("ea180a0336ed352fcd24e4d50018ae54")
        private val MAGIC8 = hexToBytes("f2f7fcfff2f7fcff")
        private val TAIL9 = hexToBytes("eafb2cfe8568519154")

        private fun simonKeyExpansion(key: LongArray): LongArray {
            val expanded = LongArray(72)
            for (i in 0 until 4) expanded[i] = key[i]
            for (i in 4 until 72) {
                var tmp = ror64(expanded[i - 1], 3) xor expanded[i - 3]
                tmp = tmp xor ror64(tmp, 1)
                val bit = (0x3dc94c3a046d678bL ushr ((i - 4) % 62)) and 1L
                expanded[i] = expanded[i - 4].inv() xor tmp xor bit xor 3L
            }
            return expanded
        }

        private fun simonEncrypt(left: Long, right: Long, key: LongArray): Pair<Long, Long> {
            var x = left
            var y = right
            for (roundKey in simonKeyExpansion(key)) {
                val prev = y
                y = x xor (rol64(y, 1) and rol64(y, 8)) xor rol64(y, 2) xor roundKey
                x = prev
            }
            return x to y
        }

        private fun argusBodyHash(stubHex: String): ByteArray {
            if (stubHex.isEmpty()) return Sm3.digest(ByteArray(16)).copyOfRange(0, 6)
            val bytes = if (Regex("^(?:[a-fA-F\\d]{2})+$").matches(stubHex)) hexToBytes(stubHex) else ByteArray(0)
            return Sm3.digest(bytes).copyOfRange(0, 6)
        }

        private fun argusQueryHash(query: String): ByteArray =
            Sm3.digest(if (query.isNotEmpty()) query.toByteArray(Charsets.UTF_8) else ByteArray(16)).copyOfRange(0, 6)

        private fun argusSign(
            query: String,
            stubHex: String,
            ts: Long,
            aid: Long,
            licenseId: Long,
            deviceId: String,
            installId: String,
            randField: Int
        ): String {
            val sub15 = ProtoBuilder()
                .putVarint32(1, 1)
                .putVarint32(2, 1)
                .putVarint32(3, 1)
                .putVarint32(7, 0xc792ecccL)
                .toBytes()
            val sub23 = ProtoBuilder()
                .putUtf8AllowEmpty(1, "NX551J")
                .putVarint32(2, 8196)
                .putVarint32(4, 0x80e0d800L)
                .toBytes()

            val bean = ProtoBuilder()
                .putVarint32(1, 1077940818L)
                .putVarint32(2, 2L)
                .putVarint32(3, randField.toLong())
                .putUtf8AllowEmpty(4, (if (aid == 0L) 1967L else aid).toString())
                .putUtf8AllowEmpty(5, deviceId)
                .putUtf8AllowEmpty(6, (if (licenseId == 0L) LICENSE_ID else licenseId).toString())
                .putUtf8AllowEmpty(7, queryParam(query, "version_name") ?: "")
                .putUtf8AllowEmpty(8, "v04.04.05-ov-android")
                .putVarint32(9, 134744640L)
                .putBytesAllowEmpty(10, ByteArray(8))
                .putVarint32(11, 0L)
                .putVarint32(12, ts shl 1)
                .putBytesAllowEmpty(13, argusBodyHash(stubHex))
                .putBytesAllowEmpty(14, argusQueryHash(query))
                .putBytesAllowEmpty(15, sub15)
                .putUtf8AllowEmpty(16, installId)
                .putUtf8AllowEmpty(20, "none")
                .putVarint32(21, 738L)
                .putBytesAllowEmpty(23, sub23)
                .putVarint32(25, 2L)
                .toBytes()

            val protobuf = pad16(bean)
            val keyWords = LongArray(4) { i -> readU64LE(SIGN_KEY, i * 8) }
            val blocks = ByteArray(protobuf.size)
            var at = 0
            while (at < protobuf.size) {
                val (l, r) = simonEncrypt(readU64LE(protobuf, at), readU64LE(protobuf, at + 8), keyWords)
                writeU64LE(blocks, at, l)
                writeU64LE(blocks, at + 8, r)
                at += 16
            }
            val framed = concat(MAGIC8, blocks, TAIL9)
            for (i in 8 until framed.size) {
                framed[i] = (framed[i].toInt() xor MAGIC8[i % 8].toInt()).toByte()
            }
            framed.reverse()
            val padded = pad16(concat(framed, "ao".toByteArray(Charsets.US_ASCII)))
            val encrypted = aesCbcNoPadding(AES_KEY, AES_IV, padded)
            return base64Encode(concat(byteArrayOf(0xf2.toByte(), 0x81.toByte()), encrypted))
        }

        private fun ladonEncrypt(ts: Long, licenseId: Long, aid: Long, randomBytes: ByteArray): String {
            val aidText = aid.toString()
            val digestHex = md5LowerHex(concat(randomBytes, aidText.toByteArray(Charsets.UTF_8)))
            val ascii = digestHex.toByteArray(Charsets.US_ASCII)
            val words = LongArray(4) { i -> readU64LE(ascii, i * 8) }
            val table = LongArray(35)
            table[0] = words[0]
            val queue = ArrayDeque<Long>()
            queue.addLast(words[2])
            queue.addLast(words[3])
            var b0 = words[0]
            var b8 = words[1]
            for (i in 0 until 34) {
                var x8 = (ror64(b8, 8) + b0) xor i.toLong()
                queue.addLast(x8)
                x8 = x8 xor rol64(b0, 3)
                table[i + 1] = x8
                b0 = x8
                b8 = queue.removeFirst()
            }
            val input = pad16("$ts-$licenseId-$aidText".toByteArray(Charsets.US_ASCII))
            val out = ByteArray(input.size)
            var at = 0
            while (at < input.size) {
                var a = readU64LE(input, at)
                var b = readU64LE(input, at + 8)
                for (i in 0 until 34) {
                    b = table[i] xor (a + ror64(b, 8))
                    a = b xor rol64(a, 3)
                }
                writeU64LE(out, at, a)
                writeU64LE(out, at + 8, b)
                at += 16
            }
            return base64Encode(concat(randomBytes, out))
        }

        fun signPlayer(query: String, ts: Long, body: ByteArray? = null): Map<String, String> {
            val aidVal = queryParam(query, "aid")
            val aid = aidVal?.toLongOrNull() ?: 1967L
            val stub = if (body != null && body.isNotEmpty()) md5LowerHex(body) else ""
            val randField = rng.nextInt()
            val ladonRandom = ByteArray(4).also { rng.nextBytes(it) }
            val deviceId = queryParam(query, "device_id") ?: ""

            val headers = linkedMapOf(
                "x-ss-req-ticket" to (ts * 1000L).toString(),
                "x-khronos" to ts.toString(),
                "x-ladon" to ladonEncrypt(ts, LICENSE_ID, aid, ladonRandom),
                "x-argus" to argusSign(query, stub, ts, aid, LICENSE_ID, deviceId, "", randField)
            )
            if (stub.isNotEmpty()) headers["x-ss-stub"] = stub
            return headers
        }
    }

    // ==================== 2. 共享哈希/混淆原语 (v3 & v5) ====================

    private val HASH_TABLE = intArrayOf(
        0xebb64faf.toInt(), 0x7aadcc2, 0xcf3187bf.toInt(), 0xe01138ff.toInt(),
        0x6d0bfcff, 0x5a30a3be, 0xb41ad638.toInt(), 0x34180eb8,
        0xf233eb6f.toInt(), 0xb1a584cc.toInt(), 0xccc30dc7.toInt(), 0x47d1db51,
        0xd55653de.toInt(), 0x70a84fa1, 0x57473c12, 0xf76f0288.toInt(),
        0x2c077f0a, 0xda0dcad0.toInt(), 0xfbb86f6c.toInt(), 0xfdc4cf00.toInt(),
        0x688a020d, 0xe676c6a6.toInt(), 0x8cd6338b.toInt(), 0x1a3c8d0e,
        0xcce8b06b.toInt(), 0x6ad0ed0b, 0xa0522717.toInt(), 0xdc71ac83.toInt(),
        0x2285db71, 0xd5b4dda6.toInt(), 0x736f8650, 0x6560306c,
        0x617ce2a6, 0xe423417e.toInt(), 0xa40e143, 0x544e4032,
        0x88dffb2a.toInt(), 0x716c1ae0, 0x4c467a88, 0x5b23bb3,
        0xe1d0b866.toInt(), 0xbaa3dcb8.toInt(), 0xae3374d3.toInt(), 0xc3381a50.toInt(),
        0x1702f75b, 0xfe6da368.toInt(), 0xf0b4cf48.toInt(), 0x4e0ffbb8,
        0x72aad10d, 0x26c53a3d, 0xf2bce0f6.toInt(), 0xb4557581.toInt(),
        0x4a257fdd, 0x8c3182a2.toInt(), 0xab0b3b86.toInt(), 0x3d5dfb14,
        0x4f103634, 0xd37b52d7.toInt(), 0x444eff16, 0xeb0a33d1.toInt(),
        0x6ca86f6e, 0x284ba7, 0x8387cfa, 0x5fb37586
    )

    private fun getIv(iv: Int, data: ByteArray): Int {
        var value = iv
        for (i in data.indices) {
            val d = data[i].toInt() and 0xFF
            value = if ((i and 1) == 0) {
                (value ushr 4) xor value xor (value shl 6) xor d
            } else {
                ((value ushr 7) xor value xor (d or (value shl 12))).inv()
            }
        }
        return value
    }

    private fun sumMd5(data: ByteArray): Int {
        var check = 0x20220420
        for (i in 0 until 12) {
            val d = data[i].toInt() and 0xFF
            val temp = if ((i and 1) == 0) (check ushr 3) xor check else (check ushr 5) xor check
            check = if ((i and 1) == 0) d xor (check shl 7) else d or (check shl 11)
            if ((i and 1) != 0) check = check.inv()
            check = check xor temp
        }
        return (check or 4) xor 0x1000000
    }

    private fun xmxor(data: ByteArray, key: ByteArray): ByteArray {
        val encoded = ByteArray(data.size)
        for (i in data.indices) {
            val at = (i * 4) and 28
            val d0 = key[at].toInt() and 0xFF
            val d1 = key[at + 1].toInt() and 0xFF
            val b = data[i].toInt() and 0xFF
            var d2 = (((b shl 4) or (b ushr 4)) and 0xFF) + d0
            d2 = d2.inv() xor d1
            d2 = (((d2 and 0xFF) shl 3) or ((d2 and 0xFF) ushr 5)) and 0xFF
            d2 = (d2 + d1) and 0xFF
            d2 = (d2 xor d0) and 0xFF
            encoded[data.size - i - 1] = (d2.inv() and 0xFF).toByte()
        }
        val last = (encoded[encoded.size - 1].toInt() and 0xFF) xor (encoded[encoded.size - 2].toInt() and 0xFF)
        val first = encoded[0].toInt() and 0xFF
        encoded[0] = ((last.inv() + first) and 0xFF).toByte()
        encoded[1] = (((encoded[0].toInt() and 0xFF) xor (encoded[encoded.size - 1].toInt() and 0xFF) xor 254) +
            (encoded[1].toInt() and 0xFF)).toByte()
        val e1 = encoded[1].toInt() and 0xFF
        val e1Rot = ((e1 shl 3) or (e1 ushr 5)) and 0xFF
        encoded[2] = (((encoded[2].toInt() and 0xFF) + ((last - first) xor e1Rot xor 2)) and 0xFF).toByte()
        for (i in 0 until encoded.size - 4) {
            val e2 = encoded[i + 2].toInt() and 0xFF
            val temp = (((e2 shl 3) or (e2 ushr 5)) and 0xFF) xor (encoded[i + 1].toInt() and 0xFF) xor (i + 3)
            encoded[i + 3] = ((temp.inv() + (encoded[i + 3].toInt() and 0xFF)) and 0xFF).toByte()
        }
        encoded[encoded.size - 1] = ((encoded[encoded.size - 1].toInt() and 0xFF) xor (encoded[encoded.size - 2].toInt() and 0xFF)).toByte()
        var sum = 0
        for (i in 0 until encoded.size - 1) sum += encoded[i + 1].toInt() and 0xFF
        encoded[0] = ((((encoded[0].toInt() and 0xFF) xor (encoded[1].toInt() and 0xFF)) + sum) and 0xFF).toByte()
        return encoded
    }

    private fun keyHash(signKey: ByteArray, random: Int): Pair<ByteArray, ByteArray> {
        val hash = Sm3.digest(concat(signKey, le32(random), signKey))
        val d1 = (random ushr 16) and 0xFF
        var d2 = ((d1 shl 11) or (random ushr 24)) xor (d1 ushr 5) xor d1
        d2 = d2.inv()
        return hash to le32(d2)
    }

    private fun aesMix(rows: Array<IntArray>) {
        fun xt(x: Int): Int = ((x shl 1) xor (if ((x and 128) != 0) 0x1b else 0)) and 0xFF
        for (i in 0 until 4) {
            val t = rows[0][i] xor rows[1][i] xor rows[2][i] xor rows[3][i]
            val u = rows[0][i]
            rows[0][i] = (rows[0][i] xor t xor xt(rows[0][i] xor rows[1][i])) and 0xFF
            rows[1][i] = (rows[1][i] xor t xor xt(rows[1][i] xor rows[2][i])) and 0xFF
            rows[2][i] = (rows[2][i] xor t xor xt(rows[2][i] xor rows[3][i])) and 0xFF
            rows[3][i] = (rows[3][i] xor t xor xt(rows[3][i] xor u)) and 0xFF
        }
    }

    private fun matrix4x4(bytes: ByteArray): Array<IntArray> =
        Array(4) { i -> IntArray(4) { j -> bytes[i * 4 + j].toInt() and 0xFF } }

    private fun flat4x4(rows: Array<IntArray>): ByteArray {
        val out = ByteArray(16)
        for (i in 0 until 4) for (j in 0 until 4) out[i * 4 + j] = (rows[i][j] and 0xFF).toByte()
        return out
    }

    // ==================== 3. V5 签名 (v5-sign.js，用于 video_detail/v1) ====================

    object V5Signer {
        private val V5_MAGIC = hexToBytes("2d4b4fca49750d433fb5ae2c226dcc56")
        private const val V5_LICENSE = "646637794"
        private val V5_SIGN_KEY = hexToBytes("b23c2a470a20d105dc3f8c4438f8272ed46d6c89ffdcdedd5108698d26e9489d")
        private val V5_SBOX = hexToBytes(
            "53290fe9e51f316f90f74a7e034d367784ab49237cd0135cdc632c322fd3be0e2624a417ecd9151a7ff64f60730a87f9445ec6ada2f865d22b696c4188f24c0d" +
                "f37b75510b939f6bc2fe6883e68bc8c722181ba0bdb08c9871b50c9a16b46eea8eed20ba4b8a14e0fcf1468dbbef05a93e5a9d7dcf06898635c1fd99f5de287a" +
                "80c594daaab19b6279fbd75070cb52eb2555c456e39e7839853874e2f0013ac0b64742d8ca10e4b79c955de8b843ce4ed464a6a72ed508091c92e7b3eedd1e1d" +
                "d12afac321618fa3d65f9167c982f43d66a53c6a1997585b346dbf9672ff37cdbc073b2dae11453304df00815476b2a13fccdb30b957a8acafe1274002485912" +
                "38922563e36406d37a24100b7902a028044e218453c2a399199c9d13dc40c55ba67e502273850ebdc1a2e2188b8f2d9e3cb909b8c46a2a9f4a6dd93007eafa65" +
                "b7b3a881aa908cc74f0ad76bbbb58617c37012ca05a469fd44e62eecf1e4272ce860c0ae5eadf99b20d8f0234174006f3f110d7657d01645d4eff8f71471cbfe" +
                "1cb2f52648727bf3c9de55153e031b4d61757db63dbf7782eeafe9018a8891362fb14759ac32bab03b349aeb5a377c5156be4c8dfbe13a684bda39cf836697c8" +
                "94545fe0f2491acea9fc6252f4ff1e0fe72bd2df6e67a7f635e5bcc6d1a5dd951d89960887a18eb40c785cdb1f80ed42299333ab98cdd67f316cd54346585dcc" +
                "d759fb722789b08807cc0fda293f7e5e1819bb0353517020b31d3d00374952bea2c421e862040a9ec892a05b266b7a0d0cc316f483b81af39715657ffe32ad8d" +
                "e0c13077646035236ee5363e5f900e9a7cf850a81cd9960b6df73317226f99eaa6fff15cec34acb98246639b918ab2851466a7cdfc4ad1b52c2ae95a58d3734e" +
                "47ddd5b7560193f644ef9c408b7dee39b4d6aabf4de761e3252d4c7ba3843187745d55e6a5db05d42b45caed43c0c5d0b64bfa9d94a4a9d8f2f0e1a108dcfd28" +
                "8fd2bc1fc7bd675412138169cb09249875ba3b68cfb11180afae104fc9789571c6dfce02413886796ae21e3c488cc21b9f423a066c2eabf98e2fdeeb5776e4f5" +
                "d09a515ba58cbbab3e37b09fd4f6d9244df80512e84cd7956be301cf64f1429d58577cc241f3a2c655144f81aaf95a4e108da894b38970561ae9002619fbbac9" +
                "1fa922ed202bfc62cb08e0de2a7f3631435f8b47c8a3c563b4db4071ce74c46da6fa696a9e282d1e825d663b93bfd56c48dce1884bb10fccea063929f746443f" +
                "d830a4232e53da21a1f2d1bdfebc3a02c10a1b8ad31d04fd616590d272ac737e98eb33af60528716bee78ec0ee8699031177277d9cff32542c67caf5f4459168" +
                "1335ae0e178f3409a7803db83892dde5b9b7f0c750e24aef077badd678a09b850b84ec1597e4963cb5e675df1c0d6fb618496ecd76c35c798325590c2fb27a5e"
        )

        private fun ivOf(query: ByteArray, body: ByteArray, ts: Int): Int =
            getIv(getIv(getIv(0x20230928, query), body), le32(ts))

        private fun branchV5(queryString: String, body: ByteArray?, ts: Int): Int {
            val query = Sm3.digest(queryString.toByteArray(Charsets.UTF_8))
            val digest = if (body != null) md5Bytes(body) else ByteArray(16)
            return if ((ivOf(query, digest, ts) and 15) == 12) 0 else 1
        }

        private fun hashF13V5(query: ByteArray, body: ByteArray, ts: Int): ByteArray {
            val low = ivOf(query, body, ts) and 15
            require(low == 12) { "v5 hash branch unsupported: $low" }
            val ivV1 = 0x9d4a97c2.toInt()
            val count = ivV1 + ts
            val tt = IntArray(HASH_TABLE.size) { idx -> ror32(HASH_TABLE[idx], count + 1) }
            val shift = (count + 2) and 7
            val seed = intArrayOf(0xfa, 0x45, 0x61, 0xd7)
            val pad = ByteArray(4) { i -> (((seed[i] or (seed[i] shl 8)) ushr shift) and 0xFF).toByte() }
            val data = concat(query, body, le32(ts), pad, hexToBytes("00000000000001a0"))
            val di = IntArray(data.size / 4 + 112)
            val baseLen = data.size / 4
            for (i in 0 until baseLen) di[i] = readU32BE(data, i * 4)
            var di0 = di[0]
            for (i in 0 until 112) {
                val x = di[i + 1]
                val y = di[i + 14]
                val r1 = rol32(x, 14) xor rol32(x, 25) xor (x ushr 3)
                val r2 = rol32(y, 13) xor rol32(y, 15) xor (y ushr 10)
                di[baseLen + i] = di0 + di[i + 9] + r1 + r2
                di0 = x
            }
            val rawInit = intArrayOf(
                0x7aba4fc8, 0x67166507, 0x6403fa00, 0x340f512f,
                984304912, 3005047866L.toInt(), 2874125293L.toInt(), 2152413264L.toInt()
            )
            val initial = IntArray(8) { i -> ror32(rawInit[i], count) }
            val d = initial.copyOf()
            val chosen = intArrayOf(96, 1, 3, 4, 0, 6, 5, 2, 0, 7, 7)
            for (i in 0 until chosen[0]) {
                val base = ivV1 + i
                val n1 = ((d[chosen[3]] xor d[chosen[4]]) and d[chosen[1]]) xor d[chosen[3]]
                val n2 = rol32(d[chosen[1]], 26) xor rol32(d[chosen[1]], 21) xor rol32(d[chosen[1]], 7)
                val n4 = di[base and 127] + n1 + n2 + tt[base and 63] + d[chosen[5]]
                val n5 = rol32(d[chosen[2]], 30) xor rol32(d[chosen[2]], 19) xor rol32(d[chosen[2]], 10)
                val n6 = (d[chosen[2]] and d[chosen[6]]) or ((d[chosen[2]] or d[chosen[6]]) and d[chosen[7]])
                val old = d[chosen[9]]
                val lastElem = d[7]
                for (k in 7 downTo 1) d[k] = d[k - 1]
                d[0] = lastElem
                d[chosen[10]] = n5 + n6 + n4
                d[chosen[8]] = old + n4
            }
            val ret = ByteArray(32)
            for (i in 0 until 8) writeU32BE(ret, i * 4, d[i] + initial[i])
            val folded = bxor(ret.copyOfRange(0, 16), ret.copyOfRange(16, 32))
            val check = sumMd5(folded) or 0x20
            return concat(folded, le32(check))
        }

        private class AesV3V5(key: ByteArray, khronos: Int) {
            private val word = khronos and 3
            private val box = V5_SBOX.copyOfRange(word * 256, (word + 1) * 256)
            private val con = arrayOf(
                intArrayOf(2, 0, 3, 1),
                intArrayOf(1, 3, 2, 0),
                intArrayOf(3, 2, 1, 0),
                intArrayOf(2, 3, 1, 0)
            )[word]
            private val order = arrayOf(
                intArrayOf(0, 9, 14, 15, 4, 13, 2, 7, 8, 1, 6, 3, 12, 5, 10, 11),
                intArrayOf(0, 9, 14, 11, 4, 13, 2, 3, 8, 1, 6, 15, 12, 5, 10, 7),
                intArrayOf(0, 9, 14, 3, 4, 13, 2, 15, 8, 1, 6, 11, 12, 5, 10, 7),
                intArrayOf(0, 9, 14, 15, 4, 13, 2, 3, 8, 1, 6, 11, 12, 5, 10, 7)
            )[word]
            private val keys: Array<IntArray>

            init {
                val initVal = intArrayOf(
                    0xbbb5de72.toInt(), 0xd4638d5b.toInt(), 0x92a5f73b.toInt(), 0x89f8a1c9.toInt()
                )[word]
                val initial = ByteArray(16)
                for (i in 0 until 4) writeU32LE(initial, i * 4, initVal)
                val expanded = concat(xorBytes(initial, key), ByteArray(32))
                var rounds = 8
                for (i in 4 until 12) {
                    val at = 4 * (i - 1)
                    var a = expanded[at].toInt() and 0xFF
                    var b = expanded[at + 1].toInt() and 0xFF
                    var c = expanded[at + 2].toInt() and 0xFF
                    var d = expanded[at + 3].toInt() and 0xFF
                    if ((i and 3) == 0) {
                        val t = ((initVal shr (rounds and 24)) xor (box[b].toInt() and 0xFF)) and 0xFF
                        b = box[c].toInt() and 0xFF
                        c = box[d].toInt() and 0xFF
                        d = box[a].toInt() and 0xFF
                        a = t
                    }
                    rounds += 2
                    expanded[at + 4] = (a xor (expanded[at - 12].toInt() and 0xFF)).toByte()
                    expanded[at + 5] = (b xor (expanded[at - 11].toInt() and 0xFF)).toByte()
                    expanded[at + 6] = (c xor (expanded[at - 10].toInt() and 0xFF)).toByte()
                    expanded[at + 7] = (d xor (expanded[at - 9].toInt() and 0xFF)).toByte()
                }
                keys = Array(12) { i -> IntArray(4) { j -> expanded[i * 4 + j].toInt() and 0xFF } }
            }

            private fun addCon(rows: Array<IntArray>, sliceOffset: Int) {
                for (i in 0 until 4) for (j in 0 until 4) rows[i][j] = rows[i][j] xor keys[sliceOffset + i][con[j]]
            }

            private fun sub(rows: Array<IntArray>) {
                for (i in 0 until 4) for (j in 0 until 4) rows[i][j] = box[rows[i][j]].toInt() and 0xFF
                val before = Array(4) { i -> rows[i].copyOf() }
                for (i in 0 until 4) rows[i] = before[con[i]].copyOf()
            }

            private fun shift(rows: Array<IntArray>) {
                val b = flat4x4(rows)
                for (i in 0 until 16) rows[i / 4][i % 4] = b[order[i]].toInt() and 0xFF
            }

            private fun shiftCon(rows: Array<IntArray>) {
                val old = Array(4) { i -> rows[i].copyOf() }
                for (i in 0 until 4) rows[i] = IntArray(4) { j -> old[i][con[j]] }
            }

            private fun block(value: ByteArray): ByteArray {
                val rows = matrix4x4(value)
                addCon(rows, 0)
                for (round in 1 until 3) {
                    sub(rows)
                    shift(rows)
                    if (round == 1) {
                        shiftCon(rows)
                        aesMix(rows)
                    }
                    addCon(rows, round * 4)
                }
                for (i in 0 until 4) for (j in 0 until 4) rows[i][j] = rows[i][j] xor keys[4 + i][j]
                return flat4x4(rows)
            }

            fun encrypt(source: ByteArray, iv: ByteArray): ByteArray {
                require(source.size >= 248) { "v5 AesV3 source too short" }
                val wire = intArrayOf(6, 5, 3, 4, 2, 7, 1, 0)
                val compact = intArrayOf(1, 7, 3, 6, 2, 0, 4, 5)
                val plaintext = ByteArray(32)
                for (i in 0 until 31) {
                    var acc = 0
                    for (j in 0 until 8) {
                        acc = acc or ((((source[i * 8 + j].toInt() and 0xFF) ushr wire[j]) and 1) shl compact[j])
                    }
                    plaintext[i] = acc.toByte()
                }
                plaintext[31] = 1
                val first = block(xorBytes(plaintext.copyOfRange(0, 16), iv))
                val key = concat(first, block(xorBytes(plaintext.copyOfRange(16, 32), first)))
                val out = source.copyOf()
                for (i in 0 until 31) {
                    val kv = key[i].toInt() and 0xFF
                    for (j in 0 until 8) {
                        val at = i * 8 + j
                        val cur = out[at].toInt() and 0xFF
                        val next = (cur and (1 shl wire[j]).inv()) or (((kv ushr compact[j]) and 1) shl wire[j])
                        out[at] = (next and 0xFF).toByte()
                    }
                }
                return concat(byteArrayOf(key[key.size - 1]), out)
            }
        }

        private val medusaCounter = AtomicLong(20L + (System.nanoTime() and 0x7FFFFFFFL) % 100L)

        private const val MEDUSA_DEVICE_STATUS = 369L
        private const val MEDUSA_UNSET_INT = 694367L
        private const val MEDUSA_NO_PERM_INT = -888888L
        private const val MEDUSA_INSTALL_ANCHOR = 1795440816000L
        private const val MEDUSA_PID = 4321L
        private const val MEDUSA_PPID = 1234L
        private const val MEDUSA_CLOCK18 = 766353820L
        private const val MEDUSA_CLOCK19 = 16L
        private const val MEDUSA_CLOCK20 = -1072050540L
        private const val MEDUSA_V5_JSON =
            """{"cmr":16777216,"cmr2":16777216,"un_h":2398682137,"vpn":0,"sts":27,"kd":0,"fkd":1963693275,"pd":1442983616,"lp":"2|520830913092|521433182354|2078052786776|1081701896","fl":"0|0|2523408538|2586339478|997724116|0|0|0|0|606600138","dyn":"","do":0,"tk":true}"""

        private fun buildMedusaV5DeviceBlock(
            deviceId: String,
            values: Map<String, String>,
            nowMs: Long
        ): ByteArray {
            val h = sha256("medusa-device\u0000$deviceId".toByteArray(Charsets.UTF_8))
            fun pick(idx: Int, mod: Long): Long =
                (readU32LE(h, idx * 4).toLong() and 0xFFFFFFFFL) % mod

            val storageTiers = floatArrayOf(106.83f, 108.57f, 229.36f, 233.91f, 487.62f)
            val memoryTiers = floatArrayOf(5.37f, 7.42f, 11.18f, 15.07f)
            val storageGb = storageTiers[pick(0, 5).toInt()] + pick(1, 400).toFloat() / 1000f
            val storageFreeGb = storageGb * (0.25f + pick(5, 500).toFloat() / 1000f)
            val memoryGb = memoryTiers[pick(2, 4).toInt()] + pick(3, 90).toFloat() / 1000f
            val memoryFreeGb = 0.35f + pick(6, 900).toFloat() / 1000f
            val dayMs = 24L * 60L * 60L * 1000L
            val installMs = MEDUSA_INSTALL_ANCHOR - dayMs - pick(4, 20L * dayMs)

            val model = values["device_type"].orEmpty().ifEmpty { "!notset!" }
            val brand = values["device_brand"].orEmpty().ifEmpty { "!notset!" }
            val osVersion = values["os_version"].orEmpty().ifEmpty { "!notset!" }

            return ProtoBuilder()
                .putSint(1, 1)
                .putUtf8(3, "8662")
                .putUtf8(4, deviceId)
                .putUtf8(5, "!notset!")
                .putUtf8(6, "!noperm!")
                .putSint(7, MEDUSA_NO_PERM_INT)
                .putSint(8, MEDUSA_NO_PERM_INT)
                .putSint(9, 2)
                .putSint(10, MEDUSA_NO_PERM_INT)
                .putUtf8(11, "!notset!")
                .putUtf8(12, "Asia/Shanghai,8")
                .putUtf8(13, "zh_CN")
                .putSint(14, 8)
                .putFloat(16, storageGb)
                .putFloat(17, storageFreeGb)
                .putFloat(18, memoryGb)
                .putFloat(19, memoryFreeGb)
                .putFloat(20, storageGb * 2f)
                .putFloat(21, storageFreeGb * 2f)
                .putUtf8(22, osVersion)
                .putSint(23, 60)
                .putSint(24, 10)
                .putSint(25, installMs)
                .putSint(26, processStarted + 540L)
                .putSint(27, installMs)
                .putSint(28, nowMs)
                .putSint(29, 1)
                .putUtf8(30, model)
                .putUtf8(31, brand)
                .putUtf8(32, "!notset!")
                .putUtf8(33, "!notset!")
                .putUtf8(34, "!notset!")
                .putUtf8(35, brand)
                .putUtf8(36, "!notset!")
                .putSint(38, 3)
                .putSint(40, processStarted)
                .toBytes()
        }

        private fun medusaV5(queryString: String, body: ByteArray?, ts: Int, values: Map<String, String>): String {
            val query = Sm3.digest(queryString.toByteArray(Charsets.UTF_8))
            val f13 = hashF13V5(query, if (body != null) md5Bytes(body) else ByteArray(16), ts)
            val flags = ByteArray(8)
            val tsLong = ts.toLong() and 0xFFFFFFFFL
            val msgRand = rng.nextInt().toLong() and 0xFFFFFFFFL
            val deviceId = values["device_id"].orEmpty()
            val version = values["version_name"].orEmpty().ifEmpty { "!notset!" }
            val channel = values["channel"].orEmpty().ifEmpty { "xiaomi_8662_64" }
            val uptime = (tsLong - processStarted / 1000L).coerceAtLeast(1L)
            val deviceInfo = buildMedusaV5DeviceBlock(deviceId, values, tsLong * 1000L + (msgRand % 1000L))
            val env = ProtoBuilder()
                .putSint(1, uptime)
                .putUtf8(6, "v04.10.03.04-bugfix")
                .putSint(7, MEDUSA_PID)
                .putUtf8(8, channel)
                .putBytes(12, deviceInfo)
                .putBytesAllowEmpty(13, ByteArray(0))
                .putUtf8(14, version)
                .putSint(15, MEDUSA_PPID)
                .putSint(18, tsLong + MEDUSA_CLOCK18)
                .putSint(19, tsLong + MEDUSA_CLOCK19)
                .putSint(20, tsLong + MEDUSA_CLOCK20)
                .toBytes()
            val sub15 = ProtoBuilder()
                .putSint(1, medusaCounter.incrementAndGet())
                .putSint(2, 5)
                .putSint(3, MEDUSA_UNSET_INT)
                .putSint(5, MEDUSA_UNSET_INT)
                .toBytes()
            val message = ProtoBuilder()
                .putBytes(1, V5_MAGIC)
                .putSint(2, 5)
                .putSint(3, msgRand)
                .putUtf8(4, "8662")
                .putUtf8(5, deviceId)
                .putUtf8(6, V5_LICENSE)
                .putUtf8(7, values["version_name"].orEmpty())
                .putUtf8(8, "v04.10.03-ml-android")
                .putSint(9, 0x040a0300L)
                .putBytes(10, flags)
                .putSint(12, tsLong)
                .putBytes(13, f13)
                .putBytes(14, query.copyOfRange(0, 6))
                .putBytes(15, sub15)
                .putSint(17, tsLong)
                .putUtf8(20, "none")
                .putSint(21, MEDUSA_DEVICE_STATUS)
                .putBytes(23, env)
                .putUtf8(24, MEDUSA_V5_JSON)
                .toBytes()

            val nonce = rng.nextInt()
            val (hash, seed) = keyHash(V5_SIGN_KEY, nonce)
            val transformed = concat(flags, xmxor(message, hash))
            transformed.reverse()
            for (i in transformed.indices) {
                transformed[i] = (transformed[i].toInt() xor seed[i.inv() and 3].toInt()).toByte()
            }
            val check = 0x18000001 or (((query[0].toInt() and 63) shl 14)) or (((f13[0].toInt() and 63) shl 8))
            val packed = concat(
                byteArrayOf(0xca.toByte()),
                le32(rng.nextInt()),
                le32(check),
                transformed,
                byteArrayOf(((nonce ushr 16) and 0xFF).toByte(), ((nonce ushr 24) and 0xFF).toByte())
            )
            val encrypted = AesV3V5(md5Bytes(V5_SIGN_KEY.copyOfRange(0, 16)), ts)
                .encrypt(packed, md5Bytes(V5_SIGN_KEY.copyOfRange(16, 32)))
            val prefix = concat(le32(5), V5_MAGIC)
            val tsBytes = le32(ts)
            for (i in prefix.indices) prefix[i] = (prefix[i].toInt() xor tsBytes[i and 3].toInt()).toByte()
            return base64Encode(
                concat(
                    prefix,
                    byteArrayOf((nonce and 0xFF).toByte(), ((nonce ushr 8) and 0xFF).toByte(), 0, 1),
                    encrypted
                )
            )
        }

        private fun heliosV5(ts: Long): String {
            val random = rng.nextInt()
            val digestHex = md5LowerHex(concat(le32(random), "8662".toByteArray(Charsets.US_ASCII)))
            val ascii = digestHex.toByteArray(Charsets.US_ASCII)
            val words = ArrayDeque<Long>()
            for (i in 0 until 4) words.addLast(readU64LE(ascii, i * 8))
            var b0 = words.removeFirst()
            var b8 = words.removeFirst()
            val table = LongArray(35)
            table[0] = b0
            for (i in 0 until 34) {
                var x8 = (ror64(b8, 8) + b0) xor i.toLong()
                words.addLast(x8)
                x8 = x8 xor ror64(b0, 61)
                table[i + 1] = x8
                b0 = x8
                b8 = words.removeFirst()
            }
            val pad = pad16("$ts-$V5_LICENSE-8662".toByteArray(Charsets.UTF_8))
            val out = ByteArray(pad.size)
            var at = 0
            while (at < pad.size) {
                var a = readU64LE(pad, at)
                var b = readU64LE(pad, at + 8)
                for (i in 0 until 34) {
                    b = table[i] xor (a + ror64(b, 8))
                    a = b xor ror64(a, 61)
                }
                writeU64LE(out, at, a)
                writeU64LE(out, at + 8, b)
                at += 16
            }
            return base64Encode(concat(le32(random), out))
        }

        fun signPlaybackV5(base: String, values: Map<String, String>, body: ByteArray?, nowMs: Long = System.currentTimeMillis()): SignedRequest {
            val ts = (nowMs / 1000L).toInt()
            for (offset in 0 until 1024) {
                val ticket = nowMs + offset
                val next = LinkedHashMap(values)
                next["_rticket"] = ticket.toString()
                val query = pythonUrlEncode(next)
                if (branchV5(query, body, ts) != 0) continue
                val url = "$base?$query"
                val headers = linkedMapOf(
                    "x-khronos" to (ts.toLong() and 0xFFFFFFFFL).toString(),
                    "x-helios" to heliosV5(ts.toLong() and 0xFFFFFFFFL),
                    "x-medusa" to medusaV5(query, body, ts, next)
                )
                if (body != null) {
                    headers["Content-Type"] = "application/json; charset=utf-8"
                    headers["x-ss-stub"] = md5UpperHex(body)
                }
                return SignedRequest(url = url, headers = headers, body = body)
            }
            throw IllegalStateException("无法生成 v5 播放签名")
        }
    }

    // ==================== 4. V3 签名 (app-source.js，用于目录/榜单/App 搜索) ====================

    object V3Signer {
        private val SBOX = base64Decode(
            "+n0Ia5xZs0sEXznQOEqRmQBnpiCf9U2Ccybu3xhmgzOAAxn72f6uqqmwUsYL83klTni0NqxdGieeiNu9PGPsSRXBMB/cuFbUbM3KCUPINaPvHvSW0vwOcnuUhNHqRVpiAj/TEoE0K91+5ijypUYTATsh9mE3KSoN7Yyvv51cuyR2D3XkU4nhmI2xmmVwT1RMWKtub4sjxAcRDLrPoKSO2AU9FLLadMPX577Wf95IFj6FkKFVt3dCIsmGUC4X+WQxLJvxbRxEaOPpqJOXyzJX6+Vxaq3AzMfF/WAdoi1Hp+JRaV56zgpBtpWP97mH4DoGEIq1+FvV8LyS/3wvwugbQOwb2r26mJEMsiuDQTRn+wrYdrVGBVlhI3WQhyrjUBVMrLF5667llUcEaPCGPVGLD8qO5LlO8hKCvA7V9+8oJc9bXelqVQLhM76T5/WtnT45JKji+hdX0HoNCDDWuKON/QeaxB5uImSX0h2wv0VmP2zd2yeApxHcpsVS+MC2yFwAc2B7oBkTqsk1SEvTpM2fmfMQREBUfin0Bh+iq6EvPPavhWI2IX9e3yAas7Tm/3KEj2UmlFp36kN4x0rMLBRrxuh0U/zUHM4xcAMYjJY4MonxOl/X+alpt2M3WMI7w3HLnpIBigtNiJu7T21v4P6lSd5WFgntnMEt7oF92XzRLkJbTcGmXepE/UVOG6E/0YnhfS+q26utWcuxzpooyeD2cDlK1/8w9d28VzsRjbLuALbmGlp8+d7EzS6Au7lMpZ+ECMZvQmzwJ+eLOpxR+2chdUExp8ogQyq3v9l68rX4jCwjg0+PYKAEEzcU4wHFY2ZcdIHfWL1okD3SszT0GZMyKdZJrg1L2AeerB4tC0C4crp2EHGo5FYdSP7lwkeR2ocmnR+Ia8CYviUJlzOjhRZef9xuVOn3qcjow3fQgivsAmKKkg4+sA8F8/GWeDiGNhg8JM8KtFPMYWWkx5TVFX5t73kiNRJqjlIGVXtGZFCV4gzt0xcDopuZ6xz8r9Rzafpf9ywev8jh8592gHFIqpStZPuJxmDDMrNN0uBE3V+oscdoIzTJbRJ/t+sVvqnReJOgDJKk10fjisJwqyZBmnmn2BSFj8BvVtCMEbkuPOKdzw7eA11GPs04Qw8zWtkaZWwiO/wwpojqN6K0jY5RnNZA7vn4hPSul+nKCkVnVwQvg1zVxcSCtqORmB9KrJaBbssbCQivGJVJfVTt+hYxOtq4ZvWl8f4QAQZ0zGPffCgl9s6yT4vlvIdpu4YhBwA25wtQWZsc6GJYGWHyvSdeuh3mmUI9DSq13Fsp8C1MU3tqc04/df9LoTUXVXI5INOw/e8C7Hd+5CvbkMEFnnrUUmskEw=="
        )
        private val MEDUSA_SIGN_KEY = hexToBytes("8ebdfa3806ecc5cee79423e6029ed82540bc2218bb7eaef71cb691f7aa8aa2f5")
        private val AES_V3_KEY = hexToBytes("f1593376766ea98d34f31b057a9d5be4")
        private val AES_V3_IV = hexToBytes("1fe109a4125283f418de9e051a969e12")

        private fun branchOf(query: String, body: ByteArray?, khronos: Int): Int {
            val bodyMd5 = if (body != null) md5Bytes(body) else ByteArray(16)
            val q = Sm3.digest(query.toByteArray(Charsets.UTF_8))
            val iv = getIv(getIv(getIv(0x20230928, q), bodyMd5), le32(khronos))
            val low = iv and 15
            return low - (((low * 171) ushr 9) * 3)
        }

        private fun hashF13Branch0(querySm3: ByteArray, bodyMd5: ByteArray, tsBytes: ByteArray, khronos: Int): ByteArray {
            val iv = getIv(getIv(getIv(0x20230928, querySm3), bodyMd5), tsBytes)
            val low = iv and 15
            val ivV0 = (low * 171) ushr 9
            val ivV1List = intArrayOf(
                0xc4a78580.toInt(), 0xb3c0fd39.toInt(), 0xc58c5686.toInt(),
                0xc9aa3ba7.toInt(), 0xf5a7adf2.toInt(), 0x963c2ed1.toInt()
            )
            val ivV1 = ivV1List[ivV0]
            val countV1 = (ivV1 + khronos + 1) and 255
            val countV2 = ivV1 + khronos
            val tt = IntArray(HASH_TABLE.size) { i -> ror32(HASH_TABLE[i], countV1) }
            val n0 = (countV2 + 2) and 7
            val seed = intArrayOf(0xfa, 0x45, 0x61, 0xd7)
            val pad = ByteArray(4) { i -> (((seed[i] or (seed[i] shl 8)) ushr n0) and 0xFF).toByte() }
            val data = concat(querySm3, bodyMd5, tsBytes, pad, hexToBytes("00000000000001a0"))
            val baseLen = data.size / 4
            val di = IntArray(baseLen + 112)
            for (i in 0 until baseLen) di[i] = readU32BE(data, i * 4)
            var di0 = di[0]
            for (i in 0 until 112) {
                val di1 = di[i + 1]
                val di14 = di[i + 14]
                val r1 = rol32(di1, 14) xor rol32(di1, 25) xor (di1 ushr 3)
                val r2 = rol32(di14, 13) xor rol32(di14, 15) xor (di14 ushr 10)
                di[baseLen + i] = di0 + di[i + 9] + r1 + r2
                di0 = di1
            }
            val rawInit = intArrayOf(
                0x7aba4fc8, 0x67166507, 0x6403fa00, 0x340f512f,
                984304912, 3005047866L.toInt(), 2874125293L.toInt(), 2152413264L.toInt()
            )
            val init = IntArray(8) { i -> ror32(rawInit[i], countV2 and 31) }
            val chosen = arrayOf(
                intArrayOf(101, 5, 7, 6, 3, 2, 1, 0, 5, 4, 3),
                intArrayOf(96, 0, 6, 7, 5, 3, 2, 1, 5, 4, 4),
                intArrayOf(96, 7, 6, 2, 1, 4, 0, 5, 4, 3, 5),
                intArrayOf(99, 3, 6, 2, 4, 5, 1, 0, 0, 7, 6),
                intArrayOf(96, 0, 5, 6, 7, 3, 1, 2, 5, 4, 4),
                intArrayOf(100, 2, 0, 3, 5, 4, 6, 7, 2, 1, 5)
            )[ivV0]
            val d = init.copyOf()
            for (i in 0 until chosen[0]) {
                val base = ivV1 + i
                val n0v = di[base and 127]
                val n1 = ((d[chosen[3]] xor d[chosen[4]]) and d[chosen[1]]) xor d[chosen[3]]
                val n2 = rol32(d[chosen[1]], 26) xor rol32(d[chosen[1]], 21) xor rol32(d[chosen[1]], 7)
                val n4 = n0v + n1 + n2 + tt[base and 63] + d[chosen[5]]
                val n5 = rol32(d[chosen[2]], 30) xor rol32(d[chosen[2]], 19) xor rol32(d[chosen[2]], 10)
                val n6 = (d[chosen[2]] and d[chosen[6]]) or ((d[chosen[2]] or d[chosen[6]]) and d[chosen[7]])
                val n7 = n5 + n6
                val old = d[chosen[9]]
                val lastElem = d[7]
                for (k in 7 downTo 1) d[k] = d[k - 1]
                d[0] = lastElem
                d[chosen[10]] = n7 + n4
                d[chosen[8]] = old + n4
            }
            val ret = ByteArray(32)
            for (i in 0 until 8) writeU32BE(ret, i * 4, d[i] + init[i])
            val folded = bxor(ret.copyOfRange(0, 16), ret.copyOfRange(16, 32))
            return concat(folded, le32(sumMd5(folded)))
        }

        private class AesV3(key: ByteArray, khronos: Int) {
            private val wordSize = khronos and 3
            private val box = SBOX.copyOfRange(wordSize * 256, (wordSize + 1) * 256)
            private val con2 = arrayOf(
                intArrayOf(1, 0, 2, 3),
                intArrayOf(2, 0, 3, 1),
                intArrayOf(0, 1, 3, 2),
                intArrayOf(1, 0, 2, 3)
            )[wordSize]
            private val order = arrayOf(
                intArrayOf(0, 9, 14, 11, 4, 13, 2, 7, 8, 1, 6, 15, 12, 5, 10, 3),
                intArrayOf(0, 9, 14, 15, 4, 13, 2, 7, 8, 1, 6, 3, 12, 5, 10, 11),
                intArrayOf(0, 9, 14, 7, 4, 13, 2, 11, 8, 1, 6, 3, 12, 5, 10, 15),
                intArrayOf(0, 9, 14, 11, 4, 13, 2, 7, 8, 1, 6, 15, 12, 5, 10, 3)
            )[wordSize]
            private val keys: Array<IntArray>

            init {
                val initVal = intArrayOf(
                    0xca025ddc.toInt(), 0x823dc546.toInt(), 0xc9420583.toInt(), 0xc298225f.toInt()
                )[wordSize]
                val initial = ByteArray(16)
                for (i in 0 until 4) writeU32LE(initial, i * 4, initVal)
                val expanded = concat(xorBytes(initial, key), ByteArray(32))
                var rounds = 8
                for (i in 4 until 12) {
                    val at = 4 * (i - 1)
                    var a = expanded[at].toInt() and 0xFF
                    var b = expanded[at + 1].toInt() and 0xFF
                    var c = expanded[at + 2].toInt() and 0xFF
                    var d = expanded[at + 3].toInt() and 0xFF
                    if ((i and 3) == 0) {
                        val t = ((initVal shr (rounds and 24)) xor (box[b].toInt() and 0xFF)) and 0xFF
                        b = box[c].toInt() and 0xFF
                        c = box[d].toInt() and 0xFF
                        d = box[a].toInt() and 0xFF
                        a = t
                    }
                    rounds += 2
                    expanded[at + 4] = (a xor (expanded[at - 12].toInt() and 0xFF)).toByte()
                    expanded[at + 5] = (b xor (expanded[at - 11].toInt() and 0xFF)).toByte()
                    expanded[at + 6] = (c xor (expanded[at - 10].toInt() and 0xFF)).toByte()
                    expanded[at + 7] = (d xor (expanded[at - 9].toInt() and 0xFF)).toByte()
                }
                keys = Array(12) { i -> IntArray(4) { j -> expanded[i * 4 + j].toInt() and 0xFF } }
            }

            private fun addCon(rows: Array<IntArray>, sliceOffset: Int) {
                for (i in 0 until 4) for (j in 0 until 4) rows[i][j] = rows[i][j] xor keys[sliceOffset + i][con2[j]]
            }

            private fun sub(rows: Array<IntArray>) {
                for (i in 0 until 4) for (j in 0 until 4) rows[i][j] = box[rows[i][j]].toInt() and 0xFF
                val old = Array(4) { i -> rows[i].copyOf() }
                for (i in 0 until 4) rows[i] = old[con2[i]].copyOf()
            }

            private fun shift(rows: Array<IntArray>) {
                val b = flat4x4(rows)
                for (i in 0 until 16) rows[i / 4][i % 4] = b[order[i]].toInt() and 0xFF
            }

            private fun shiftCon(rows: Array<IntArray>) {
                val old = Array(4) { i -> rows[i].copyOf() }
                for (i in 0 until 4) rows[i] = IntArray(4) { j -> old[i][con2[j]] }
            }

            private fun block(value: ByteArray): ByteArray {
                val rows = matrix4x4(value)
                addCon(rows, 0)
                for (i in 1 until 3) {
                    sub(rows)
                    shift(rows)
                    if (i == 1) {
                        shiftCon(rows)
                        aesMix(rows)
                    }
                    addCon(rows, i * 4)
                }
                for (i in 0 until 4) for (j in 0 until 4) rows[i][j] = rows[i][j] xor keys[4 + i][j]
                return flat4x4(rows)
            }

            fun encrypt(source: ByteArray, iv: ByteArray): ByteArray {
                val plaintext = ByteArray(32)
                for (i in 0 until 31) {
                    val at = i * 8
                    val s0 = source[at].toInt() and 0xFF
                    val s1 = source[at + 1].toInt() and 0xFF
                    val s2 = source[at + 2].toInt() and 0xFF
                    val s3 = source[at + 3].toInt() and 0xFF
                    val s4 = source[at + 4].toInt() and 0xFF
                    val s5 = source[at + 5].toInt() and 0xFF
                    val s6 = source[at + 6].toInt() and 0xFF
                    val s7 = source[at + 7].toInt() and 0xFF
                    var v = (s0 shr 4) and 2
                    v = v or (s1 and 64)
                    v = v or ((s2 shr 2) and 1)
                    v = v or ((s3 shl 3) and 128)
                    v = v or ((s4 shr 1) and 4)
                    v = v or ((s5 shl 3) and 16)
                    v = v or ((s6 shl 5) and 32)
                    v = v or ((s7 shr 4) and 8)
                    plaintext[i] = (v and 0xFF).toByte()
                }
                plaintext[31] = 1
                val first = block(xorBytes(plaintext.copyOfRange(0, 16), iv))
                val key = concat(first, block(xorBytes(plaintext.copyOfRange(16, 32), first)))
                val out = source.copyOf()
                for (i in 0 until 31) {
                    val at = i * 8
                    val k = key[i].toInt() and 0xFF
                    out[at] = (((out[at].toInt() and 0xdf) or ((k shl 4) and 32)) and 0xFF).toByte()
                    out[at + 1] = (((out[at + 1].toInt() and 0xbf) or (k and 64)) and 0xFF).toByte()
                    out[at + 2] = (((out[at + 2].toInt() and 0xfb) or ((k shl 2) and 4)) and 0xFF).toByte()
                    out[at + 3] = (((out[at + 3].toInt() and 0xef) or ((k shr 3) and 16)) and 0xFF).toByte()
                    out[at + 4] = (((out[at + 4].toInt() and 0xf7) or ((k + k) and 8)) and 0xFF).toByte()
                    out[at + 5] = (((out[at + 5].toInt() and 0xfd) or ((k shr 3) and 2)) and 0xFF).toByte()
                    out[at + 6] = (((out[at + 6].toInt() and 0xfe) or ((k shr 5) and 1)) and 0xFF).toByte()
                    out[at + 7] = (((out[at + 7].toInt() and 0x7f) or ((k shl 4) and 128)) and 0xFF).toByte()
                }
                return concat(byteArrayOf(key[key.size - 1]), out)
            }
        }

        private fun reverseBits(value: Int): Int {
            var res = 0
            for (i in 0 until 8) res = (res shl 1) or ((value ushr i) and 1)
            return res and 0xFF
        }

        private fun xGorgon(query: String, body: ByteArray?, timestamp: Int, random16: Int): String {
            val sdk = le32(67503104)
            val qMd5 = md5Bytes(query.toByteArray(Charsets.UTF_8)).copyOfRange(0, 4)
            val bMd5 = if (body != null) md5Bytes(body).copyOfRange(0, 4) else ByteArray(4)
            val input = concat(qMd5, bMd5, ByteArray(4), sdk, be32(timestamp))
            val key = intArrayOf(0x4a, 0x40, 0x16, (random16 ushr 8) and 0xFF, 0x47, 0x6c, 0x01, random16 and 0xFF)
            val s = IntArray(256) { it }
            var j = 0
            for (i in 0 until 256) {
                j = (j + s[i] + key[i % key.size]) and 0xFF
                s[i] = s[j]
            }
            var idx = 0
            j = 0
            val out = IntArray(input.size)
            for (k in input.indices) {
                idx += 1
                val x = s[idx]
                j += x
                val y = s[j and 0xFF]
                s[idx] = y
                out[k] = (input[k].toInt() and 0xFF) xor s[(y + y) and 0xFF]
            }
            val finalBytes = ByteArray(out.size)
            for (k in out.indices) {
                val v = ((out[k] ushr 4) or (out[k] shl 4)) and 0xFF
                val next = if (k + 1 < out.size) out[k + 1] else out[0]
                finalBytes[k] = (((reverseBits((next xor v) and 0xFF) xor 20).inv()) and 0xFF).toByte()
            }
            val header = byteArrayOf(
                0x84.toByte(), 0x04, (random16 and 0xFF).toByte(),
                ((random16 ushr 8) and 0xFF).toByte(), 0x40, 0x01
            )
            return bytesToHexLower(concat(header, finalBytes))
        }

        private fun heliosV3(khronos: Long): String {
            val random = rng.nextInt()
            val digestHex = md5LowerHex(concat(le32(random), "8662".toByteArray(Charsets.US_ASCII)))
            val ascii = digestHex.toByteArray(Charsets.US_ASCII)
            val words = ArrayDeque<Long>()
            for (i in 0 until 4) words.addLast(readU64LE(ascii, i * 8))
            var b0 = words.removeFirst()
            var b8 = words.removeFirst()
            val table = LongArray(35)
            table[0] = b0
            for (i in 0 until 34) {
                var x8 = (ror64(b8, 8) + b0) xor i.toLong()
                words.addLast(x8)
                x8 = x8 xor ror64(b0, 61)
                table[i + 1] = x8
                b0 = x8
                b8 = words.removeFirst()
            }
            val pad = pad16("$khronos-1588093228-8662".toByteArray(Charsets.UTF_8))
            val out = ByteArray(pad.size)
            var at = 0
            while (at < pad.size) {
                var a = readU64LE(pad, at)
                var b = readU64LE(pad, at + 8)
                for (i in 0 until 34) {
                    b = table[i] xor (a + ror64(b, 8))
                    a = b xor ror64(a, 61)
                }
                writeU64LE(out, at, a)
                writeU64LE(out, at + 8, b)
                at += 16
            }
            return base64Encode(concat(le32(random), out))
        }

        private fun buildMedusaV3(query: String, body: ByteArray?, khronos: Int, deviceId: String, versionName: String): String {
            val bodyMd5 = if (body != null) md5Bytes(body) else ByteArray(16)
            val querySm3 = Sm3.digest(query.toByteArray(Charsets.UTF_8))
            val tsBytes = le32(khronos)
            val queryBodyTs = hashF13Branch0(querySm3, bodyMd5, tsBytes, khronos)
            val nested = ProtoBuilder()
                .putSint(1, 111).putSint(2, 10).putSint(3, 694367).putSint(5, 586952199)
                .toBytes()
            val devProto = ProtoBuilder()
                .putSint(1, 1).putSint(2, 2).putUtf8(3, "8662").putUtf8(4, deviceId)
                .putUtf8(5, processNonce).putUtf8(6, "!noperm!")
                .putSint(7, -888888).putSint(8, -888888).putSint(9, 3).putSint(10, -888888)
                .putUtf8(11, "!notset!").putUtf8(12, "Asia/Shanghai,8").putUtf8(13, "zh_CN")
                .putSint(14, 4)
                .putFloat(16, 0f).putFloat(17, 0f).putFloat(18, 0f)
                .putFloat(19, 0f).putFloat(20, 0f).putFloat(21, 0f)
                .putUtf8(22, "16").putSint(23, 41).putSint(24, 36)
                .putSint(25, processStarted).putSint(26, processStarted)
                .putSint(27, processStarted).putSint(28, processStarted)
                .putSint(29, -1)
                .putUtf8(30, "25053RT47C").putUtf8(31, "Redmi").putUtf8(32, "25053RT47C")
                .putUtf8(33, "25053RT47C").putUtf8(34, "Xiaomi").putUtf8(35, "Redmi").putUtf8(36, "Redmi")
                .putSint(38, 31)
                .toBytes()
            val envSub13 = ProtoBuilder()
                .putSint(1, System.currentTimeMillis() / 1000L)
                .putSint(2, -2).putSint(4, 200)
                .toBytes()
            val env = ProtoBuilder()
                .putSint(1, (rng.nextInt(21) + 100).toLong())
                .putSint(2, 146331399).putSint(3, 146331396).putSint(5, 7)
                .putUtf8(6, "v04.06.04.03-bugfix")
                .putSint(7, (rng.nextInt(2000) + 10001).toLong())
                .putBytes(12, devProto)
                .putBytes(13, envSub13)
                .putUtf8(14, versionName)
                .toBytes()
            val queryHash = Sm3.digest(concat(query.toByteArray(Charsets.UTF_8), bodyMd5, "none".toByteArray(Charsets.UTF_8)))
            val message = ProtoBuilder()
                .putBytes(1, hexToBytes("f7e85ffad7d7dc3bd62ac87057cf6118"))
                .putSint(2, 3)
                .putSint(3, rng.nextInt().toLong() and 0xFFFFFFFFL)
                .putUtf8(4, "8662").putUtf8(5, deviceId).putUtf8(6, "1588093228")
                .putUtf8(7, versionName).putUtf8(8, "v04.06.04-ml-android")
                .putSint(9, 67503104)
                .putBytes(10, hexToBytes("4001000000000000"))
                .putSint(12, khronos.toLong() and 0xFFFFFFFFL)
                .putBytes(13, queryBodyTs)
                .putBytes(14, querySm3.copyOfRange(0, 6))
                .putBytes(15, nested)
                .putUtf8(16, processNonce)
                .putSint(17, khronos.toLong() and 0xFFFFFFFFL)
                .putBytes(19, queryHash)
                .putUtf8(20, "none")
                .putSint(21, 312)
                .putBytes(23, env)
                .putUtf8(24, """{"cmr":16777216,"cmr2":16777216,"un_h":1879194040,"vpn":0,"kd":0,"fkd":3672518972,"pd":-1872573247,"dyn":"","do":0,"tk":true}""")
                .toBytes()

            val random = rng.nextInt()
            val (hash, seed) = keyHash(MEDUSA_SIGN_KEY, random)
            val transformed = concat(hexToBytes("4001000000000000"), xmxor(message, hash))
            transformed.reverse()
            for (i in transformed.indices) {
                transformed[i] = (transformed[i].toInt() xor seed[i.inv() and 3].toInt()).toByte()
            }
            val check = (((querySm3[0].toInt() and 63) shl 14) or 0x18000001 or ((queryBodyTs[0].toInt() and 63) shl 8))
            val packed = concat(
                byteArrayOf(0x35),
                le32(rng.nextInt()),
                le32(check),
                transformed,
                byteArrayOf(((random ushr 16) and 0xFF).toByte(), ((random ushr 24) and 0xFF).toByte())
            )
            val encrypted = AesV3(AES_V3_KEY, khronos).encrypt(packed, AES_V3_IV)
            val versionBytes = hexToBytes("03000000f7e85ffad7d7dc3bd62ac87057cf6118")
            val prefix = ByteArray(20)
            for (i in 0 until 20 step 4) writeU32LE(prefix, i, readU32LE(versionBytes, i) xor khronos)
            return base64Encode(
                concat(
                    prefix,
                    byteArrayOf((random and 0xFF).toByte(), ((random ushr 8) and 0xFF).toByte(), 0, 1),
                    encrypted
                )
            )
        }

        fun signV3Request(
            baseUrl: String,
            params: Map<String, String>,
            body: ByteArray?,
            deviceId: String,
            versionName: String,
            userAgent: String,
            extraHeaders: Map<String, String> = emptyMap()
        ): SignedRequest {
            val nowMs = System.currentTimeMillis()
            val khronos = (nowMs / 1000L).toInt()
            var query = ""
            var ticket = nowMs
            var found = false
            for (n in 0 until 256) {
                ticket = nowMs + n
                val allParams = LinkedHashMap(params)
                allParams["ts"] = (khronos.toLong() and 0xFFFFFFFFL).toString()
                allParams["_rticket"] = ticket.toString()
                query = pythonUrlEncode(allParams)
                if (branchOf(query, body, khronos) == 0) {
                    found = true
                    break
                }
            }
            if (!found) throw IllegalStateException("无法生成 v3 请求签名")

            val random16 = rng.nextInt(65536)
            val headers = linkedMapOf(
                "User-Agent" to userAgent,
                "Accept" to "application/json",
                "x-xs-from-web" to "0",
                "sdk-version" to "2",
                "x-ss-req-ticket" to ticket.toString(),
                "x-khronos" to (khronos.toLong() and 0xFFFFFFFFL).toString(),
                "x-ladon" to base64Encode(be32(khronos)),
                "x-argus" to base64Encode(le32(khronos)),
                "x-gorgon" to xGorgon(query, body, khronos, random16),
                "x-helios" to heliosV3(khronos.toLong() and 0xFFFFFFFFL),
                "x-medusa" to buildMedusaV3(query, body, khronos, deviceId, versionName),
                "x-tt-dt" to ""
            )
            headers.putAll(extraHeaders)
            if (body != null) {
                headers["Content-Type"] = "application/json; charset=utf-8"
                headers["x-ss-stub"] = md5UpperHex(body)
            }
            return SignedRequest(url = "$baseUrl?$query", headers = headers, body = body)
        }
    }

    data class SignedRequest(
        val url: String,
        val headers: Map<String, String>,
        val body: ByteArray? = null
    )
}
