package com.xaxaxax.moonclicker.workbench

/**
 * 零外部依赖的 ISO/IEC 18004 标准 QR Code 编码器（Byte 模式，纠错等级 M，支持 Version 1~10）。
 *
 * 专为局域网扫码配对 URL（如 `http://192.168.1.20:8787/web?ot=<token>`，典型长度 45~90 字节）设计，
 * 可直接在纯 JVM 单测与 Compose Canvas 中使用。
 */
data class QrMatrix(
    val version: Int,
    val size: Int,
    val modules: BooleanArray,
) {
    init {
        require(version in 1..10) { "QR version out of range: $version" }
        require(size == 17 + version * 4) { "QR matrix size $size does not match version $version" }
        require(modules.size == size * size) { "QR modules length ${modules.size} != ${size * size}" }
    }

    operator fun get(x: Int, y: Int): Boolean {
        require(x in 0 until size && y in 0 until size) { "Coordinate ($x, $y) out of bounds ($size)" }
        return modules[y * size + x]
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is QrMatrix) return false
        return version == other.version && size == other.size && modules.contentEquals(other.modules)
    }

    override fun hashCode(): Int {
        var result = version
        result = 31 * result + size
        result = 31 * result + modules.contentHashCode()
        return result
    }
}

object QrCodeEncoder {

    private data class VersionSpec(
        val version: Int,
        val ecPerBlock: Int,
        val g1Blocks: Int,
        val g1Data: Int,
        val g2Blocks: Int,
        val g2Data: Int,
        val alignmentCenters: IntArray,
        val versionInfoBits: Int = 0,
    ) {
        val totalDataBytes: Int get() = g1Blocks * g1Data + g2Blocks * g2Data
        val size: Int get() = 17 + version * 4
    }

    // ISO/IEC 18004 Error Correction Level M (15% recovery), Versions 1..10
    private val VERSION_SPECS = listOf(
        VersionSpec(1, 10, 1, 16, 0, 0, intArrayOf()),
        VersionSpec(2, 16, 1, 28, 0, 0, intArrayOf(6, 18)),
        VersionSpec(3, 26, 1, 44, 0, 0, intArrayOf(6, 22)),
        VersionSpec(4, 18, 2, 32, 0, 0, intArrayOf(6, 26)),
        VersionSpec(5, 24, 2, 43, 0, 0, intArrayOf(6, 30)),
        VersionSpec(6, 16, 4, 27, 0, 0, intArrayOf(6, 34)),
        VersionSpec(7, 18, 4, 31, 0, 0, intArrayOf(6, 22, 38), versionInfoBits = 0x07C94),
        VersionSpec(8, 22, 2, 38, 2, 39, intArrayOf(6, 24, 42), versionInfoBits = 0x085BC),
        VersionSpec(9, 22, 3, 36, 2, 37, intArrayOf(6, 26, 46), versionInfoBits = 0x09A99),
        VersionSpec(10, 26, 4, 43, 1, 44, intArrayOf(6, 28, 50), versionInfoBits = 0x0A4D3),
    )

    const val MAX_INPUT_BYTES = 213
    private const val EC_LEVEL_M_BITS = 0b00

    fun encode(text: String): QrMatrix {
        require(text.isNotEmpty()) { "QR payload must not be empty" }
        require(text.length <= MAX_INPUT_BYTES) {
            "QR payload too long (${text.length} chars); max supported is $MAX_INPUT_BYTES bytes"
        }
        val payload = text.toByteArray(Charsets.UTF_8)
        require(payload.isNotEmpty()) { "QR payload must not be empty" }

        val spec = selectVersion(payload.size)
        val dataCodewords = buildDataCodewords(payload, spec)
        val interleaved = interleaveWithEcc(dataCodewords, spec)

        val size = spec.size
        val baseModules = BooleanArray(size * size)
        val isFunction = BooleanArray(size * size)
        drawFunctionPatterns(spec, baseModules, isFunction)
        placeDataBits(interleaved, size, baseModules, isFunction)

        var bestMask = 0
        var bestPenalty = Int.MAX_VALUE
        var bestModules = baseModules
        for (mask in 0..7) {
            val candidate = baseModules.copyOf()
            applyMask(candidate, isFunction, size, mask)
            drawFormatInfo(candidate, size, mask)
            if (spec.version >= 7) {
                drawVersionInfo(candidate, size, spec.versionInfoBits)
            }
            val penalty = computePenalty(candidate, size)
            if (penalty < bestPenalty) {
                bestPenalty = penalty
                bestMask = mask
                bestModules = candidate
            }
        }
        // bestMask already applied to bestModules
        check(bestMask in 0..7)
        return QrMatrix(version = spec.version, size = size, modules = bestModules)
    }

