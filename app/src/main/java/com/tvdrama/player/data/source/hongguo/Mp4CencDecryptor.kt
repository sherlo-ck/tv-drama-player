// SPDX-License-Identifier: GPL-3.0-only
package com.tvdrama.player.data.source.hongguo

import java.io.ByteArrayOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * MP4 CENC-AES-128-CTR 容器解析、moov 重写与流式分片解密引擎。
 * 逐行移植自 hongguo-open-player/src/server/native/hongguo.js 与 rangeMedia.js。
 */
object Mp4CencDecryptor {

    data class Box(
        val type: String,
        val off: Long,
        val size: Long,
        val hdr: Int,
        var children: List<Box>? = null
    )

    data class EncryptedSample(
        val offset: Long,
        val size: Long,
        val iv8: ByteArray
    )

    data class StreamSegment(
        val start: Long,
        val size: Long,
        val buffer: ByteArray? = null,
        val remoteOffset: Long = -1L
    )

    data class StreamingPlan(
        val totalSize: Long,
        val segments: List<StreamSegment>,
        val samples: List<EncryptedSample>,
        val encrypted: Boolean
    )

    private data class TrackInfo(
        val sizes: LongArray,
        val offs: LongArray,
        val ivs: List<ByteArray>,
        val encrypted: Boolean
    )

    private val CONTAINER_BOXES = setOf("moov", "trak", "mdia", "minf", "stbl", "edts", "dinf", "udta")
    private val PRUNE_BOXES = setOf("senc", "saio", "saiz", "sgpd", "sbgp")

    fun parseBoxes(data: ByteArray, start: Int = 0, end: Int = data.size, depth: Int = 0): List<Box> {
        require(depth <= 32) { "MP4 box nesting exceeds limit" }
        val boxes = mutableListOf<Box>()
        var off = start
        while (off + 8 <= end) {
            var size = readU32BE(data, off)
            val type = String(data, off + 4, 4, Charsets.ISO_8859_1)
            var hdr = 8
            if (size == 1L) {
                require(off + 16 <= end) { "Truncated MP4 extended box header" }
                size = readU64BE(data, off + 8)
                hdr = 16
            } else if (size == 0L) {
                size = (end - off).toLong()
            }
            require(size >= hdr && off + size <= end) { "Invalid MP4 box size for $type" }
            val children = if (CONTAINER_BOXES.contains(type)) {
                parseBoxes(data, off + hdr, (off + size).toInt(), depth + 1)
            } else null
            boxes += Box(type, off.toLong(), size, hdr, children)
            off = (off + size).toInt()
        }
        require(off == end) { "Truncated MP4 box" }
        return boxes
    }

    /**
     * 为远程 Range 流式播放生成虚拟 MP4 布局计划：
     * - 仅依赖远程 moov 字节和顶层 Box 清单，不下载 mdat
     * - 将重建后的明文 moov 置于 mdat 之前，重算所有 stco/co64 偏移
     */
    fun createStreamingPlan(moovBytes: ByteArray, topBoxes: List<Box>, remoteTotal: Long): StreamingPlan {
        require(topBoxes.none { it.type == "moof" }) { "Fragmented MP4 is not supported" }
        val localData = moovBytes.copyOf()
        val localBoxes = parseBoxes(localData, 0, localData.size)
        val moov = topBoxes.firstOrNull { it.type == "moov" } ?: error("MP4 requires moov")
        val order = topBoxes.filter { it !== moov }.toMutableList()
        val firstMedia = order.indexOfFirst { it.type == "mdat" }
        require(firstMedia >= 0) { "MP4 requires mdat" }
        order.add(firstMedia, moov)

        val tracks = parseTracks(localData, localBoxes)
        val relocate: (Long, Int) -> Long = { oldOffset, newMoovLen ->
            var dest = 0L
            var mapped = -1L
            for (box in order) {
                if (box.type != "moov" && oldOffset >= box.off && oldOffset < box.off + box.size) {
                    mapped = dest + (oldOffset - box.off)
                    break
                }
                dest += if (box.type == "moov") newMoovLen.toLong() else box.size
            }
            require(mapped >= 0L) { "MP4 chunk offset outside media: $oldOffset" }
            mapped
        }

        val rebuiltMoov = rebuildMoov(localData, localBoxes, localBoxes, relocate)
        var cursor = 0L
        val segments = order.map { box ->
            val seg = if (box.type == "moov") {
                StreamSegment(start = cursor, size = rebuiltMoov.size.toLong(), buffer = rebuiltMoov)
            } else {
                StreamSegment(start = cursor, size = box.size, remoteOffset = box.off)
            }
            cursor += seg.size
            seg
        }

        val samples = mutableListOf<EncryptedSample>()
        for (track in tracks) {
            for (i in track.ivs.indices) {
                val off = track.offs[i]
                val sz = track.sizes[i]
                require(off >= 0L && off + sz <= remoteTotal) { "Invalid encrypted MP4 sample bounds" }
                samples += EncryptedSample(off, sz, track.ivs[i])
            }
        }
        samples.sortBy { it.offset }
        require(samples.size <= 100_000) { "MP4 sample count exceeds streaming budget" }
        val encrypted = hasSampleEncryption(localBoxes) || tracks.any { it.encrypted || it.ivs.isNotEmpty() }
        return StreamingPlan(totalSize = cursor, segments = segments, samples = samples, encrypted = encrypted)
    }

