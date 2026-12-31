package ds2p.core

import kotlin.math.pow
import kotlin.math.roundToInt

/** The parts of the TIFF structure that DNG files need. */
internal class Tiff(val buf: ByteArray) {
    class Entry(val type: Int, val count: Int, val at: Int)

    val big = buf.hasAt(0, "MM")
    val directories: List<Map<Int, Entry>>

    init {
        if (!isTiff(buf)) throw Ds2pException("not a DNG file")
        val main = directory(u32(4))
        directories = listOf(main) + longs(main, SUB_IFDS).map(::directory)
    }

    private fun damaged(): Nothing = throw Ds2pException("DNG file is damaged or incomplete")

    private fun u32(at: Int) = if (at + 4 <= buf.size) buf.u32(at, big) else damaged()

    private fun directory(offset: Long): Map<Int, Entry> {
        if (offset + 2 > buf.size) damaged()
        val at = offset.toInt()
        val count = buf.u16(at, big)
        if (at + 2 + 12L * count > buf.size) damaged()
        return (0 until count).associate {
            val entry = at + 2 + 12 * it
            val type = buf.u16(entry + 2, big)
            val values = u32(entry + 4)
            val size = values * SIZES.getOrElse(type) { 1 }
            val place = if (size <= 4) entry + 8L else u32(entry + 8)
            // Entries that point outside are only a problem if they are needed.
            val valid = place + size <= buf.size
            buf.u16(entry, big) to Entry(type, if (valid) values.toInt() else -1, if (valid) place.toInt() else 0)
        }
    }

    fun longs(directory: Map<Int, Entry>, tag: Int): List<Long> {
        val e = directory[tag] ?: return emptyList()
        if (e.count < 0) damaged()
        return when (e.type) {
            1, 7 -> List(e.count) { buf.u8(e.at + it).toLong() }
            3 -> List(e.count) { buf.u16(e.at + 2 * it, big).toLong() }
            4, 13 -> List(e.count) { buf.u32(e.at + 4 * it, big) }
            else -> damaged()
        }
    }

    fun int(directory: Map<Int, Entry>, tag: Int, default: Int? = null): Int {
        val value = longs(directory, tag).firstOrNull() ?: return default ?: damaged()
        return if (value <= Int.MAX_VALUE) value.toInt() else damaged()
    }

    fun bytes(directory: Map<Int, Entry>, tag: Int): ByteArray? {
        val e = directory[tag] ?: return null
        return if (e.count < 0) damaged() else buf.copyOfRange(e.at, e.at + e.count)
    }

    companion object {
        const val SUBFILE = 254
        const val WIDTH = 256
        const val HEIGHT = 257
        const val BITS = 258
        const val COMPRESSION = 259
        const val PHOTOMETRIC = 262
        const val STRIP_OFFSETS = 273
        const val SAMPLES = 277
        const val ROWS_PER_STRIP = 278
        const val STRIP_COUNTS = 279
        const val PLANAR = 284
        const val TILE_WIDTH = 322
        const val TILE_LENGTH = 323
        const val TILE_OFFSETS = 324
        const val TILE_COUNTS = 325
        const val SUB_IFDS = 330
        const val DNG_VERSION = 50706
        const val LINEARIZATION = 50712
        const val PRIVATE_DATA = 50740
        const val ACTIVE_AREA = 50829
        const val RAW_DIGEST = 50972
        const val ROW_INTERLEAVE = 50975
        const val NEW_RAW_DIGEST = 51111
        const val CFA = 32803
        const val LINEAR_RAW = 34892
        private val SIZES = intArrayOf(1, 1, 1, 2, 4, 8, 1, 1, 2, 4, 8, 4, 8, 4)

        fun isTiff(buf: ByteArray) =
            buf.size >= 8 && (buf.hasAt(0, "II*\u0000") || buf.hasAt(0, "MM\u0000*"))
    }
}

