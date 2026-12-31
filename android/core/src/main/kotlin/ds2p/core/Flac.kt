package ds2p.core

import java.security.MessageDigest
import kotlin.math.abs

/**
 * Samples as they are stored in a WAV: interleaved, little-endian, and unsigned if they have 8 bits.
 */
internal class Pcm(val channels: Int, val rate: Int, val bits: Int, val data: ByteArray) {
    val width get() = bits / 8
    val frames get() = data.size / (width * channels)

    fun read(index: Int): Int {
        val at = index * width
        return when (width) {
            1 -> data.u8(at) - 128
            2 -> data.u16(at).toShort().toInt()
            else -> data[at + 2].toInt() shl 16 or data.u16(at)
        }
    }

    /** The checksum that FLAC files hold. It covers signed samples. */
    fun md5(): ByteArray = MessageDigest.getInstance("MD5").run {
        if (width == 1) {
            val part = ByteArray(1 shl 16)
            for (from in data.indices step part.size) {
                val size = minOf(part.size, data.size - from)
                for (i in 0 until size) part[i] = (data.u8(from + i) xor 0x80).toByte()
                update(part, 0, size)
            }
        } else {
            update(data)
        }
        digest()
    }
}

/** Reads and writes FLAC files (RFC 9639) with 8, 16 or 24 bits, including their metadata blocks. */
internal object Flac {
    const val STREAMINFO = 0
    const val APPLICATION = 2
    const val SEEKTABLE = 3
    const val BLOCK_MAX = (1 shl 24) - 1
    private const val BLOCK_SIZE = 4096
    private const val MAX_RATE = 655350

    class Block(val type: Int, val data: ByteArray)

    fun isFlac(buf: ByteArray) = buf.hasAt(0, "fLaC")

    private fun damaged(): Nothing = throw Ds2pException("FLAC file is damaged or incomplete")

    /** The metadata blocks, and where the sound starts. */
    fun blocks(buf: ByteArray): Pair<List<Block>, Int> {
        val blocks = mutableListOf<Block>()
        var pos = 4
        while (true) {
            if (pos + 4 > buf.size) damaged()
            val end = pos + 4L + (buf.u8(pos + 1) shl 16) + buf.u16(pos + 2, true)
            if (end > buf.size) damaged()
            blocks += Block(buf.u8(pos) and 0x7F, buf.copyOfRange(pos + 4, end.toInt()))
            val last = buf.u8(pos) >= 0x80
            pos = end.toInt()
            if (last) return blocks to pos
        }
    }

    fun join(blocks: List<Block>, audio: List<ByteArray> = emptyList()): ByteArray =
        join(listOf("fLaC".toByteArray()) + blocks.flatMapIndexed { i, block ->
            val size = block.data.size
            val last = if (i == blocks.size - 1) 0x80 else 0
            listOf(byteArrayOf((last or block.type).toByte(), (size shr 16).toByte(), (size shr 8).toByte(), size.toByte()), block.data)
        } + audio)

    // ---------------------------------------------------------------- reading

    private class Input(val buf: ByteArray, var pos: Int) {
        private var acc = 0L
        private var have = 0

        /** Reads up to 32 bits. */
        fun bits(count: Int): Int {
            while (have < count) {
                if (pos >= buf.size) damaged()
                acc = acc shl 8 or buf.u8(pos++).toLong()
                have += 8
            }
            have -= count
            return (acc shr have and ((1L shl count) - 1)).toInt()
        }

        fun signed(count: Int): Int = if (count == 0) 0 else bits(count) shl (32 - count) shr (32 - count)

        fun unary(): Int {
            var zeros = 0
            while (bits(1) == 0) zeros++
            return zeros
        }

        /** Skips to the next whole byte and returns its position. */
        fun align(): Int {
            have -= have % 8
            pos -= have / 8
            have = 0
            return pos
        }
    }

