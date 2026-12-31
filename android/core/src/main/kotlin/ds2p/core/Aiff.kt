package ds2p.core

import kotlin.math.pow
import kotlin.math.roundToLong

/** Locates the sample data inside an AIFF or AIFF-C file. */
internal class Aiff(
    val float: Boolean, // or signed integers, even with 8 bits
    val little: Boolean,
    val channels: Int,
    val rate: Long,
    val sampleBytes: Int,
    val start: Int, // range of whole sample frames in the file
    val end: Int,
) {
    companion object {
        fun isAiff(buf: ByteArray) = buf.hasAt(0, "FORM") && (buf.hasAt(8, "AIFF") || buf.hasAt(8, "AIFC"))

        fun parse(buf: ByteArray): Aiff {
            var common = -1
            var commonSize = 0L
            var start = -1
            var end = 0
            var pos = 12L
            while (pos + 8 <= buf.size) {
                val size = buf.u32(pos.toInt() + 4, true)
                val at = pos.toInt() + 8
                val chunkEnd = minOf(at + size, buf.size.toLong())
                if (buf.hasAt(pos.toInt(), "COMM")) {
                    common = at
                    commonSize = chunkEnd - at
                } else if (buf.hasAt(pos.toInt(), "SSND") && at + 8 <= buf.size) {
                    end = chunkEnd.toInt()
                    start = minOf(at + 8 + buf.u32(at, true), chunkEnd).toInt()
                }
                pos = at + size + (size and 1)
            }
            if (common < 0 || commonSize < 18 || start < 0) throw Ds2pException("AIFF file is damaged or has no sound")

            val channels = buf.u16(common, true)
            val bits = buf.u16(common + 6, true)
            val form = if (buf.hasAt(8, "AIFC") && commonSize >= 22) String(buf, common + 18, 4, Charsets.ISO_8859_1) else "NONE"
            val float = form in listOf("fl32", "FL32", "fl64", "FL64")
            if (!float && form !in listOf("NONE", "twos", "sowt", "in24", "in32")) {
                throw Ds2pException("unsupported AIFF compression; only PCM and float are supported")
            }
            val width = (bits + 7) / 8
            if (channels == 0 || width !in (if (float) listOf(4, 8) else listOf(1, 2, 3, 4))) {
                throw Ds2pException("unsupported AIFF encoding ($bits-bit)")
            }
            // The rate is an 80-bit floating point number.
            val exponent = buf.u16(common + 8, true) - 16383 - 31
            val rate = (buf.u32(common + 10, true) * 2.0.pow(exponent) + buf.u32(common + 14, true) * 2.0.pow(exponent - 32))
            if (!(rate >= 0.5 && rate < 4294967295.0)) throw Ds2pException("AIFF file has an invalid sample rate")
            end -= (end - start) % (width * channels)
            return Aiff(float, form == "sowt", channels, rate.roundToLong(), width, start, end)
        }
    }
}
