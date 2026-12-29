package com.tvdrama.player.util

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.abs

/**
 * 纯 Kotlin 零依赖标准 QR Code 编码器（ISO/IEC 18004, Byte Mode, EC Level L, Version 1~6）。
 * 用于在电视端离线生成“手机扫码输字”的局域网访问二维码。
 */
object QrCodeGenerator {

    private data class VersionSpec(
        val version: Int,
        val size: Int,
        val totalCodewords: Int,
        val ecPerBlock: Int,
        val blocks: Int,
        val alignCenters: IntArray
    ) {
        val dataCodewords: Int get() = totalCodewords - ecPerBlock * blocks
        val dataCapacityBytes: Int get() = dataCodewords - 2 // 4-bit mode + 8-bit len + 4-bit terminator = 16 bits
    }

    private val VERSIONS = arrayOf(
        VersionSpec(1, 21, 26, 7, 1, intArrayOf()),
        VersionSpec(2, 25, 44, 10, 1, intArrayOf(6, 18)),
        VersionSpec(3, 29, 70, 15, 1, intArrayOf(6, 22)),
        VersionSpec(4, 33, 100, 20, 1, intArrayOf(6, 26)),
        VersionSpec(5, 37, 134, 26, 1, intArrayOf(6, 30)),
        VersionSpec(6, 41, 172, 18, 2, intArrayOf(6, 34))
    )

    fun encodeMatrix(text: String): Array<BooleanArray> {
        val payload = text.toByteArray(Charsets.UTF_8)
        val spec = VERSIONS.firstOrNull { payload.size <= it.dataCapacityBytes }
            ?: throw IllegalArgumentException("QR 文本过长: ${payload.size} bytes")

        val dataBytes = buildDataCodewords(payload, spec.dataCodewords)
        val allCodewords = interleaveWithEc(dataBytes, spec)

        val size = spec.size
        val baseModules = Array(size) { BooleanArray(size) }
        val isFunction = Array(size) { BooleanArray(size) }

        drawFunctionPatterns(spec, baseModules, isFunction)
        drawCodewords(allCodewords, baseModules, isFunction)

        var bestPenalty = Int.MAX_VALUE
        var bestGrid = baseModules

        for (mask in 0..7) {
            val candidate = Array(size) { r -> baseModules[r].copyOf() }
            applyMask(candidate, isFunction, mask)
            drawFormatBits(candidate, mask)
            val penalty = computePenalty(candidate)
            if (penalty < bestPenalty) {
                bestPenalty = penalty
                bestGrid = candidate
            }
        }
        return bestGrid
    }

    fun generateBitmap(text: String, pixelSize: Int = 420, quietZone: Int = 4): Bitmap {
        val matrix = encodeMatrix(text)
        val n = matrix.size
        val totalModules = n + quietZone * 2
        val scale = (pixelSize / totalModules).coerceAtLeast(1)
        val outSize = totalModules * scale
        val pixels = IntArray(outSize * outSize) { Color.WHITE }

        for (r in 0 until n) {
            for (c in 0 until n) {
                if (!matrix[r][c]) continue
                val startY = (r + quietZone) * scale
                val startX = (c + quietZone) * scale
                for (dy in 0 until scale) {
                    val rowOff = (startY + dy) * outSize + startX
                    for (dx in 0 until scale) {
                        pixels[rowOff + dx] = Color.BLACK
                    }
                }
            }
        }
        return Bitmap.createBitmap(pixels, outSize, outSize, Bitmap.Config.ARGB_8888)
    }

    private fun buildDataCodewords(payload: ByteArray, dataCodewords: Int): ByteArray {
        val bitCap = dataCodewords * 8
        val bits = ArrayList<Boolean>(bitCap)
        fun appendBits(value: Int, count: Int) {
            for (i in (count - 1) downTo 0) {
                bits += ((value ushr i) and 1) != 0
            }
        }
        // Byte mode = 0100, length = 8 bits (for Version 1..9)
        appendBits(0b0100, 4)
        appendBits(payload.size, 8)
        for (b in payload) appendBits(b.toInt() and 0xFF, 8)
        // Terminator up to 4 zero bits
        val terminator = minOf(4, bitCap - bits.size)
        repeat(terminator) { bits += false }
        // Pad to byte boundary
        while (bits.size % 8 != 0) bits += false
        // Pad codewords 0xEC, 0x11
        var padToggle = true
        while (bits.size < bitCap) {
            appendBits(if (padToggle) 0xEC else 0x11, 8)
            padToggle = !padToggle
        }

        val out = ByteArray(dataCodewords)
        for (i in 0 until dataCodewords) {
            var v = 0
            for (b in 0 until 8) {
                v = (v shl 1) or (if (bits[i * 8 + b]) 1 else 0)
            }
            out[i] = v.toByte()
        }
        return out
    }