    fun decode(buf: ByteArray): Pcm {
        val (blocks, start) = blocks(buf)
        val info = blocks.firstOrNull { it.type == STREAMINFO && it.data.size >= 34 }?.data ?: damaged()
        val rate = info.u16(10, true) shl 4 or (info.u8(12) shr 4)
        val channels = (info.u8(12) shr 1 and 7) + 1
        val bits = (info.u8(12) and 1 shl 4 or (info.u8(13) shr 4)) + 1
        val total = (info.u8(13) and 15).toLong() shl 32 or info.u32(14, true)
        if (rate == 0) damaged()
        if (bits !in listOf(8, 16, 24)) throw Ds2pException("$bits-bit FLAC files are not supported")
        val width = bits / 8
        val expected = total * channels * width // 0 if unknown
        if (expected > Int.MAX_VALUE - 1024) throw Ds2pException("this sound is too long")

        // Do not trust the header with reserving memory.
        var out = ByteArray(if (total > 0) minOf(expected, buf.size * 8L).toInt() else buf.size)
        var size = 0
        val input = Input(buf, start)
        val samples = Array(channels) { IntArray(0) }
        while (if (total > 0) size < expected else input.pos < buf.size) {
            val count = frame(input, samples, bits)
            val more = count * channels * width
            if (size + more.toLong() > Int.MAX_VALUE - 1024) throw Ds2pException("this sound is too long")
            if (size + more > out.size) out = out.copyOf(maxOf(size + more, minOf(out.size * 2L, Int.MAX_VALUE - 1024L).toInt()))
            for (i in 0 until count) for (c in 0 until channels) {
                val value = samples[c][i]
                if (width == 1) {
                    out[size++] = (value + 128).toByte()
                } else {
                    out[size++] = value.toByte()
                    out[size++] = (value shr 8).toByte()
                    if (width == 3) out[size++] = (value shr 16).toByte()
                }
            }
        }
        if (total > 0 && size.toLong() != expected) damaged()
        val pcm = Pcm(channels, rate, bits, if (size == out.size) out else out.copyOf(size))
        val md5 = info.copyOfRange(18, 34)
        if (md5.any { it.toInt() != 0 } && !md5.contentEquals(pcm.md5())) damaged()
        return pcm
    }

    /** Decodes one frame into [samples] and returns its length. */
    private fun frame(input: Input, samples: Array<IntArray>, bits: Int): Int {
        if (input.bits(15) != 0x7FFC) damaged()
        input.bits(1)
        val sizeCode = input.bits(4)
        val rateCode = input.bits(4)
        val mode = input.bits(4)
        input.bits(4) // sample size, the same as in the header
        var prefix = input.bits(8) // frame number, coded like UTF-8
        if (prefix >= 0xC0) while (prefix and 0x40 != 0) {
            input.bits(8)
            prefix = prefix shl 1
        }
        val count = when (sizeCode) {
            0 -> damaged()
            1 -> 192
            in 2..5 -> 576 shl (sizeCode - 2)
            6 -> input.bits(8) + 1
            7 -> input.bits(16) + 1
            else -> 256 shl (sizeCode - 8)
        }
        if (rateCode == 12) input.bits(8) else if (rateCode in 13..14) input.bits(16)
        input.bits(8) // checksum of this header; the MD5 covers everything
        if ((if (mode < 8) mode + 1 else 2) != samples.size || mode > 10) damaged()

        for (c in samples.indices) {
            if (samples[c].size < count) samples[c] = IntArray(count)
            val side = (mode == 8 && c == 1) || (mode == 9 && c == 0) || (mode == 10 && c == 1)
            subframe(input, samples[c], count, if (side) bits + 1 else bits)
        }
        when (mode) {
            8 -> for (i in 0 until count) samples[1][i] = samples[0][i] - samples[1][i]
            9 -> for (i in 0 until count) samples[0][i] += samples[1][i]
            10 -> for (i in 0 until count) {
                val side = samples[1][i]
                val sum = samples[0][i] shl 1 or (side and 1)
                samples[0][i] = sum + side shr 1
                samples[1][i] = sum - side shr 1
            }
        }
        input.align()
        input.bits(16) // checksum of this frame
        return count
    }

    private fun subframe(input: Input, out: IntArray, count: Int, fullBits: Int) {
        if (input.bits(1) != 0) damaged()
        val type = input.bits(6)
        val wasted = if (input.bits(1) == 1) input.unary() + 1 else 0
        val bits = fullBits - wasted
        if (bits <= 0) damaged()
        when {
            type == 0 -> out.fill(input.signed(bits), 0, count)
            type == 1 -> for (i in 0 until count) out[i] = input.signed(bits)
            type in 8..12 -> {
                val order = type - 8
                if (order > count) damaged()
                for (i in 0 until order) out[i] = input.signed(bits)
                residual(input, out, count, order)
                for (i in order until count) out[i] += fixed(out, i, order)
            }
            type >= 32 -> {
                val order = type - 31
                if (order > count) damaged()
                for (i in 0 until order) out[i] = input.signed(bits)
                val precision = input.bits(4) + 1
                val shift = input.signed(5)
                if (precision == 16 || shift < 0) damaged()
                val factors = IntArray(order) { input.signed(precision) }
                residual(input, out, count, order)
                for (i in order until count) {
                    var sum = 0L
                    for (k in 0 until order) sum += factors[k].toLong() * out[i - 1 - k]
                    out[i] += (sum shr shift).toInt()
                }
            }
            else -> damaged()
        }
        if (wasted > 0) for (i in 0 until count) out[i] = out[i] shl wasted
    }