    /**
     * 对从远程 [remoteStart, remoteStart + len) 拉取的密文块执行原地 AES-128-CTR 解密。
     */
    fun decryptRangeInPlace(
        data: ByteArray,
        offsetInBuf: Int,
        len: Int,
        remoteStart: Long,
        samples: List<EncryptedSample>,
        key: ByteArray?
    ) {
        if (samples.isEmpty() || len <= 0) return
        require(key != null && key.size == 16) { "Invalid CENC key" }
        val remoteEnd = remoteStart + len

        // 二分定位第一个结束位置 > remoteStart 的样本
        var lo = 0
        var hi = samples.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (samples[mid].offset + samples[mid].size <= remoteStart) lo = mid + 1
            else hi = mid
        }

        val keySpec = SecretKeySpec(key, "AES")
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        val iv16 = ByteArray(16)

        var i = lo
        while (i < samples.size && samples[i].offset < remoteEnd) {
            val s = samples[i]
            val begin = maxOf(remoteStart, s.offset)
            val finish = minOf(remoteEnd, s.offset + s.size)
            if (begin < finish) {
                val withinSample = begin - s.offset
                val blockCounter = withinSample / 16L
                val blockRem = (withinSample % 16L).toInt()
                System.arraycopy(s.iv8, 0, iv16, 0, 8)
                writeU64BE(iv16, 8, blockCounter)

                cipher.init(Cipher.DECRYPT_MODE, keySpec, IvParameterSpec(iv16))
                val sliceOff = offsetInBuf + (begin - remoteStart).toInt()
                val sliceLen = (finish - begin).toInt()
                if (blockRem > 0) {
                    val padded = ByteArray(blockRem + sliceLen)
                    System.arraycopy(data, sliceOff, padded, blockRem, sliceLen)
                    val fullPlain = cipher.doFinal(padded)
                    System.arraycopy(fullPlain, blockRem, data, sliceOff, sliceLen)
                } else {
                    val plain = cipher.doFinal(data, sliceOff, sliceLen)
                    System.arraycopy(plain, 0, data, sliceOff, sliceLen)
                }
            }
            i++
        }
    }

    /**
     * 整集内存解密兜底（当 CDN 不支持 Byte Range 时使用）。
     */
    fun decryptMp4Buffer(input: ByteArray, key: ByteArray?): ByteArray {
        val data = input.copyOf()
        val top = parseBoxes(data, 0, data.size)
        val moov = top.firstOrNull { it.type == "moov" } ?: error("no moov box found in MP4")
        val tracks = parseTracks(data, top)
        val encrypted = hasSampleEncryption(top) || tracks.any { it.encrypted || it.ivs.isNotEmpty() }
        if (encrypted) {
            require(key != null && key.size == 16) { "Invalid CENC key" }
            val keySpec = SecretKeySpec(key, "AES")
            val cipher = Cipher.getInstance("AES/CTR/NoPadding")
            val iv16 = ByteArray(16)
            for (t in tracks) {
                for (i in t.ivs.indices) {
                    val off = t.offs[i].toInt()
                    val sz = t.sizes[i].toInt()
                    require(off >= 0 && off + sz <= data.size) { "MP4 sample exceeds file bounds" }
                    System.arraycopy(t.ivs[i], 0, iv16, 0, 8)
                    for (k in 8 until 16) iv16[k] = 0
                    cipher.init(Cipher.DECRYPT_MODE, keySpec, IvParameterSpec(iv16))
                    val plain = cipher.doFinal(data, off, sz)
                    System.arraycopy(plain, 0, data, off, sz)
                }
            }
        }

        val order = top.toMutableList()
        val firstMedia = order.indexOfFirst { it.type == "mdat" }
        val moovIdx = order.indexOf(moov)
        if (firstMedia >= 0 && moovIdx > firstMedia) {
            order.removeAt(moovIdx)
            order.add(firstMedia, moov)
        }
        val newMoov = rebuildMoov(data, top, order, null)
        val out = ByteArrayOutputStream(data.size)
        for (box in order) {
            if (box.type == "moov") out.write(newMoov)
            else out.write(data, box.off.toInt(), box.size.toInt())
        }
        return out.toByteArray()
    }

    // -------------------- 内部 MP4 Box 解析与重建 --------------------

    private fun walkBoxes(boxes: List<Box>, out: MutableList<Box>) {
        for (b in boxes) {
            b.children?.let { walkBoxes(it, out) }
            out += b
        }
    }

    private fun hasSampleEncryption(boxes: List<Box>): Boolean =
        boxes.any { it.type == "senc" || (it.children != null && hasSampleEncryption(it.children!!)) }

    private fun parseTracks(data: ByteArray, top: List<Box>): List<TrackInfo> {
        require(top.none { it.type == "moof" }) { "Fragmented MP4 is not supported" }
        val all = mutableListOf<Box>()
        walkBoxes(top, all)
        val stbls = all.filter { it.type == "stbl" }
        val tracks = mutableListOf<TrackInfo>()
        var sampleBudget = 0

        for (stbl in stbls) {
            val kids = stbl.children.orEmpty()
            val stsz = kids.firstOrNull { it.type == "stsz" }
            val stco = kids.firstOrNull { it.type == "stco" } ?: kids.firstOrNull { it.type == "co64" }
            val stsc = kids.firstOrNull { it.type == "stsc" }
            val senc = kids.firstOrNull { it.type == "senc" }
            val stsd = kids.firstOrNull { it.type == "stsd" }

            var encrypted = false
            if (stsd != null) {
                var cursor = stsd.off.toInt() + 16
                val stsdEnd = (stsd.off + stsd.size).toInt()
                val count = readU32BE(data, stsd.off.toInt() + 12).toInt()
                for (i in 0 until count) {
                    require(cursor + 8 <= stsdEnd) { "Truncated stsd entry" }
                    val esize = readU32BE(data, cursor).toInt()
                    require(esize >= 8 && cursor + esize <= stsdEnd) { "Invalid stsd entry size" }
                    val etype = String(data, cursor + 4, 4, Charsets.ISO_8859_1)
                    if (etype == "encv" || etype == "enca") encrypted = true
                    cursor += esize
                }
            }
            if (encrypted && (stsz == null || stco == null || stsc == null || senc == null)) {
                error("Unsupported encrypted MP4 track layout")
            }
            if (stsz == null || stco == null || stsc == null) continue

            val ss = readU32BE(data, stsz.off.toInt() + 12)
            val n = readU32BE(data, stsz.off.toInt() + 16).toInt()
            sampleBudget += n
            require(sampleBudget <= 100_000 && n <= 100_000) { "MP4 sample count exceeds budget" }
            val sizes = LongArray(n)
            if (ss == 0L) {
                require(20L + n * 4L <= stsz.size) { "Invalid stsz table" }
                for (i in 0 until n) sizes[i] = readU32BE(data, stsz.off.toInt() + 20 + i * 4)
            } else {
                sizes.fill(ss)
            }

            val nc = readU32BE(data, stco.off.toInt() + 12).toInt()
            val stride = if (stco.type == "co64") 8 else 4
            require(16L + nc.toLong() * stride <= stco.size) { "Invalid stco/co64 table" }
            val chunkOffs = LongArray(nc) { i ->
                val p = stco.off.toInt() + 16 + i * stride
                if (stride == 8) readU64BE(data, p) else readU32BE(data, p)
            }

            val ns = readU32BE(data, stsc.off.toInt() + 12).toInt()
            require(16L + ns.toLong() * 12L <= stsc.size) { "Invalid stsc table" }
            val stscFirst = IntArray(ns)
            val stscSpc = IntArray(ns)
            for (i in 0 until ns) {
                val p = stsc.off.toInt() + 16 + i * 12
                stscFirst[i] = readU32BE(data, p).toInt()
                stscSpc[i] = readU32BE(data, p + 4).toInt()
            }

            val ivs = mutableListOf<ByteArray>()
            if (senc != null) {
                val flags = readU32BE(data, senc.off.toInt() + 8)
                val sc = readU32BE(data, senc.off.toInt() + 12).toInt()
                require(flags == 0L && sc == n && senc.size == 16L + sc * 8L) {
                    "Unsupported CENC encryption layout"
                }
                for (i in 0 until sc) {
                    val p = senc.off.toInt() + 16 + i * 8
                    ivs += data.copyOfRange(p, p + 8)
                }
            }

            val chunkSpc = IntArray(nc) { 1 }
            for (i in 0 until ns) {
                val fc = stscFirst[i]
                val spc = stscSpc[i]
                val nxt = if (i + 1 < ns) stscFirst[i + 1] else (nc + 1)
                for (ci in (fc - 1) until (nxt - 1)) {
                    if (ci in 0 until nc) chunkSpc[ci] = spc
                }
            }

            val sampleOffs = LongArray(n)
            var si = 0
            for (ci in 0 until nc) {
                var off = chunkOffs[ci]
                val spc = chunkSpc[ci]
                for (s in 0 until spc) {
                    if (si >= n) break
                    sampleOffs[si] = off
                    off += sizes[si]
                    si++
                }
            }
            require(si == n) { "MP4 sample-to-chunk count mismatch" }
            tracks += TrackInfo(sizes, sampleOffs, ivs, encrypted)
        }
        return tracks
    }

    private fun rebuildMoov(
        data: ByteArray,
        top: List<Box>,
        order: List<Box>,
        relocate: ((Long, Int) -> Long)?
    ): ByteArray {
        val moovBox = top.firstOrNull { it.type == "moov" } ?: error("no moov box")

        fun cloneAndPrune(box: Box): Box {
            val prunedKids = box.children
                ?.filterNot { PRUNE_BOXES.contains(it.type) }
                ?.map(::cloneAndPrune)
            return Box(box.type, box.off, box.size, box.hdr, prunedKids)
        }

        val tree = cloneAndPrune(moovBox)
        val descendants = mutableListOf<Box>()
        fun collect(b: Box) {
            for (c in b.children.orEmpty()) {
                descendants += c
                collect(c)
            }
        }
        collect(tree)

        val patches = HashMap<Long, ByteArray>()
        for (b in descendants) {
            if (b.type == "stsd") {
                val content = b.off.toInt() + 8
                val count = readU32BE(data, content + 4).toInt()
                var p = content + 8
                val entries = mutableListOf<ByteArray>()
                for (i in 0 until count) {
                    val esize = readU32BE(data, p).toInt()
                    val etyp = String(data, p + 4, 4, Charsets.ISO_8859_1)
                    if (etyp == "encv" || etyp == "enca") {
                        val hdrSize = if (etyp == "encv") 78 else 28
                        val children = parseBoxes(data, p + 8 + hdrSize, p + esize)
                        val sinf = children.firstOrNull { it.type == "sinf" }
                        val frma = sinf?.let {
                            parseBoxes(data, (it.off + it.hdr).toInt(), (it.off + it.size).toInt())
                                .firstOrNull { c -> c.type == "frma" }
                        }
                        val original = if (frma != null && frma.size == frma.hdr + 4L) {
                            String(data, (frma.off + frma.hdr).toInt(), 4, Charsets.ISO_8859_1)
                        } else null

                        val newType = if (etyp == "enca") {
                            require(original in setOf("mp4a", "ac-3", "ec-3", "Opus", "fLaC")) {
                                "Unsupported protected audio codec: $original"
                            }
                            original!!
                        } else {
                            val hasAvc = children.any { it.type == "avcC" }
                            val hasHevc = children.any { it.type == "hvcC" }
                            val resolved = original ?: when {
                                hasAvc && !hasHevc -> "avc1"
                                hasHevc && !hasAvc -> "hvc1"
                                else -> null
                            }
                            require(resolved in setOf("avc1", "avc3", "hvc1", "hev1")) {
                                "Cannot determine original video codec"
                            }
                            resolved!!
                        }

                        val entryBos = ByteArrayOutputStream(esize)
                        val entryHdr = ByteArray(8 + hdrSize)
                        System.arraycopy(newType.toByteArray(Charsets.ISO_8859_1), 0, entryHdr, 4, 4)
                        System.arraycopy(data, p + 8, entryHdr, 8, hdrSize)
                        entryBos.write(entryHdr)
                        for (child in children) {
                            if (child.type != "sinf") {
                                entryBos.write(data, child.off.toInt(), child.size.toInt())
                            }
                        }
                        val fullEntry = entryBos.toByteArray()
                        writeU32BE(fullEntry, 0, fullEntry.size.toLong())
                        entries += fullEntry
                    } else {
                        entries += data.copyOfRange(p, p + esize)
                    }
                    p += esize
                }
                val stsdBos = ByteArrayOutputStream()
                val stsdHdr = ByteArray(16)
                System.arraycopy(data, b.off.toInt(), stsdHdr, 0, 16)
                writeU32BE(stsdHdr, 12, entries.size.toLong())
                stsdBos.write(stsdHdr)
                for (e in entries) stsdBos.write(e)
                val fullStsd = stsdBos.toByteArray()
                writeU32BE(fullStsd, 0, fullStsd.size.toLong())
                patches[b.off] = fullStsd
            }
        }

        fun serialize(box: Box): ByteArray {
            val kids = box.children
            if (kids == null) {
                return patches[box.off] ?: data.copyOfRange(box.off.toInt(), (box.off + box.size).toInt())
            }
            val bodyBos = ByteArrayOutputStream()
            for (c in kids) bodyBos.write(serialize(c))
            val body = bodyBos.toByteArray()
            val hdrBytes = data.copyOfRange(box.off.toInt(), box.off.toInt() + box.hdr)
            if (box.hdr == 8) {
                writeU32BE(hdrBytes, 0, (8 + body.size).toLong())
            } else {
                writeU32BE(hdrBytes, 0, 1L)
                writeU64BE(hdrBytes, 8, (16 + body.size).toLong())
            }
            val out = ByteArray(hdrBytes.size + body.size)
            System.arraycopy(hdrBytes, 0, out, 0, hdrBytes.size)
            System.arraycopy(body, 0, out, hdrBytes.size, body.size)
            return out
        }

        val first = serialize(tree)
        val destinations = HashMap<Long, Long>()
        var dest = 0L
        for (box in order) {
            destinations[box.off] = dest
            dest += if (box.type == "moov") first.size.toLong() else box.size
        }

        for (b in descendants) {
            if (b.type == "stco" || b.type == "co64") {
                val count = readU32BE(data, b.off.toInt() + b.hdr + 4).toInt()
                val stride = if (b.type == "co64") 8 else 4
                require(b.hdr + 8L + count.toLong() * stride <= b.size) { "Invalid MP4 chunk table" }
                for (i in 0 until count) {
                    val pos = b.off.toInt() + b.hdr + 8 + i * stride
                    val old = if (stride == 8) readU64BE(data, pos) else readU32BE(data, pos)
                    val updated = if (relocate != null) {
                        relocate(old, first.size)
                    } else {
                        val src = top.firstOrNull { old >= it.off && old < it.off + it.size }
                            ?: error("Invalid MP4 chunk offset: $old")
                        old + destinations[src.off]!! - src.off
                    }
                    if (stride == 8) writeU64BE(data, pos, updated) else writeU32BE(data, pos, updated)
                }
            }
        }
        return serialize(tree)
    }

    internal fun readU32BE(data: ByteArray, offset: Int): Long =
        ((data[offset].toLong() and 0xFFL) shl 24) or
            ((data[offset + 1].toLong() and 0xFFL) shl 16) or
            ((data[offset + 2].toLong() and 0xFFL) shl 8) or
            (data[offset + 3].toLong() and 0xFFL)

    internal fun readU64BE(data: ByteArray, offset: Int): Long {
        var acc = 0L
        for (i in 0 until 8) acc = (acc shl 8) or (data[offset + i].toLong() and 0xFFL)
        return acc
    }

    private fun writeU32BE(dst: ByteArray, offset: Int, value: Long) {
        dst[offset] = ((value ushr 24) and 0xFFL).toByte()
        dst[offset + 1] = ((value ushr 16) and 0xFFL).toByte()
        dst[offset + 2] = ((value ushr 8) and 0xFFL).toByte()
        dst[offset + 3] = (value and 0xFFL).toByte()
    }

    private fun writeU64BE(dst: ByteArray, offset: Int, value: Long) {
        for (i in 0 until 8) dst[offset + i] = ((value ushr ((7 - i) * 8)) and 0xFFL).toByte()
    }
}