    private fun selectVersion(byteLength: Int): VersionSpec {
        for (spec in VERSION_SPECS) {
            val countBits = if (spec.version <= 9) 8 else 16
            val requiredBits = 4 + countBits + byteLength * 8
            if (requiredBits <= spec.totalDataBytes * 8) {
                return spec
            }
        }
        throw IllegalArgumentException("QR payload too long ($byteLength bytes); max supported is 213 bytes")
    }

    private fun buildDataCodewords(payload: ByteArray, spec: VersionSpec): ByteArray {
        val capacityBits = spec.totalDataBytes * 8
        val bits = ArrayList<Int>(capacityBits)
        fun appendBits(value: Int, count: Int) {
            for (i in count - 1 downTo 0) {
                bits.add((value ushr i) and 1)
            }
        }

        // Mode indicator: Byte mode = 0100
        appendBits(0b0100, 4)
        // Character count indicator
        val countBits = if (spec.version <= 9) 8 else 16
        appendBits(payload.size, countBits)
        // Payload bytes
        for (b in payload) {
            appendBits(b.toInt() and 0xFF, 8)
        }
        // Terminator (up to 4 zero bits)
        val terminator = minOf(4, capacityBits - bits.size)
        repeat(terminator) { bits.add(0) }
        // Pad to byte boundary
        while (bits.size % 8 != 0) bits.add(0)

        val out = ByteArray(spec.totalDataBytes)
        var byteIdx = 0
        var bitIdx = 0
        while (bitIdx < bits.size) {
            var v = 0
            for (k in 0 until 8) {
                v = (v shl 1) or bits[bitIdx + k]
            }
            out[byteIdx++] = v.toByte()
            bitIdx += 8
        }
        // Pad codewords: alternating 0xEC and 0x11
        var padToggle = true
        while (byteIdx < out.size) {
            out[byteIdx++] = (if (padToggle) 0xEC else 0x11).toByte()
            padToggle = !padToggle
        }
        return out
    }

    private fun interleaveWithEcc(data: ByteArray, spec: VersionSpec): ByteArray {
        val totalBlocks = spec.g1Blocks + spec.g2Blocks
        val dataBlocks = ArrayList<ByteArray>(totalBlocks)
        val ecBlocks = ArrayList<ByteArray>(totalBlocks)
        val gen = rsGeneratorPoly(spec.ecPerBlock)

        var offset = 0
        repeat(spec.g1Blocks) {
            val block = data.copyOfRange(offset, offset + spec.g1Data)
            offset += spec.g1Data
            dataBlocks.add(block)
            ecBlocks.add(rsComputeRemainder(block, gen))
        }
        repeat(spec.g2Blocks) {
            val block = data.copyOfRange(offset, offset + spec.g2Data)
            offset += spec.g2Data
            dataBlocks.add(block)
            ecBlocks.add(rsComputeRemainder(block, gen))
        }

        val maxDataLen = maxOf(spec.g1Data, spec.g2Data)
        val result = ByteArray(spec.totalDataBytes + totalBlocks * spec.ecPerBlock)
        var outIdx = 0
        for (i in 0 until maxDataLen) {
            for (block in dataBlocks) {
                if (i < block.size) result[outIdx++] = block[i]
            }
        }
        for (i in 0 until spec.ecPerBlock) {
            for (ec in ecBlocks) {
                result[outIdx++] = ec[i]
            }
        }
        return result
    }