    private fun interleaveWithEc(data: ByteArray, spec: VersionSpec): ByteArray {
        val blockDataLen = spec.dataCodewords / spec.blocks
        val dataBlocks = Array(spec.blocks) { b ->
            data.copyOfRange(b * blockDataLen, (b + 1) * blockDataLen)
        }
        val generator = reedSolomonGenerator(spec.ecPerBlock)
        val ecBlocks = Array(spec.blocks) { b ->
            reedSolomonRemainder(dataBlocks[b], generator)
        }

        val out = ByteArray(spec.totalCodewords)
        var pos = 0
        for (i in 0 until blockDataLen) {
            for (b in 0 until spec.blocks) {
                out[pos++] = dataBlocks[b][i]
            }
        }
        for (i in 0 until spec.ecPerBlock) {
            for (b in 0 until spec.blocks) {
                out[pos++] = ecBlocks[b][i]
            }
        }
        return out
    }

    private fun gfMul(x: Int, y: Int): Int {
        var z = 0
        for (i in 7 downTo 0) {
            z = (z shl 1) xor ((z ushr 7) * 0x11D)
            if (((y ushr i) and 1) != 0) z = z xor x
        }
        return z and 0xFF
    }

    private fun reedSolomonGenerator(degree: Int): IntArray {
        val result = IntArray(degree)
        result[degree - 1] = 1
        var root = 1
        for (i in 0 until degree) {
            for (j in 0 until degree) {
                result[j] = gfMul(result[j], root)
                if (j + 1 < degree) result[j] = result[j] xor result[j + 1]
            }
            root = gfMul(root, 0x02)
        }
        return result
    }

    private fun reedSolomonRemainder(data: ByteArray, generator: IntArray): ByteArray {
        val degree = generator.size
        val rem = IntArray(degree)
        for (b in data) {
            val factor = (b.toInt() and 0xFF) xor rem[0]
            System.arraycopy(rem, 1, rem, 0, degree - 1)
            rem[degree - 1] = 0
            for (j in 0 until degree) {
                rem[j] = rem[j] xor gfMul(generator[j], factor)
            }
        }
        return ByteArray(degree) { rem[it].toByte() }
    }

    private fun drawFunctionPatterns(
        spec: VersionSpec,
        modules: Array<BooleanArray>,
        isFunction: Array<BooleanArray>
    ) {
        val size = spec.size
        fun setFunc(r: Int, c: Int, dark: Boolean) {
            modules[r][c] = dark
            isFunction[r][c] = true
        }

        // Timing patterns
        for (i in 0 until size) {
            setFunc(6, i, i % 2 == 0)
            setFunc(i, 6, i % 2 == 0)
        }

        // Finder patterns + separators
        fun drawFinder(centerR: Int, centerC: Int) {
            for (dr in -4..4) {
                for (dc in -4..4) {
                    val r = centerR + dr
                    val c = centerC + dc
                    if (r !in 0 until size || c !in 0 until size) continue
                    val dist = maxOf(abs(dr), abs(dc))
                    setFunc(r, c, dist != 2 && dist != 4)
                }
            }
        }
        drawFinder(3, 3)
        drawFinder(3, size - 4)
        drawFinder(size - 4, 3)

        // Alignment patterns (Version >= 2)
        val centers = spec.alignCenters
        for (i in centers.indices) {
            for (j in centers.indices) {
                if ((i == 0 && j == 0) ||
                    (i == 0 && j == centers.lastIndex) ||
                    (i == centers.lastIndex && j == 0)
                ) continue
                val cr = centers[i]
                val cc = centers[j]
                for (dr in -2..2) {
                    for (dc in -2..2) {
                        val dist = maxOf(abs(dr), abs(dc))
                        setFunc(cr + dr, cc + dc, dist != 1)
                    }
                }
            }
        }

        // Reserve format information areas + dark module
        for (i in 0..8) {
            if (i != 6) {
                setFunc(8, i, false)
                setFunc(i, 8, false)
            }
        }
        for (i in (size - 8) until size) {
            setFunc(8, i, false)
        }
        for (i in (size - 7) until size) {
            setFunc(i, 8, false)
        }
        setFunc(size - 8, 8, true) // Dark module
    }

