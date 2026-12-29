// SPDX-License-Identifier: GPL-3.0-only
package com.tvdrama.player.data.source.hongguo

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.Collections
import java.util.LinkedHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 纯 Kotlin 本地回环 HTTP/1.1 Range 流媒体解密代理 (127.0.0.1)。
 * 移植自 hongguo-open-player/src/server/services/{streamService.js, rangeMedia.js}：
 * - 为 ExoPlayer 提供标准 MP4 + 206 Partial Content Range 播放与任意 Seek
 * - 优先走按需 Range 流式解密（先探测 moov 重建虚拟偏移，播到哪解密到哪）
 * - CDN 不支持 Range 时自动降级整集内存解密缓存
 * - 支持 next_vid 后台预热下一集分片计划，实现 TV 端无感连播
 */
class LocalCencProxyServer(
    private val apiClient: HongguoApiClient
) {
    private data class CachedPlan(
        val variant: HongguoApiClient.PlayVariant,
        val remoteTotal: Long,
        val plan: Mp4CencDecryptor.StreamingPlan,
        val expiresAt: Long
    )

    private val mediaClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .retryOnConnectionFailure(true)
        .build()

    private val executor = Executors.newCachedThreadPool()
    private val prefetchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val planCache: MutableMap<String, CachedPlan> = Collections.synchronizedMap(
        object : LinkedHashMap<String, CachedPlan>(12, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedPlan>): Boolean = size > 8
        }
    )

    // 整集解密兜底 LRU 缓存（TV 端内存有限，仅留最近 2 集）
    private val fullBufferCache: MutableMap<String, ByteArray> = Collections.synchronizedMap(
        object : LinkedHashMap<String, ByteArray>(4, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>): Boolean = size > 2
        }
    )

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var boundPort: Int = 0

    @Volatile
    private var running: Boolean = false

    @Synchronized
    fun ensureStarted(): Int {
        if (running && boundPort > 0) return boundPort
        val ss = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        serverSocket = ss
        boundPort = ss.localPort
        running = true
        executor.execute { acceptLoop(ss) }
        Log.i(TAG, "本地 CENC 解密流代理已启动: http://127.0.0.1:$boundPort")
        return boundPort
    }

    fun streamUrl(
        vid: String,
        allowHevc: Boolean = true,
        nextVid: String? = null,
        quality: String = "auto"
    ): String {
        val port = ensureStarted()
        val cleanQ = quality.trim().lowercase().ifEmpty { "auto" }
        val sb = StringBuilder("http://127.0.0.1:$port/stream/$vid?hevc=${if (allowHevc) 1 else 0}&q=$cleanQ")
        if (!nextVid.isNullOrBlank()) sb.append("&next_vid=").append(nextVid)
        return sb.toString()
    }

    fun shutdown() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        boundPort = 0
        planCache.clear()
        fullBufferCache.clear()
        prefetchScope.cancel()
        executor.shutdownNow()
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running && !ss.isClosed) {
            val socket = try {
                ss.accept()
            } catch (_: Throwable) {
                break
            }
            executor.execute { handleClient(socket) }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { conn ->
            conn.soTimeout = 30_000
            val input = BufferedInputStream(conn.getInputStream())
            val output = BufferedOutputStream(conn.getOutputStream())
            try {
                val requestLine = readLine(input) ?: return
                val parts = requestLine.split(' ')
                if (parts.size < 2) return
                val method = parts[0].uppercase()
                val rawTarget = parts[1]

                val headers = HashMap<String, String>()
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                    }
                }

                if (method != "GET" && method != "HEAD") {
                    writeSimpleResponse(output, 405, "Method Not Allowed", "Method Not Allowed")
                    return
                }

                val pathPart = rawTarget.substringBefore('?')
                val queryPart = rawTarget.substringAfter('?', "")
                if (!pathPart.startsWith("/stream/")) {
                    writeSimpleResponse(output, 404, "Not Found", "Not Found")
                    return
                }
                val vid = pathPart.removePrefix("/stream/").trim()
                if (!Regex("^\\d{1,30}$").matches(vid)) {
                    writeSimpleResponse(output, 400, "Bad Request", "Invalid vid")
                    return
                }

                val query = parseQuery(queryPart)
                val allowHevc = query["hevc"] != "0"
                val quality = query["q"]?.trim()?.lowercase()?.ifEmpty { "auto" } ?: "auto"
                val nextVid = query["next_vid"]
                val rangeHeader = headers["range"]
                val cacheKey = "$vid:${if (allowHevc) "hevc" else "h264"}:$quality"

                // 优先命中整集缓冲
                fullBufferCache[cacheKey]?.let { fullBuf ->
                    serveBuffer(output, method, rangeHeader, fullBuf)
                    schedulePrefetch(nextVid, allowHevc, quality)
                    return
                }

                val cachedPlan = resolvePlanOrNull(vid, allowHevc, quality, cacheKey)
                if (cachedPlan != null) {
                    serveStreamingPlan(output, method, rangeHeader, cachedPlan)
                    schedulePrefetch(nextVid, allowHevc, quality)
                } else {
                    // CDN 不支持 Range，降级全量下载解密并缓存
                    val fullBuf = downloadAndDecryptFull(vid, allowHevc, quality)
                    fullBufferCache[cacheKey] = fullBuf
                    serveBuffer(output, method, rangeHeader, fullBuf)
                    schedulePrefetch(nextVid, allowHevc, quality)
                }
            } catch (e: Throwable) {
                if (!conn.isClosed) {
                    Log.w(TAG, "本地流代理处理异常: ${e.message}")
                    runCatching { writeSimpleResponse(output, 502, "Bad Gateway", e.message ?: "Stream Error") }
                }
            }
        }
    }

    private fun resolvePlanOrNull(vid: String, allowHevc: Boolean, quality: String, cacheKey: String): CachedPlan? {
        val now = System.currentTimeMillis()
        planCache[cacheKey]?.let { hit ->
            if (hit.expiresAt > now) return hit
            planCache.remove(cacheKey)
        }

        val playInfo = runBlocking { apiClient.fetchPlayInfo(vid, allowHevc = allowHevc, quality = quality) }
        var lastError: Throwable? = null
        var anyRangeUnsupported = false

        for (variant in playInfo.variants) {
            try {
                val prepared = prepareRangePlan(variant)
                planCache[cacheKey] = prepared
                return prepared
            } catch (e: RangeUnsupportedException) {
                anyRangeUnsupported = true
            } catch (e: Throwable) {
                lastError = e
                Log.w(TAG, "候选 CDN 节点探测失败，尝试下一个: ${e.message}")
            }
        }
        if (anyRangeUnsupported) return null
        throw lastError ?: IllegalStateException("所有视频候选节点均不可用")
    }

    private fun prepareRangePlan(variant: HongguoApiClient.PlayVariant): CachedPlan {
        // 先用 bytes=0-65535 探测总大小并顺带缓存文件头
        val probeReq = Request.Builder()
            .url(variant.url)
            .header("User-Agent", variant.userAgent)
            .header("Accept-Encoding", "identity")
            .header("Range", "bytes=0-65535")
            .build()

        var total: Long
        val prefix: ByteArray
        mediaClient.newCall(probeReq).execute().use { resp ->
            if (resp.code == 200) throw RangeUnsupportedException()
            if (resp.code != 206) throw IllegalStateException("CDN 探测失败 HTTP ${resp.code}")
            val cr = resp.header("Content-Range").orEmpty()
            val m = Regex("^bytes 0-(\\d+)/(\\d+)$").matchEntire(cr)
                ?: throw IllegalStateException("无效的 Content-Range: $cr")
            val probeEnd = m.groupValues[1].toLong()
            total = m.groupValues[2].toLong()
            require(total in 8L..(1024L * 1024L * 1024L)) { "MP4 大小超出支持范围" }
            prefix = resp.body?.bytes() ?: throw IllegalStateException("探测响应为空")
            require(prefix.size.toLong() == probeEnd + 1L) { "探测响应长度不匹配" }
        }

        fun readRemote(start: Long, end: Long): ByteArray {
            if (end < prefix.size.toLong()) {
                return prefix.copyOfRange(start.toInt(), end.toInt() + 1)
            }
            val req = Request.Builder()
                .url(variant.url)
                .header("User-Agent", variant.userAgent)
                .header("Accept-Encoding", "identity")
                .header("Range", "bytes=$start-$end")
                .build()
            mediaClient.newCall(req).execute().use { resp ->
                if (resp.code == 200) throw RangeUnsupportedException()
                if (resp.code != 206) throw IllegalStateException("CDN Range 失败 HTTP ${resp.code}")
                val body = resp.body?.bytes() ?: throw IllegalStateException("Range 响应为空")
                require(body.size.toLong() == end - start + 1L) { "Range 长度不匹配" }
                return body
            }
        }

        val boxes = mutableListOf<Mp4CencDecryptor.Box>()
        var moovBytes: ByteArray? = null
        var offset = 0L
        while (offset < total) {
            require(boxes.size < 128) { "MP4 box 数量过多" }
            val hdr = readRemote(offset, minOf(offset + 15L, total - 1L))
            var size = Mp4CencDecryptor.readU32BE(hdr, 0)
            val minSize = if (size == 1L) 16 else 8
            if (size == 1L) {
                require(hdr.size >= 16) { "扩展头截断" }
                size = Mp4CencDecryptor.readU64BE(hdr, 8)
            } else if (size == 0L) {
                size = total - offset
            }
            require(size >= minSize && offset + size <= total) { "非法远程 MP4 box" }
            val type = String(hdr, 4, 4, Charsets.ISO_8859_1)
            boxes += Mp4CencDecryptor.Box(type, offset, size, minSize)
            if (type == "moov") {
                require(moovBytes == null && size <= 4L * 1024L * 1024L) { "moov 过大或重复" }
                moovBytes = readRemote(offset, offset + size - 1L)
            }
            offset += size
        }

        val moov = moovBytes ?: error("MP4 缺少 moov 元数据")
        val plan = Mp4CencDecryptor.createStreamingPlan(moov, boxes, total)
        if (plan.encrypted) {
            require(variant.contentKey != null && variant.contentKey.size == 16) { "缺少有效的 16 字节 CENC 密钥" }
        }
        return CachedPlan(variant = variant, remoteTotal = total, plan = plan, expiresAt = System.currentTimeMillis() + 90_000L)
    }

    private fun serveStreamingPlan(
        output: OutputStream,
        method: String,
        rangeHeader: String?,
        cached: CachedPlan
    ) {
        val plan = cached.plan
        val total = plan.totalSize
        val (start, end, isPartial) = parseRange(rangeHeader, total) ?: run {
            writeRangeNotSatisfiable(output, total)
            return
        }
        val contentLength = end - start + 1L
        writeMediaHeaders(output, isPartial, start, end, total, contentLength)
        if (method == "HEAD") {
            output.flush()
            return
        }

        val key = cached.variant.contentKey
        for (segment in plan.segments) {
            val from = maxOf(start, segment.start)
            val to = minOf(end, segment.start + segment.size - 1L)
            if (from > to) continue

            if (segment.buffer != null) {
                val off = (from - segment.start).toInt()
                val len = (to - from + 1L).toInt()
                output.write(segment.buffer, off, len)
                output.flush()
                continue
            }

            var pos = from
            while (pos <= to) {
                val chunkLen = minOf(256L * 1024L, to - pos + 1L)
                val remoteStart = segment.remoteOffset + (pos - segment.start)
                val remoteEnd = remoteStart + chunkLen - 1L
                val req = Request.Builder()
                    .url(cached.variant.url)
                    .header("User-Agent", cached.variant.userAgent)
                    .header("Accept-Encoding", "identity")
                    .header("Range", "bytes=$remoteStart-$remoteEnd")
                    .build()

                mediaClient.newCall(req).execute().use { resp ->
                    if (resp.code != 206) throw IllegalStateException("CDN 分片拉取失败 HTTP ${resp.code}")
                    val chunk = resp.body?.bytes() ?: throw IllegalStateException("CDN 分片为空")
                    if (chunk.size.toLong() != chunkLen) throw IllegalStateException("CDN 分片长度异常")
                    if (plan.encrypted) {
                        Mp4CencDecryptor.decryptRangeInPlace(chunk, 0, chunk.size, remoteStart, plan.samples, key)
                    }
                    output.write(chunk)
                    output.flush()
                }
                pos += chunkLen
            }
        }
    }

    private fun downloadAndDecryptFull(vid: String, allowHevc: Boolean, quality: String): ByteArray {
        val playInfo = runBlocking { apiClient.fetchPlayInfo(vid, allowHevc = allowHevc, quality = quality) }
        var lastErr: Throwable? = null
        for (variant in playInfo.variants) {
            try {
                val req = Request.Builder()
                    .url(variant.url)
                    .header("User-Agent", variant.userAgent)
                    .header("Accept-Encoding", "identity")
                    .build()
                mediaClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw IllegalStateException("全量下载失败 HTTP ${resp.code}")
                    val raw = resp.body?.bytes() ?: throw IllegalStateException("全量响应为空")
                    return Mp4CencDecryptor.decryptMp4Buffer(raw, variant.contentKey)
                }
            } catch (e: Throwable) {
                lastErr = e
            }
        }
        throw lastErr ?: IllegalStateException("下载解密失败")
    }

    private fun serveBuffer(output: OutputStream, method: String, rangeHeader: String?, buffer: ByteArray) {
        val total = buffer.size.toLong()
        val (start, end, isPartial) = parseRange(rangeHeader, total) ?: run {
            writeRangeNotSatisfiable(output, total)
            return
        }
        val contentLength = end - start + 1L
        writeMediaHeaders(output, isPartial, start, end, total, contentLength)
        if (method != "HEAD") {
            output.write(buffer, start.toInt(), contentLength.toInt())
        }
        output.flush()
    }

    private fun schedulePrefetch(nextVid: String?, allowHevc: Boolean, quality: String) {
        if (nextVid.isNullOrBlank() || !Regex("^\\d{1,30}$").matches(nextVid)) return
        val cacheKey = "$nextVid:${if (allowHevc) "hevc" else "h264"}:$quality"
        val existing = planCache[cacheKey]
        if (existing != null && existing.expiresAt > System.currentTimeMillis() + 30_000L) return
        prefetchScope.launch {
            runCatching { resolvePlanOrNull(nextVid, allowHevc, quality, cacheKey) }
        }
    }

    // -------------------- HTTP 协议报文工具 --------------------

    private data class ByteRange(val start: Long, val end: Long, val isPartial: Boolean)

    private fun parseRange(header: String?, total: Long): ByteRange? {
        if (header.isNullOrBlank()) return ByteRange(0L, total - 1L, false)
        val m = Regex("^bytes=(\\d*)-(\\d*)$").matchEntire(header.trim()) ?: return null
        val sStr = m.groupValues[1]
        val eStr = m.groupValues[2]
        if (sStr.isEmpty() && eStr.isEmpty()) return null
        val start: Long
        val end: Long
        if (sStr.isEmpty()) {
            val suffix = eStr.toLongOrNull() ?: return null
            if (suffix <= 0L) return null
            start = maxOf(0L, total - suffix)
            end = total - 1L
        } else {
            start = sStr.toLongOrNull() ?: return null
            end = if (eStr.isEmpty()) total - 1L else minOf(eStr.toLongOrNull() ?: return null, total - 1L)
        }
        if (start < 0L || start > end || start >= total) return null
        return ByteRange(start, end, true)
    }

    private fun writeMediaHeaders(
        out: OutputStream,
        isPartial: Boolean,
        start: Long,
        end: Long,
        total: Long,
        contentLength: Long
    ) {
        val sb = StringBuilder()
        sb.append(if (isPartial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
        sb.append("Content-Type: video/mp4\r\n")
        sb.append("Accept-Ranges: bytes\r\n")
        sb.append("Content-Length: $contentLength\r\n")
        if (isPartial) sb.append("Content-Range: bytes $start-$end/$total\r\n")
        sb.append("Cache-Control: private, no-store\r\n")
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.US_ASCII))
    }

    private fun writeRangeNotSatisfiable(out: OutputStream, total: Long) {
        val resp = "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$total\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        out.write(resp.toByteArray(Charsets.US_ASCII))
        out.flush()
    }

    private fun writeSimpleResponse(out: OutputStream, code: Int, reason: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val resp = "HTTP/1.1 $code $reason\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        out.write(resp.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    private fun readLine(input: InputStream): String? {
        val bos = ByteArrayOutputStream(128)
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) return if (bos.size() == 0) null else bos.toString("ISO-8859-1")
            if (b == '\n'.code) {
                val raw = bos.toByteArray()
                val len = if (prev == '\r'.code && raw.isNotEmpty()) raw.size - 1 else raw.size
                return String(raw, 0, len, Charsets.ISO_8859_1)
            }
            bos.write(b)
            prev = b
        }
    }

    private fun parseQuery(query: String): Map<String, String> {
        if (query.isEmpty()) return emptyMap()
        val map = HashMap<String, String>()
        for (pair in query.split('&')) {
            val idx = pair.indexOf('=')
            if (idx <= 0) continue
            val k = runCatching { URLDecoder.decode(pair.substring(0, idx), "UTF-8") }.getOrDefault(pair.substring(0, idx))
            val v = runCatching { URLDecoder.decode(pair.substring(idx + 1), "UTF-8") }.getOrDefault(pair.substring(idx + 1))
            map[k] = v
        }
        return map
    }

    private class RangeUnsupportedException : Exception("CDN does not support byte ranges")

    companion object {
        private const val TAG = "LocalCencProxy"
    }
}