    private fun rsGeneratorPoly(degree: Int): IntArray {
        var poly = IntArray(degree)
        poly[degree - 1] = 1
        var root = 1
        for (i in 0 until degree) {
            for (j in 0 until degree) {
                poly[j] = gfMultiply(poly[j], root)
                if (j + 1 < degree) {
                    poly[j] = poly[j] xor poly[j + 1]
                }
            }
            root = gfMultiply(root, 0x02)
        }
        return poly
    }

    private fun rsComputeRemainder(data: ByteArray, gen: IntArray): ByteArray {
        val rem = IntArray(gen.size)
        for (b in data) {
            val factor = (b.toInt() and 0xFF) xor rem[0]
            System.arraycopy(rem, 1, rem, 0, rem.size - 1)
            rem[rem.size - 1] = 0
            for (j in gen.indices) {
                rem[j] = rem[j] xor gfMultiply(gen[j], factor)
            }
        }
        return ByteArray(rem.size) { rem[it].toByte() }
    }

    private fun gfMultiply(x: Int, y: Int): Int {
        var z = 0
        for (i in 7 downTo 0) {
            z = (z shl 1) xor ((z ushr 7) * 0x11D)
            z = z xor (((y ushr i) and 1) * x)
        }
        return z
    }

    private fun drawFunctionPatterns(spec: VersionSpec, modules: BooleanArray, isFunction: BooleanArray) {
        val size = spec.size
        fun setFunc(x: Int, y: Int, dark: Boolean) {
            if (x in 0 until size && y in 0 until size) {
                modules[y * size + x] = dark
                isFunction[y * size + x] = true
            }
        }

        // Timing patterns
        for (i in 0 until size) {
            setFunc(6, i, i % 2 == 0)
            setFunc(i, 6, i % 2 == 0)
        }

        // 3 Finder patterns + separators
        fun drawFinder(cx: Int, cy: Int) {
            for (dy in -4..4) {
                for (dx in -4..4) {
                    val dist = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                    val dark = dist != 2 && dist != 4
                    setFunc(cx + dx, cy + dy, dark)
                }
            }
        }
        drawFinder(3, 3)
        drawFinder(size - 4, 3)
        drawFinder(3, size - 4)

        // Alignment patterns
        val centers = spec.alignmentCenters
        for (cy in centers) {
            for (cx in centers) {
                val overlapsFinder =
                    (cx <= 8 && cy <= 8) ||
                    (cx >= size - 9 && cy <= 8) ||
                    (cx <= 8 && cy >= size - 9)
                if (overlapsFinder) continue
                for (dy in -2..2) {
                    for (dx in -2..2) {
                        val dist = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                        setFunc(cx + dx, cy + dy, dist != 1)
                    }
                }
            }
        }

        // Reserve format info areas (and fixed dark module)
        for (i in 0..8) {
            if (i != 6) {
                setFunc(8, i, false)
                setFunc(i, 8, false)
            }
        }
        for (i in 0..7) {
            setFunc(size - 1 - i, 8, false)
        }
        for (i in 0..6) {
            setFunc(8, size - 1 - i, false)
        }
        setFunc(8, size - 8, true) // Dark module

        // Reserve version info areas for V7+
        if (spec.version >= 7) {
            for (i in 0 until 6) {
                for (j in 0 until 3) {
                    setFunc(size - 11 + j, i, false)
                    setFunc(i, size - 11 + j, false)
                }
            }
        }
    }

    private fun placeDataBits(codewords: ByteArray, size: Int, modules: BooleanArray, isFunction: BooleanArray) {
        var bitIdx = 0
        val totalBits = codewords.size * 8
        var right = size - 1
        var upward = true

        while (right >= 1) {
            if (right == 6) right-- // Skip vertical timing column
            for (vert in 0 until size) {
                val y = if (upward) size - 1 - vert else vert
                for (dx in 0..1) {
                    val x = right - dx
                    val idx = y * size + x
                    if (!isFunction[idx]) {
                        val dark = if (bitIdx < totalBits) {
                            ((codewords[bitIdx ushr 3].toInt() ushr (7 - (bitIdx and 7))) and 1) != 0
                        } else {
                            false
                        }
                        modules[idx] = dark
                        bitIdx++
                    }
                }
            }
            upward = !upward
            right -= 2
        }
    }