/** The raw image of a DNG, stored in tiles or strips. */
internal class RawImage(val tiff: Tiff) {
    private val ifd = tiff.directories.firstOrNull {
        tiff.int(it, Tiff.PHOTOMETRIC, 0).let { p -> p == Tiff.CFA || p == Tiff.LINEAR_RAW } &&
            tiff.int(it, Tiff.SUBFILE, 0) == 0
    } ?: throw Ds2pException("DNG has no raw image")

    val width = tiff.int(ifd, Tiff.WIDTH)
    val height = tiff.int(ifd, Tiff.HEIGHT)
    val samples = tiff.int(ifd, Tiff.SAMPLES, 1)
    val compression = tiff.int(ifd, Tiff.COMPRESSION, 1)
    val bits: Int
    private val tiled = Tiff.TILE_OFFSETS in ifd
    val offsetEntry = ifd[if (tiled) Tiff.TILE_OFFSETS else Tiff.STRIP_OFFSETS]
    val countEntry = ifd[if (tiled) Tiff.TILE_COUNTS else Tiff.STRIP_COUNTS]
    val places: List<Pair<Int, Int>> // position and size of every block
    private val blockWidth = if (tiled) tiff.int(ifd, Tiff.TILE_WIDTH) else width
    private val blockHeight =
        if (tiled) tiff.int(ifd, Tiff.TILE_LENGTH) else minOf(height.toLong(), rowsPerStrip()).toInt()

    init {
        val depths = tiff.longs(ifd, Tiff.BITS).distinct()
        bits = depths.singleOrNull()?.toInt() ?: throw Ds2pException("unsupported raw image in this DNG")
        val offsets = tiff.longs(ifd, if (tiled) Tiff.TILE_OFFSETS else Tiff.STRIP_OFFSETS)
        val counts = tiff.longs(ifd, if (tiled) Tiff.TILE_COUNTS else Tiff.STRIP_COUNTS)
        if (width <= 0 || height <= 0 || blockWidth <= 0 || blockHeight <= 0 || samples !in 1..4 ||
            width.toLong() * height * samples > Int.MAX_VALUE - 16 ||
            blockWidth.toLong() * blockHeight * samples > Int.MAX_VALUE - 16 ||
            offsets.size != counts.size || offsets.size != ceilDiv(width, blockWidth) * ceilDiv(height, blockHeight) ||
            offsets.indices.any { offsets[it] + counts[it] > tiff.buf.size }
        ) throw Ds2pException("DNG file is damaged or incomplete")
        if (samples > 1 && tiff.int(ifd, Tiff.PLANAR, 1) != 1 || tiff.int(ifd, Tiff.ROW_INTERLEAVE, 1) != 1) {
            throw Ds2pException("unsupported raw image in this DNG")
        }
        places = offsets.indices.map { offsets[it].toInt() to counts[it].toInt() }
    }

    private fun rowsPerStrip() = tiff.longs(ifd, Tiff.ROWS_PER_STRIP).firstOrNull() ?: Long.MAX_VALUE

    private fun unsupported(): Nothing =
        throw Ds2pException("DNGs of this type are not supported (compression $compression, $bits-bit)")

    fun jpeg(number: Int) = places[number].let { (at, size) -> LosslessJpeg.decode(tiff.buf, at, size) }

    /** The samples of a block, row by row. */
    private fun block(number: Int): ShortArray {
        val rows = if (tiled) blockHeight else minOf(blockHeight, height - number * blockHeight)
        val row = blockWidth * samples
        if (compression == 7) {
            val data = jpeg(number).data
            if (data.size < row * rows) throw Ds2pException("DNG file is damaged or incomplete")
            return data
        }
        if (compression != 1 || bits !in listOf(8, 10, 12, 14, 16)) unsupported()
        val (start, size) = places[number]
        val stride = ceilDiv(row * bits, 8)
        if (size < stride.toLong() * rows) throw Ds2pException("DNG file is damaged or incomplete")
        val buf = tiff.buf
        val out = ShortArray(row * rows)
        for (y in 0 until rows) {
            val at = start + y * stride
            if (bits == 16) {
                for (x in 0 until row) out[y * row + x] = buf.u16(at + 2 * x, tiff.big).toShort()
            } else {
                var acc = 0
                var have = 0
                var next = at
                for (x in 0 until row) {
                    while (have < bits) {
                        acc = acc shl 8 or buf.u8(next++)
                        have += 8
                    }
                    have -= bits
                    out[y * row + x] = (acc shr have and ((1 shl bits) - 1)).toShort()
                }
            }
        }
        return out
    }

