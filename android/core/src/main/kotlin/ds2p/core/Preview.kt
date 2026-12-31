package ds2p.core

import kotlin.math.pow

/** Small pictures of DNG files, to look at before saving. They have one (grey) or three channels. */
object Preview {
    /** The uncompressed preview in a DNG, if it has one, as in all files made from sounds. */
    fun embedded(dng: ByteArray, maxSide: Int): Picture? = attempt {
        val tiff = Tiff(dng)
        val main = tiff.directories[0]
        val width = tiff.int(main, Tiff.WIDTH)
        val height = tiff.int(main, Tiff.HEIGHT)
        val channels = tiff.int(main, Tiff.SAMPLES, 1)
        val size = width.toLong() * height * channels
        val expected = when (tiff.int(main, Tiff.PHOTOMETRIC, 0)) { 1 -> 1; 2 -> 3; else -> 0 }
        if (tiff.int(main, Tiff.COMPRESSION, 1) != 1 || tiff.longs(main, Tiff.BITS).any { it != 8L } || channels != expected ||
            tiff.int(main, Tiff.PLANAR, 1) != 1 || minOf(width, height) < 1 || maxOf(width, height) < 2 || size > dng.size
        ) return@attempt null
        val offsets = tiff.longs(main, Tiff.STRIP_OFFSETS)
        val counts = tiff.longs(main, Tiff.STRIP_COUNTS)
        if (offsets.size != counts.size || counts.sum() < size || offsets.indices.any { offsets[it] + counts[it] > dng.size }) {
            return@attempt null
        }
        val data = join(offsets.indices.map { dng.copyOfRange(offsets[it].toInt(), (offsets[it] + counts[it]).toInt()) })
        val step = ceilDiv(maxOf(width, height), maxSide)
        val small = Picture(ceilDiv(width, step), ceilDiv(height, step), channels, ByteArray(ceilDiv(width, step) * ceilDiv(height, step) * channels))
        for (y in 0 until small.height) for (x in 0 until small.width) for (c in 0 until channels) {
            small.data[(y * small.width + x) * channels + c] = data[(y * step * width + x * step) * channels + c]
        }
        small
    }

    /** The brightness of the raw image of any DNG that can become a sound. */
    fun raw(dng: ByteArray, maxSide: Int): Picture? = attempt {
        val raw = RawImage(Tiff(dng))
        val (top, left, bottom, right) = raw.activeArea()
        // Even steps, so that every dot covers all colours of the sensor.
        val step = maxOf(2, ceilDiv(ceilDiv(maxOf(right - left, bottom - top), maxSide), 2) * 2)
        val width = ceilDiv(right - left, step)
        val height = ceilDiv(bottom - top, step)
        val pixels = raw.pixels()
        val colours = minOf(raw.samples, 3)
        val mean = FloatArray(width * height)
        for (y in 0 until height) for (x in 0 until width) {
            var sum = 0L
            var count = 0
            for (v in top + y * step until minOf(top + (y + 1) * step, bottom)) {
                for (u in left + x * step until minOf(left + (x + 1) * step, right)) for (c in 0 until colours) {
                    sum += pixels[(v * raw.width + u) * raw.samples + c].toInt() and 0xFFFF
                    count++
                }
            }
            mean[y * width + x] = sum.toFloat() / count
        }
        val low = mean.min()
        val range = maxOf(mean.max() - low, 1f)
        Picture(width, height, 1, ByteArray(mean.size) { (255 * ((mean[it] - low) / range).pow(1 / 2.2f)).toInt().toByte() })
    }

    private fun attempt(work: () -> Picture?): Picture? = try {
        work()
    } catch (_: Ds2pException) {
        null
    }
}