    private fun applyMask(modules: BooleanArray, isFunction: BooleanArray, size: Int, mask: Int) {
        for (y in 0 until size) {
            for (x in 0 until size) {
                val idx = y * size + x
                if (isFunction[idx]) continue
                val invert = when (mask) {
                    0 -> (x + y) % 2 == 0
                    1 -> y % 2 == 0
                    2 -> x % 3 == 0
                    3 -> (x + y) % 3 == 0
                    4 -> ((y / 2) + (x / 3)) % 2 == 0
                    5 -> (x * y) % 2 + (x * y) % 3 == 0
                    6 -> ((x * y) % 2 + (x * y) % 3) % 2 == 0
                    7 -> (((x + y) % 2) + ((x * y) % 3)) % 2 == 0
                    else -> false
                }
                if (invert) modules[idx] = !modules[idx]
            }
        }
    }

    private fun drawFormatInfo(modules: BooleanArray, size: Int, mask: Int) {
        val data = (EC_LEVEL_M_BITS shl 3) or mask
        var rem = data
        repeat(10) {
            rem = (rem shl 1) xor ((rem ushr 9) * 0x537)
        }
        val bits = ((data shl 10) or rem) xor 0x5412

        fun setBit(x: Int, y: Int, bitIndex: Int) {
            modules[y * size + x] = ((bits ushr bitIndex) and 1) != 0
        }

        // First copy (around top-left finder)
        for (i in 0..5) setBit(8, i, i)
        setBit(8, 7, 6)
        setBit(8, 8, 7)
        setBit(7, 8, 8)
        for (i in 9..14) setBit(14 - i, 8, i)

        // Second copy (top-right and bottom-left)
        for (i in 0..7) setBit(size - 1 - i, 8, i)
        for (i in 8..14) setBit(8, size - 15 + i, i)
        modules[(size - 8) * size + 8] = true
    }

    private fun drawVersionInfo(modules: BooleanArray, size: Int, versionBits: Int) {
        for (i in 0 until 18) {
            val dark = ((versionBits ushr i) and 1) != 0
            val a = size - 11 + (i % 3)
            val b = i / 3
            modules[b * size + a] = dark
            modules[a * size + b] = dark
        }
    }

    private fun computePenalty(modules: BooleanArray, size: Int): Int {
        var penalty = 0
        // Rule 1: Adjacent modules in row/column with same color
        for (y in 0 until size) {
            var runColor = modules[y * size]
            var runLen = 1
            for (x in 1 until size) {
                val c = modules[y * size + x]
                if (c == runColor) {
                    runLen++
                } else {
                    if (runLen >= 5) penalty += 3 + (runLen - 5)
                    runColor = c
                    runLen = 1
                }
            }
            if (runLen >= 5) penalty += 3 + (runLen - 5)
        }
        for (x in 0 until size) {
            var runColor = modules[x]
            var runLen = 1
            for (y in 1 until size) {
                val c = modules[y * size + x]
                if (c == runColor) {
                    runLen++
                } else {
                    if (runLen >= 5) penalty += 3 + (runLen - 5)
                    runColor = c
                    runLen = 1
                }
            }
            if (runLen >= 5) penalty += 3 + (runLen - 5)
        }

        // Rule 2: 2x2 blocks of same color
        for (y in 0 until size - 1) {
            for (x in 0 until size - 1) {
                val c = modules[y * size + x]
                if (c == modules[y * size + x + 1] &&
                    c == modules[(y + 1) * size + x] &&
                    c == modules[(y + 1) * size + x + 1]
                ) {
                    penalty += 3
                }
            }
        }

        // Rule 4: Balance of dark/light modules
        var darkCount = 0
        for (m in modules) if (m) darkCount++
        val total = size * size
        val k = kotlin.math.abs(darkCount * 20 - total * 10) / total
        penalty += k * 10

        return penalty
    }
}