    /** All samples of the picture, row by row. */
    fun pixels(): ShortArray {
        val out = ShortArray(width * height * samples)
        val across = ceilDiv(width, blockWidth)
        parallel(places.size) { number ->
            val data = block(number)
            val left = number % across * blockWidth
            val top = number / across * blockHeight
            val used = minOf(blockWidth, width - left) * samples
            for (y in 0 until minOf(blockHeight, height - top)) {
                val from = y * blockWidth * samples
                data.copyInto(out, ((top + y) * width + left) * samples, from, from + used)
            }
        }
        val curve = tiff.longs(ifd, Tiff.LINEARIZATION)
        if (curve.isNotEmpty()) {
            for (i in out.indices) out[i] = curve[minOf(out[i].toInt() and 0xFFFF, curve.size - 1)].toShort()
        }
        return out
    }

    /** Top, left, bottom and right of the part that holds the picture. */
    fun activeArea(): List<Int> {
        val area = tiff.longs(ifd, Tiff.ACTIVE_AREA).map { it.toInt() }
        val (top, left, bottom, right) = area.takeIf { it.size == 4 } ?: return listOf(0, 0, height, width)
        val valid = top in 0 until bottom && left in 0 until right && bottom <= height && right <= width
        return if (valid) area else listOf(0, 0, height, width)
    }
}

/** Writes DNG files with one 16-bit monochrome raw image. */
internal object DngWriter {
    const val MAX_SIDE = 64992 // Adobe allows 65000, tiles need multiples of 16
    private const val TILE_PIXELS = 1 shl 16

    /** A good tile height for pictures of this width. */
    fun tileRows(width: Int) = ceilDiv(TILE_PIXELS, width * 16) * 16

    private class Tag(val type: Int, val count: Int, val data: ByteArray)

    private fun shorts(vararg v: Int) = Tag(3, v.size, ByteArray(v.size * 2).also { v.forEachIndexed { i, x -> it.put16(2 * i, x) } })
    private fun longs(v: List<Long>) = Tag(4, v.size, ByteArray(v.size * 4).also { v.forEachIndexed { i, x -> it.put32(4 * i, x) } })
    private fun longs(v: Int) = longs(listOf(v.toLong()))
    private fun ascii(v: String) = Tag(2, v.length + 1, (v + "\u0000").toByteArray())
    private fun raw(v: ByteArray) = Tag(1, v.size, v)

    private fun imageTags(
        width: Int, height: Int, bits: Int, blocks: List<ByteArray>, tileRows: Int?, offset: Long, subfile: Int, photometric: Int,
    ): MutableMap<Int, Tag> {
        val counts = blocks.map { it.size.toLong() }
        val offsets = longs(counts.runningFold(offset, Long::plus).dropLast(1))
        val tags = mutableMapOf(
            Tiff.SUBFILE to longs(subfile), Tiff.WIDTH to longs(width), Tiff.HEIGHT to longs(height),
            Tiff.BITS to shorts(bits), Tiff.COMPRESSION to shorts(if (tileRows != null) 7 else 1),
            Tiff.PHOTOMETRIC to shorts(photometric), Tiff.SAMPLES to shorts(1), Tiff.PLANAR to shorts(1),
        )
        if (tileRows != null) {
            tags[Tiff.TILE_WIDTH] = longs(width)
            tags[Tiff.TILE_LENGTH] = longs(tileRows)
            tags[Tiff.TILE_OFFSETS] = offsets
            tags[Tiff.TILE_COUNTS] = longs(counts)
        } else {
            tags[Tiff.STRIP_OFFSETS] = offsets
            tags[Tiff.ROWS_PER_STRIP] = longs(height)
            tags[Tiff.STRIP_COUNTS] = longs(counts)
        }
        return tags
    }

