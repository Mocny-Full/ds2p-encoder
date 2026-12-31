package ds2p.core

/** Lossless JPEG (ITU-T T.81, process 14), as used in DNG files. */
internal class LosslessJpeg(val width: Int, val height: Int, val components: Int, val bits: Int, val data: ShortArray) {

    companion object {
        /** Encodes interleaved samples; each one is predicted by its left neighbour. */
        fun encode(data: ShortArray, start: Int, width: Int, height: Int, components: Int, bits: Int): ByteArray {
            val row = width * components
            // Differences are taken modulo 2^16, so all sample values are possible.
            fun difference(i: Int): Int {
                val column = i % row
                val value = data[start + i].toInt()
                val prediction = when {
                    column >= components -> data[start + i - components].toInt()
                    i >= row -> data[start + i - row].toInt()
                    else -> 1 shl (bits - 1)
                }
                return (value - prediction).toShort().toInt()
            }

            val count = row * height
            val frequency = LongArray(18)
            for (i in 0 until count) frequency[category(difference(i))]++
            val table = Huffman.optimal(frequency)

            val out = Output(count + 1024)
            out.marker(0xD8)
            out.marker(0xC3, byteArrayOf(bits.toByte()) + be16(height) + be16(width) + components.toByte() +
                ByteArray(components * 3) { if (it % 3 == 0) (it / 3).toByte() else if (it % 3 == 1) 0x11 else 0 })
            out.marker(0xC4, byteArrayOf(0) + table.counts.copyOfRange(1, 17).map { it.toByte() } + table.symbols.map { it.toByte() })
            out.marker(0xDA, byteArrayOf(components.toByte()) +
                ByteArray(components * 2) { if (it % 2 == 0) (it / 2).toByte() else 0 } + byteArrayOf(1, 0, 0))
            for (i in 0 until count) {
                val d = difference(i)
                val c = category(d)
                out.bits(table.codes[c], table.lengths[c])
                if (c in 1..15) out.bits((if (d < 0) d - 1 else d) and ((1 shl c) - 1), c)
            }
            out.flush()
            out.marker(0xD9)
            return out.toByteArray()
        }

        private fun category(d: Int) = 32 - Integer.numberOfLeadingZeros(if (d < 0) -d else d)

        private fun be16(v: Int) = byteArrayOf((v shr 8).toByte(), v.toByte())

        fun decode(buf: ByteArray, start: Int, size: Int): LosslessJpeg {
            try {
                return Decoder(buf, start, start + size).run()
            } catch (e: IndexOutOfBoundsException) {
                throw Ds2pException("the raw image is damaged", e)
            }
        }
    }

    private class Output(capacity: Int) {
        private var buf = ByteArray(capacity)
        private var size = 0
        private var pending = 0L
        private var pendingBits = 0

        private fun put(b: Int) {
            if (size == buf.size) buf = buf.copyOf(size + size / 2 + 16)
            buf[size++] = b.toByte()
        }

        fun marker(code: Int, content: ByteArray? = null) {
            put(0xFF)
            put(code)
            if (content != null) (be16(content.size + 2) + content).forEach { put(it.toInt()) }
        }

        fun bits(value: Int, count: Int) {
            pending = pending shl count or value.toLong()
            pendingBits += count
            while (pendingBits >= 8) {
                pendingBits -= 8
                val b = (pending shr pendingBits).toInt() and 0xFF
                put(b)
                if (b == 0xFF) put(0)
            }
        }

        fun flush() {
            if (pendingBits > 0) (8 - pendingBits).let { bits((1 shl it) - 1, it) }
        }

        fun toByteArray() = buf.copyOf(size)
    }

    private class Huffman(val counts: IntArray, val symbols: IntArray) {
        val codes = IntArray(18)
        val lengths = IntArray(18)
        private val first = IntArray(18) // smallest code of each length
        private val index = IntArray(18) // its position in symbols
        private val fast = ShortArray(1 shl FAST) // length shl 8 or symbol