    private fun drawCodewords(
        codewords: ByteArray,
        modules: Array<BooleanArray>,
        isFunction: Array<BooleanArray>
    ) {
        val size = modules.size
        var bitIdx = 0
        val totalBits = codewords.size * 8
        var right = size - 1
        var upward = true

        while (right >= 1) {
            if (right == 6) right = 5 // Skip vertical timing column
            for (step in 0 until size) {
                val r = if (upward) (size - 1 - step) else step
                for (dx in 0..1) {
                    val c = right - dx
                    if (!isFunction[r][c]) {
                        val dark = if (bitIdx < totalBits) {
                            ((codewords[bitIdx ushr 3].toInt() ushr (7 - (bitIdx and 7))) and 1) != 0
                        } else false
                        modules[r][c] = dark
                        bitIdx++
                    }
                }
            }
            upward = !upward
            right -= 2
        }
    }

    private fun applyMask(modules: Array<BooleanArray>, isFunction: Array<BooleanArray>, mask: Int) {
        val size = modules.size
        for (r in 0 until size) {
            for (c in 0 until size) {
                if (isFunction[r][c]) continue
                val invert = when (mask) {
                    0 -> (r + c) % 2 == 0
                    1 -> r % 2 == 0
                    2 -> c % 3 == 0
                    3 -> (r + c) % 3 == 0
                    4 -> ((r / 2) + (c / 3)) % 2 == 0
                    5 -> (r * c) % 2 + (r * c) % 3 == 0
                    6 -> (((r * c) % 2) + ((r * c) % 3)) % 2 == 0
                    7 -> (((r + c) % 2) + ((r * c) % 3)) % 2 == 0
                    else -> false
                }
                if (invert) modules[r][c] = !modules[r][c]
            }
        }
    }

    private fun drawFormatBits(modules: Array<BooleanArray>, mask: Int) {
        val size = modules.size
        // EC Level L = 01
        val data = (0b01 shl 3) or (mask and 0b111)
        var rem = data
        repeat(10) {
            rem = (rem shl 1) xor ((rem ushr 9) * 0x537)
        }
        val bits = ((data shl 10) or rem) xor 0x5412

        fun bitAt(pos: Int): Boolean = ((bits ushr pos) and 1) != 0

        // Copy 1: around top-left finder (bit 14 -> bit 0)
        val rowCoords = intArrayOf(8, 8, 8, 8, 8, 8, 8, 8, 7, 5, 4, 3, 2, 1, 0)
        val colCoords = intArrayOf(0, 1, 2, 3, 4, 5, 7, 8, 8, 8, 8, 8, 8, 8, 8)
        for (idx in 0 until 15) {
            modules[rowCoords[idx]][colCoords[idx]] = bitAt(14 - idx)
        }

        // Copy 2: bottom-left (bits 14..8, bottom to top) & top-right (bits 7..0, left to right)
        for (idx in 0 until 7) {
            modules[size - 1 - idx][8] = bitAt(14 - idx)
        }
        for (idx in 0 until 8) {
            modules[8][size - 8 + idx] = bitAt(7 - idx)
        }
    }

    private fun computePenalty(modules: Array<BooleanArray>): Int {
        val size = modules.size
        var penalty = 0

        // Rule 1: adjacent modules in row/col in same color
        for (r in 0 until size) {
            var runColor = modules[r][0]
            var runLen = 1
            for (c in 1 until size) {
                if (modules[r][c] == runColor) {
                    runLen++
                } else {
                    if (runLen >= 5) penalty += 3 + (runLen - 5)
                    runColor = modules[r][c]
                    runLen = 1
                }
            }
            if (runLen >= 5) penalty += 3 + (runLen - 5)
        }
        for (c in 0 until size) {
            var runColor = modules[0][c]
            var runLen = 1
            for (r in 1 until size) {
                if (modules[r][c] == runColor) {
                    runLen++
                } else {
                    if (runLen >= 5) penalty += 3 + (runLen - 5)
                    runColor = modules[r][c]
                    runLen = 1
                }
            }
            if (runLen >= 5) penalty += 3 + (runLen - 5)
        }

        // Rule 2: 2x2 blocks of same color
        for (r in 0 until size - 1) {
            for (c in 0 until size - 1) {
                val color = modules[r][c]
                if (modules[r][c + 1] == color && modules[r + 1][c] == color && modules[r + 1][c + 1] == color) {
                    penalty += 3
                }
            }
        }

        // Rule 4: dark/light balance
        var darkCount = 0
        for (r in 0 until size) for (c in 0 until size) if (modules[r][c]) darkCount++
        val total = size * size
        val k = (abs(darkCount * 20 - total * 10) + total - 1) / total - 1
        if (k > 0) penalty += k * 10

        return penalty
    }
}