    private fun packDirectory(tags: Map<Int, Tag>, offset: Int): ByteArray {
        val table = ByteArray(2 + 12 * tags.size + 4)
        val extra = mutableListOf(table)
        var extraAt = offset + table.size
        table.put16(0, tags.size)
        tags.toSortedMap().entries.forEachIndexed { i, (number, tag) ->
            val at = 2 + 12 * i
            table.put16(at, number)
            table.put16(at + 2, tag.type)
            table.put32(at + 4, tag.count.toLong())
            if (tag.data.size > 4) {
                table.put32(at + 8, extraAt.toLong())
                extra += tag.data
                extra += ByteArray(tag.data.size and 1)
                extraAt += tag.data.size + (tag.data.size and 1)
            } else {
                tag.data.copyInto(table, at + 8)
            }
        }
        return join(extra)
    }

    /** Builds a DNG from tiles of [rows] rows that are as wide as the picture. */
    fun write(pixels: ShortArray, width: Int, private: ByteArray, rows: Int, white: Int, previewSide: Int): ByteArray {
        val height = pixels.size / width
        val step = ceilDiv(maxOf(width, height), previewSide)
        val previewWidth = ceilDiv(width, step)
        val previewHeight = ceilDiv(height, step)
        val preview = ByteArray(previewWidth * previewHeight) {
            val value = pixels[it / previewWidth * step * width + it % previewWidth * step].toInt() and 0xFFFF
            (255 * (value.toDouble() / white).pow(1 / 2.2)).roundToInt().toByte()
        }

        var blocks = parallel(height / rows) { LosslessJpeg.encode(pixels, it * rows * width, width, rows, 1, 16) }
        var tileRows: Int? = rows
        if (blocks.sumOf { it.size.toLong() } >= pixels.size * 2L) { // e.g. white noise
            tileRows = null
            if (pixels.size > Int.MAX_VALUE / 2 - 16) throw Ds2pException("the file would be too large")
            blocks = listOf(ByteArray(pixels.size * 2).also { for (i in pixels.indices) it.put16(2 * i, pixels[i].toInt()) })
        }

        fun layout(subAt: Int, previewAt: Int, rawAt: Int): Pair<ByteArray, ByteArray> {
            val main = imageTags(previewWidth, previewHeight, 8, listOf(preview), null, previewAt.toLong(), 1, 1)
            main[271] = ascii("ds2p")
            main[272] = ascii("Sound")
            main[274] = shorts(1)
            main[305] = ascii("ds2p-encoder")
            main[Tiff.SUB_IFDS] = longs(subAt)
            main[Tiff.DNG_VERSION] = raw(byteArrayOf(1, 4, 0, 0))
            main[50707] = raw(byteArrayOf(1, 3, 0, 0))
            main[50708] = ascii("ds2p Sound")
            main[Tiff.PRIVATE_DATA] = raw(private)
            val sub = imageTags(width, height, 16, blocks, tileRows, rawAt.toLong(), 0, Tiff.LINEAR_RAW)
            sub[50714] = shorts(0)
            sub[50717] = longs(white)
            return packDirectory(main, 8) to packDirectory(sub, subAt)
        }

        // Directory sizes do not depend on the offsets, so measure first.
        val (mainSize, subSize) = layout(0, 0, 0).let { it.first.size to it.second.size }
        val subAt = 8 + mainSize
        val previewAt = subAt + subSize
        val rawAt = previewAt + preview.size + 15 and 15.inv()
        val (main, sub) = layout(subAt, previewAt, rawAt)
        val start = byteArrayOf(0x49, 0x49, 42, 0, 8, 0, 0, 0)
        val gap = ByteArray(rawAt - previewAt - preview.size)
        return join(listOf(start, main, sub, preview, gap) + blocks)
    }
}