        init {
            var code = 0
            var k = 0
            for (length in 1..16) {
                first[length] = code
                index[length] = k
                repeat(counts[length]) {
                    val symbol = symbols[k++]
                    if (symbol > 16 || code >= 1 shl length) throw Ds2pException("the raw image is damaged")
                    codes[symbol] = code
                    lengths[symbol] = length
                    if (length <= FAST) {
                        val from = code shl (FAST - length)
                        fast.fill((length shl 8 or symbol).toShort(), from, from + (1 shl (FAST - length)))
                    }
                    code++
                }
                code = code shl 1
            }
        }

        fun read(input: Input): Int {
            val next = input.peek16()
            val hit = fast[next shr (16 - FAST)].toInt()
            if (hit != 0) {
                input.skip(hit shr 8)
                return hit and 0xFF
            }
            for (length in FAST + 1..16) {
                val offset = (next shr (16 - length)) - first[length]
                if (offset >= 0 && offset < counts[length]) {
                    input.skip(length)
                    return symbols[index[length] + offset]
                }
            }
            throw Ds2pException("the raw image is damaged")
        }

        companion object {
            const val FAST = 10

            /** The shortest code for these frequencies (T.81, section K.2). */
            fun optimal(frequency: LongArray): Huffman {
                val freq = frequency.copyOf()
                freq[17] = 1 // reserves the code of all ones, which is not allowed
                val size = IntArray(18)
                val next = IntArray(18) { -1 }
                while (true) {
                    var a = -1
                    var b = -1
                    for (i in 0..17) {
                        if (freq[i] == 0L) continue
                        if (a < 0 || freq[i] <= freq[a]) {
                            b = a
                            a = i
                        } else if (b < 0 || freq[i] <= freq[b]) {
                            b = i
                        }
                    }
                    if (b < 0) break
                    freq[a] += freq[b]
                    freq[b] = 0
                    var i = a
                    while (true) { size[i]++; if (next[i] < 0) break; i = next[i] }
                    next[i] = b
                    i = b
                    while (true) { size[i]++; if (next[i] < 0) break; i = next[i] }
                }
                val counts = IntArray(18)
                size.forEach { if (it > 0) counts[it]++ }
                if (counts[17] > 0) { // at most two codes: shorten them to 16 bits
                    var j = 15
                    while (counts[j] == 0) j--
                    counts[17] -= 2
                    counts[16]++
                    counts[j + 1] += 2
                    counts[j]--
                }
                counts[(16 downTo 1).first { counts[it] > 0 }]-- // the reserved code
                val symbols = (0..16).filter { size[it] > 0 }.sortedBy { size[it] }
                return Huffman(counts, symbols.toIntArray())
            }
        }
    }

    private class Input(private val buf: ByteArray, var pos: Int, private val end: Int) {
        private var acc = 0L
        private var have = 0
        private var missing = 0

        private fun fill() {
            while (have <= 48) {
                var b = 0
                if (pos < end && buf[pos].toInt() != -1) {
                    b = buf.u8(pos++)
                } else if (pos + 1 < end && buf[pos + 1].toInt() == 0) {
                    b = 0xFF
                    pos += 2
                } else if (++missing > 64) { // a marker or the end: only padding may follow
                    throw Ds2pException("the raw image is damaged")
                }
                acc = acc shl 8 or b.toLong()
                have += 8
            }
        }

        fun peek16(): Int {
            if (have < 16) fill()
            return (acc shr (have - 16)).toInt() and 0xFFFF
        }

        fun skip(count: Int) {
            have -= count
        }

        fun bits(count: Int): Int {
            val value = peek16() shr (16 - count)
            have -= count
            return value
        }

        fun restart() {
            acc = 0
            have = 0
            missing = 0
            if (buf.u8(pos) == 0xFF && buf.u8(pos + 1) in 0xD0..0xD7) pos += 2
            else throw Ds2pException("the raw image is damaged")
        }
    }

    private class Decoder(private val buf: ByteArray, private var pos: Int, private val end: Int) {
        private val tables = arrayOfNulls<Huffman>(4)
        private var width = 0
        private var height = 0
        private var components = 0
        private var bits = 0
        private var restart = 0

