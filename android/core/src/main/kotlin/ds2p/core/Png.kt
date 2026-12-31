package ds2p.core

import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import kotlin.math.abs

/** A picture with 8 bits per colour; [data] holds [channels] interleaved bytes per pixel. */
class Picture(val width: Int, val height: Int, val channels: Int, val data: ByteArray) {
    val hasAlpha get() = channels == 2 || channels == 4

    /** PNG chunks about colours and resolution, to be kept as they are. */
    internal var extras: List<Pair<String, ByteArray>> = emptyList()
}

/**
 * Exact PNG reading and writing. Platform decoders may convert colours or transparency, which would
 * destroy data in the lowest bits.
 */
internal object Png {
    private val SIGNATURE = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
    private val KEPT = setOf("iCCP", "sRGB", "gAMA", "cHRM", "pHYs")
    private val CHANNELS = mapOf(0 to 1, 2 to 3, 4 to 2, 6 to 4)

    fun isPng(buf: ByteArray) = buf.size > 8 && SIGNATURE.indices.all { buf[it] == SIGNATURE[it] }

    /** Returns null for rarely used kinds of PNG: palettes, 16-bit, interlaced or animated. */
    fun read(buf: ByteArray): Picture? {
        val damaged = Ds2pException("PNG file is damaged or incomplete")
        var pos = 8
        var width = 0
        var height = 0
        var channels = 0
        val packed = ByteArrayOutputStream()
        val extras = mutableListOf<Pair<String, ByteArray>>()
        while (true) {
            if (pos + 12L > buf.size) throw damaged
            val size = buf.u32(pos, true)
            if (pos + 12 + size > buf.size) throw damaged
            val type = String(buf, pos + 4, 4, Charsets.ISO_8859_1)
            val at = pos + 8
            when (type) {
                "IHDR" -> {
                    if (size < 13L) throw damaged
                    val sides = buf.u32(at, true) to buf.u32(at + 4, true)
                    if (sides.first !in 1..100_000 || sides.second !in 1..100_000) throw damaged
                    width = sides.first.toInt()
                    height = sides.second.toInt()
                    channels = CHANNELS[buf.u8(at + 9)] ?: return null
                    if (buf.u8(at + 8) != 8 || buf.u8(at + 12) != 0) return null
                }
                "acTL", "tRNS" -> return null
                "IDAT" -> packed.write(buf, at, size.toInt())
                in KEPT -> extras += type to buf.copyOfRange(at, at + size.toInt())
                "IEND" -> break
            }
            pos += 12 + size.toInt()
        }
        val stride = width.toLong() * channels
        if (channels == 0 || (stride + 1) * height > Int.MAX_VALUE - 16) throw damaged
        val lines = inflate(packed.toByteArray()) ?: throw damaged
        if (lines.size < (stride + 1) * height) throw damaged
        val data = unfilter(lines, stride.toInt(), height, channels) ?: throw damaged
        return Picture(width, height, channels, data).also { it.extras = extras }
    }

    private fun unfilter(lines: ByteArray, stride: Int, height: Int, step: Int): ByteArray? {
        val out = ByteArray(stride * height)
        for (y in 0 until height) {
            val filter = lines[y * (stride + 1)].toInt()
            if (filter !in 0..4) return null
            for (x in 0 until stride) {
                val i = y * stride + x
                val left = if (x >= step) out.u8(i - step) else 0
                val up = if (y > 0) out.u8(i - stride) else 0
                val corner = if (x >= step && y > 0) out.u8(i - stride - step) else 0
                val prediction = when (filter) {
                    1 -> left
                    2 -> up
                    3 -> (left + up) / 2
                    4 -> paeth(left, up, corner)
                    else -> 0
                }
                out[i] = (lines[y * (stride + 1) + 1 + x] + prediction).toByte()
            }
        }
        return out
    }

    private fun paeth(a: Int, b: Int, c: Int): Int {
        val pa = abs(b - c)
        val pb = abs(a - c)
        val pc = abs(a + b - 2 * c)
        return if (pa <= pb && pa <= pc) a else if (pb <= pc) b else c
    }

    fun write(picture: Picture): ByteArray {
        val stride = picture.width * picture.channels
        val step = picture.channels
        val data = picture.data
        if ((stride + 1L) * picture.height > Int.MAX_VALUE - 16) throw Ds2pException("the picture is too large")
        val lines = ByteArray((stride + 1) * picture.height)
        val trial = Array(2) { ByteArray(stride) }
        for (y in 0 until picture.height) {
            // Use whichever of "left" and "Paeth" gives the smaller differences.
            val sums = LongArray(2)
            for (x in 0 until stride) {
                val i = y * stride + x
                val left = if (x >= step) data.u8(i - step) else 0
                val up = if (y > 0) data.u8(i - stride) else 0
                val corner = if (x >= step && y > 0) data.u8(i - stride - step) else 0
                trial[0][x] = (data[i] - left).toByte()
                trial[1][x] = (data[i] - paeth(left, up, corner)).toByte()
                sums[0] += abs(trial[0][x].toInt()).toLong()
                sums[1] += abs(trial[1][x].toInt()).toLong()
            }
            val best = if (sums[0] <= sums[1]) 0 else 1
            lines[y * (stride + 1)] = if (best == 0) 1 else 4
            trial[best].copyInto(lines, y * (stride + 1) + 1)
        }
        val head = ByteArray(13)
        head.put32(0, picture.width.toLong(), true)
        head.put32(4, picture.height.toLong(), true)
        head[8] = 8
        head[9] = CHANNELS.entries.first { it.value == step }.key.toByte()
        val chunks = listOf("IHDR" to head) + picture.extras + listOf("IDAT" to deflate(lines), "IEND" to ByteArray(0))
        return join(listOf(SIGNATURE) + chunks.flatMap { (type, content) ->
            val name = type.toByteArray()
            val crc = CRC32().apply { update(name); update(content) }.value
            listOf(
                ByteArray(4).also { it.put32(0, content.size.toLong(), true) }, name, content,
                ByteArray(4).also { it.put32(0, crc, true) },
            )
        })
    }
}