    private fun residual(input: Input, out: IntArray, count: Int, order: Int) {
        val method = input.bits(2)
        if (method > 1) damaged()
        val size = if (method == 0) 4 else 5
        val split = input.bits(4)
        if (count and ((1 shl split) - 1) != 0 || count shr split < order) damaged()
        var i = order
        for (part in 1..(1 shl split)) {
            val end = (count shr split) * part
            val parameter = input.bits(size)
            if (parameter == (1 shl size) - 1) {
                val raw = input.bits(5)
                while (i < end) out[i++] = input.signed(raw)
            } else {
                while (i < end) {
                    val value = input.unary() shl parameter or input.bits(parameter)
                    out[i++] = value ushr 1 xor -(value and 1)
                }
            }
        }
    }

    private fun fixed(x: IntArray, i: Int, order: Int) = when (order) {
        0 -> 0
        1 -> x[i - 1]
        2 -> 2 * x[i - 1] - x[i - 2]
        3 -> 3 * x[i - 1] - 3 * x[i - 2] + x[i - 3]
        else -> 4 * x[i - 1] - 6 * x[i - 2] + 4 * x[i - 3] - x[i - 4]
    }

    // ---------------------------------------------------------------- writing

    /** Encodes samples and adds [extra] metadata blocks. */
    fun encode(pcm: Pcm, extra: List<Block> = emptyList()): ByteArray {
        if (pcm.rate !in 1..MAX_RATE) throw Ds2pException("cannot write FLAC at ${pcm.rate} Hz")
        if (pcm.channels > 8) throw Ds2pException("FLAC files have up to 8 channels")
        val total = pcm.frames
        val audio = parallel(ceilDiv(total, BLOCK_SIZE)) { encodeFrame(pcm, it, minOf(BLOCK_SIZE, total - it * BLOCK_SIZE)) }
        val info = ByteArray(34)
        info.put16(0, BLOCK_SIZE, true)
        info.put16(2, BLOCK_SIZE, true)
        info.put16(10, pcm.rate shr 4, true)
        info[12] = (pcm.rate shl 4 or (pcm.channels - 1 shl 1) or (pcm.bits - 1 shr 4)).toByte()
        info[13] = (pcm.bits - 1 shl 4).toByte()
        info.put32(14, total.toLong(), true)
        pcm.md5().copyInto(info, 18)
        return join(listOf(Block(STREAMINFO, info)) + extra, audio)
    }

    private class Output(capacity: Int) {
        var buf = ByteArray(capacity)
        var size = 0
        private var acc = 0L
        private var have = 0

        /** Writes up to 32 bits. */
        fun bits(value: Int, count: Int) {
            acc = acc shl count or (value.toLong() and ((1L shl count) - 1))
            have += count
            while (have >= 8) {
                have -= 8
                if (size == buf.size) buf = buf.copyOf(size * 2)
                buf[size++] = (acc shr have).toByte()
            }
        }

        fun align() {
            if (have > 0) bits(0, 8 - have)
        }
    }

    /** A channel and the cheapest way found to store it. */
    private class Plan(val samples: IntArray, val bits: Int) {
        val order: Int // of the predictor; -1 for a constant, -2 for plain samples
        val residual = IntArray(samples.size)
        val split: Int
        val parameters: IntArray
        val cost: Long

        init {
            val count = samples.size
            val plain = count.toLong() * bits
            var best = 0
            var bestSum = Long.MAX_VALUE
            for (k in 0..minOf(4, count)) {
                var sum = 0L
                for (i in minOf(4, count) until count) sum += abs(samples[i].toLong() - fixed(samples, i, k))
                if (sum < bestSum) {
                    bestSum = sum
                    best = k
                }
            }
            for (i in best until count) residual[i] = samples[i] - fixed(samples, i, best)

            var bestSplit = 0
            var bestCost = Long.MAX_VALUE
            var bestParameters = IntArray(0)
            var level = 0
            while (level <= 6 && count and ((1 shl level) - 1) == 0 && (count shr level > best || level == 0)) {
                val parts = 1 shl level
                val chosen = IntArray(parts)
                var cost = 0L
                for (part in 0 until parts) {
                    val from = maxOf(best, (count shr level) * part)
                    val to = (count shr level) * (part + 1)
                    var sum = 0L
                    for (i in from until to) sum += abs(residual[i].toLong())
                    // The best parameter is close to the logarithm of the mean.
                    val mean = if (to > from) 2 * sum / (to - from) else 0
                    val guess = maxOf(0, 63 - java.lang.Long.numberOfLeadingZeros(mean or 1))
                    var least = Long.MAX_VALUE
                    for (parameter in maxOf(0, guess - 1)..minOf(30, guess + 1)) {
                        var length = 5L + (1L + parameter) * (to - from)
                        for (i in from until to) length += zigzag(residual[i]) ushr parameter
                        if (length < least) {
                            least = length
                            chosen[part] = parameter
                        }
                    }
                    cost += least
                }
                if (cost < bestCost) {
                    bestCost = cost
                    bestSplit = level
                    bestParameters = chosen
                }
                level++
            }
            bestCost += best.toLong() * bits + 6
            split = bestSplit
            parameters = bestParameters
            when {
                samples.all { it == samples[0] } -> {
                    order = -1
                    cost = bits.toLong()
                }
                bestCost < plain -> {
                    order = best
                    cost = bestCost
                }
                else -> {
                    order = -2
                    cost = plain
                }
            }
        }