        fun run(): LosslessJpeg {
            if (pos + 2 > end || buf.u16(pos, true) != 0xFFD8) throw Ds2pException("the raw image is damaged")
            pos += 2
            while (pos + 4 <= end && buf.u8(pos) == 0xFF) {
                val marker = buf.u8(pos + 1)
                val at = pos + 4
                pos += 2 + buf.u16(pos + 2, true)
                when (marker) {
                    0xC3 -> frame(at)
                    0xC4 -> huffman(at, pos)
                    0xDD -> restart = buf.u16(at, true)
                    0xDA -> return scan(at)
                    in 0xC0..0xCF -> throw Ds2pException("the raw image of this DNG is not compressed losslessly")
                }
            }
            throw Ds2pException("the raw image is damaged")
        }

        private fun frame(at: Int) {
            bits = buf.u8(at)
            height = buf.u16(at + 1, true)
            width = buf.u16(at + 3, true)
            components = buf.u8(at + 5)
            val sampled = (0 until components).any { buf.u8(at + 7 + 3 * it) != 0x11 }
            if (sampled || bits !in 2..16 || components !in 1..4 || width == 0 || height == 0) {
                throw Ds2pException("unsupported raw image compression")
            }
        }

        private fun huffman(from: Int, to: Int) {
            var at = from
            while (at < to) {
                val slot = buf.u8(at) and 3
                val counts = IntArray(18)
                for (i in 1..16) counts[i] = buf.u8(at + i)
                val symbols = IntArray(counts.sum()) { i -> buf.u8(at + 17 + i) }
                tables[slot] = Huffman(counts, symbols)
                at += 17 + symbols.size
            }
        }

        private fun scan(at: Int): LosslessJpeg {
            if (components == 0 || buf.u8(at) != components) throw Ds2pException("unsupported raw image compression")
            val table = Array(components) {
                tables[buf.u8(at + 2 + 2 * it) shr 4 and 3] ?: throw Ds2pException("the raw image is damaged")
            }
            val predictor = buf.u8(at + 1 + 2 * components)
            val shift = buf.u8(at + 3 + 2 * components) and 15
            val total = width.toLong() * height * components
            // A sample takes at least one bit; do not reserve memory for less.
            if (predictor !in 1..7 || total > (end - pos) * 8L + 64) throw Ds2pException("the raw image is damaged")

            val out = ShortArray(total.toInt())
            val input = Input(buf, pos, end)
            val row = width * components
            var firstRow = 0 // rows after a restart are predicted like the first
            var units = 0
            var i = 0
            for (y in 0 until height) for (x in 0 until width) {
                var fresh = false
                if (restart > 0 && units == restart) {
                    input.restart()
                    units = 0
                    firstRow = y
                    fresh = true
                }
                units++
                for (c in 0 until components) {
                    val category = table[c].read(input)
                    val difference = when (category) {
                        0 -> 0
                        16 -> 32768
                        else -> input.bits(category).let { if (it < 1 shl (category - 1)) it - (1 shl category) + 1 else it }
                    }
                    val prediction = if (fresh || (y == firstRow && x == 0)) {
                        1 shl (bits - shift - 1)
                    } else if (y == firstRow) {
                        out[i - components].toInt()
                    } else if (x == 0) {
                        out[i - row].toInt()
                    } else {
                        val a = out[i - components].toInt() and 0xFFFF
                        val b = out[i - row].toInt() and 0xFFFF
                        val d = out[i - row - components].toInt() and 0xFFFF
                        when (predictor) {
                            1 -> a
                            2 -> b
                            3 -> d
                            4 -> a + b - d
                            5 -> a + (b - d shr 1)
                            6 -> b + (a - d shr 1)
                            else -> a + b shr 1
                        }
                    }
                    out[i++] = (prediction + difference).toShort()
                }
            }
            if (shift > 0) for (k in out.indices) out[k] = (out[k].toInt() shl shift).toShort()
            return LosslessJpeg(width, height, components, bits, out)
        }
    }
}