        private fun zigzag(value: Int): Int = value shl 1 xor (value shr 31)

        fun write(out: Output) {
            out.bits(when (order) { -1 -> 0; -2 -> 1; else -> 8 + order } shl 1, 8)
            if (order == -1) return out.bits(samples[0], bits)
            if (order == -2) return samples.forEach { out.bits(it, bits) }
            for (i in 0 until order) out.bits(samples[i], bits)
            val wide = parameters.any { it > 14 }
            out.bits(if (wide) 1 else 0, 2)
            out.bits(split, 4)
            var i = order
            for ((part, parameter) in parameters.withIndex()) {
                out.bits(parameter, if (wide) 5 else 4)
                val end = (samples.size shr split) * (part + 1)
                while (i < end) {
                    val value = zigzag(residual[i++])
                    var zeros = value ushr parameter
                    while (zeros >= 31) {
                        out.bits(0, 31)
                        zeros -= 31
                    }
                    out.bits(1, zeros + 1)
                    out.bits(value, parameter)
                }
            }
        }
    }

    private fun encodeFrame(pcm: Pcm, number: Int, count: Int): ByteArray {
        val channels = pcm.channels
        val from = number * BLOCK_SIZE
        val samples = Array(channels) { c -> IntArray(count) { pcm.read((from + it) * channels + c) } }
        var mode = channels - 1
        var plans = samples.map { Plan(it, pcm.bits) }
        if (channels == 2) {
            // Left and right are often similar, so storing their mean and difference can be shorter.
            val side = Plan(IntArray(count) { samples[0][it] - samples[1][it] }, pcm.bits + 1)
            val middle = Plan(IntArray(count) { samples[0][it] + samples[1][it] shr 1 }, pcm.bits)
            val options = listOf(1 to plans, 8 to listOf(plans[0], side), 9 to listOf(side, plans[1]), 10 to listOf(middle, side))
            val (bestMode, bestPlans) = options.minBy { (_, p) -> p.sumOf { it.cost } }
            mode = bestMode
            plans = bestPlans
        }

        val out = Output(count * channels * pcm.width + 64)
        out.bits(0xFFF8, 16)
        out.bits(if (count == BLOCK_SIZE) 12 else 7, 4)
        out.bits(0, 4) // rate as in the header
        out.bits(mode, 4)
        out.bits(when (pcm.bits) { 8 -> 1; 16 -> 4; else -> 6 } shl 1, 4)
        frameNumber(out, number)
        if (count != BLOCK_SIZE) out.bits(count - 1, 16)
        out.bits(crc(out.buf, out.size, 8), 8)
        plans.forEach { it.write(out) }
        out.align()
        out.bits(crc(out.buf, out.size, 16), 16)
        return out.buf.copyOf(out.size)
    }

    private fun frameNumber(out: Output, number: Int) {
        if (number < 0x80) return out.bits(number, 8)
        var more = 1 // further bytes with 6 bits each
        while (number shr (6 * more + 6 - more) != 0) more++
        out.bits(0xFF00 shr (more + 1) and 0xFF or (number shr (6 * more)), 8)
        for (i in more - 1 downTo 0) out.bits(0x80 or (number shr (6 * i) and 0x3F), 8)
    }

    private val tables = mapOf(8 to crcTable(0x07, 8), 16 to crcTable(0x8005, 16))

    private fun crcTable(polynomial: Int, bits: Int) = IntArray(256) {
        var value = it shl (bits - 8)
        repeat(8) { value = if (value shr (bits - 1) and 1 == 1) value shl 1 xor polynomial else value shl 1 }
        value and ((1 shl bits) - 1)
    }

    private fun crc(data: ByteArray, size: Int, bits: Int): Int {
        val table = tables.getValue(bits)
        var value = 0
        for (i in 0 until size) value = value shl 8 xor table[value shr (bits - 8) and 0xFF xor data.u8(i)] and ((1 shl bits) - 1)
        return value
    }
}
