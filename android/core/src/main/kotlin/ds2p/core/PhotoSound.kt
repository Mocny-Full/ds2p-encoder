package ds2p.core

import java.io.ByteArrayOutputStream
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.Inflater
import kotlin.math.abs
import kotlin.math.round

/** Turns a photo into sound (a DNG from its sensor data), and gets the photo back. See photo.py. */
object PhotoSound {
    const val DEFAULT_RATE = 48000
    internal const val MAX_RATE = 768000
    private const val PHOTO_CHUNK = "ds2p"
    private const val PACKED_CHUNK = "ds2z"

    /**
     * Converts a photo to a 16-bit WAV or [flac], one sample per pixel. Its left half is the left channel, or with
     * [mono] whole rows play one after another. The sound carries the photo itself if [keepPhoto].
     * JPEG and rare kinds of PNG need the [decoder] of the platform.
     */
    fun sonify(
        photo: ByteArray, rate: Int = DEFAULT_RATE, keepPhoto: Boolean = true, mono: Boolean = false, flac: Boolean = false,
        decoder: PictureDecoder? = null,
    ): ByteArray {
        if (rate !in 1..MAX_RATE) throw Ds2pException("sample rate must be between 1 and $MAX_RATE")
        val source = if (isPicture(photo)) fromPicture(photo, decoder) else fromSensor(photo)
        val (top, left, bottom, right) = source.area
        fun brightness(y: Int, x: Int) = source.brightness(y, x)

        val channels = if (mono) 1 else 2
        val half = if (mono) right - left else (right - left + 1) / 2 // an odd middle column is in both
        val starts = if (mono) listOf(left) else listOf(left, right - half)
        val frames = half.toLong() * (bottom - top)
        if (frames * channels * 2 > Int.MAX_VALUE - 1024) throw Ds2pException("photo is too large for a WAV file")

        val means = DoubleArray(channels)
        for ((c, start) in starts.withIndex()) {
            var sum = 0.0
            for (y in top until bottom) for (x in start until start + half) sum += brightness(y, x)
            means[c] = sum / frames
        }
        var peak = 0.0
        for ((c, start) in starts.withIndex()) {
            for (y in top until bottom) for (x in start until start + half) peak = maxOf(peak, abs(brightness(y, x) - means[c]))
        }
        val scale = if (peak > 0) 32767 / peak else 0.0
        val samples = ByteArray((frames * channels * 2).toInt())
        for ((c, start) in starts.withIndex()) {
            var at = c * 2
            for (y in top until bottom) for (x in start until start + half) {
                samples.put16(at, round((brightness(y, x) - means[c]) * scale).toInt())
                at += channels * 2
            }
        }
        val extra = if (keepPhoto) pack(photo) else null
        if (!flac) return Wav.build16(samples, channels, rate, extra)
        val content = extra?.let { join(it.second) } ?: ByteArray(0)
        val step = Flac.BLOCK_MAX - 4
        val blocks = (content.indices step step).map {
            Flac.Block(Flac.APPLICATION, extra!!.first.toByteArray() + content.copyOfRange(it, minOf(it + step, content.size)))
        }
        return Flac.encode(Pcm(channels, rate, 16, samples), blocks)
    }

    /** The used area (top, left, bottom, right) and the brightness of the pixel in a row and column. */
    private class Source(val area: List<Int>, val brightness: (Int, Int) -> Float)

    private fun fromSensor(photo: ByteArray): Source {
        val tiff = Tiff(photo)
        if (Tiff.DNG_VERSION !in tiff.directories[0]) throw Ds2pException("not a DNG file")
        val raw = RawImage(tiff)
        val pixels = raw.pixels()
        val colours = minOf(raw.samples, 3)
        return Source(raw.activeArea()) { y, x ->
            val at = (y * raw.width + x) * raw.samples
            var sum = 0
            for (c in 0 until colours) sum += pixels[at + c].toInt() and 0xFFFF
            sum.toFloat() / colours
        }
    }

    private fun fromPicture(photo: ByteArray, decoder: PictureDecoder?): Source {
        val picture = readPicture(photo, decoder)
        val step = picture.channels
        val colours = if (picture.hasAlpha) step - 1 else step
        return Source(listOf(0, 0, picture.height, picture.width)) { y, x ->
            val at = (y * picture.width + x) * step
            var sum = 0
            for (c in 0 until colours) sum += picture.data.u8(at + c)
            sum.toFloat() / colours
        }
    }

    internal fun readPicture(photo: ByteArray, decoder: PictureDecoder?): Picture =
        (if (Png.isPng(photo)) Png.read(photo) else null) ?: decoder?.decode(photo) ?: throw Ds2pException("this picture cannot be read")

    private fun isJpeg(file: ByteArray) = file.size > 3 && file.u16(0, true) == 0xFFD8 && file.u8(2) == 0xFF

    /** Tells JPEG and PNG from raw photos. */
    internal fun isPicture(file: ByteArray) = isJpeg(file) || Png.isPng(file)

    /** The file type of a restored photo. */
    fun suffix(photo: ByteArray) = if (isJpeg(photo)) ".jpg" else if (Png.isPng(photo)) ".png" else ".dng"

    private fun pack(photo: ByteArray): Pair<String, List<ByteArray>> {
        val packed = deflate(photo)
        val small = packed.size < 0.99 * photo.size // most photos are compressed already
        return if (small) PACKED_CHUNK to listOf(sha256(photo), packed) else PHOTO_CHUNK to listOf(sha256(photo), photo)
    }

    private fun find(sound: ByteArray): Pair<String, ByteArray>? {
        val names = listOf(PACKED_CHUNK, PHOTO_CHUNK)
        if (!Flac.isFlac(sound)) {
            val chunk = Wav.chunks(sound).firstOrNull { it.id in names } ?: return null
            return chunk.id to sound.copyOfRange(chunk.start, chunk.end)
        }
        val blocks = Flac.blocks(sound).first.filter { it.type == Flac.APPLICATION }.map { it.data }
        val name = names.firstOrNull { name -> blocks.any { it.hasAt(0, name) } } ?: return null
        return name to join(blocks.filter { it.hasAt(0, name) }.map { it.copyOfRange(4, it.size) })
    }

    fun hasPhoto(sound: ByteArray) = (Wav.isWav(sound) || Flac.isFlac(sound)) && find(sound) != null

    /** Returns the original photo file from a WAV or FLAC made by [sonify]. */
    fun restore(sound: ByteArray, verify: Boolean = true): ByteArray {
        val (name, content) = find(sound) ?: throw Ds2pException("this sound contains no photo to restore")
        if (content.size < 32) throw Ds2pException("the photo stored in this sound is damaged")
        val photo = if (name == PACKED_CHUNK) {
            inflate(content, 32) ?: throw Ds2pException("the photo stored in this sound is damaged")
        } else {
            content.copyOfRange(32, content.size)
        }
        if (verify && !sha256(photo).contentEquals(content.copyOf(32))) {
            throw ChecksumException("the photo stored in this sound is damaged")
        }
        return photo
    }
}

internal fun deflate(data: ByteArray, level: Int = 6): ByteArray {
    val deflater = Deflater(level)
    try {
        deflater.setInput(data)
        deflater.finish()
        val out = ByteArrayOutputStream(data.size / 2 + 64)
        val buffer = ByteArray(1 shl 16)
        while (!deflater.finished()) out.write(buffer, 0, deflater.deflate(buffer))
        return out.toByteArray()
    } finally {
        deflater.end()
    }
}

/** Returns null if the data is damaged, larger than [limit], or not complete, unless [partial] is set. */
internal fun inflate(data: ByteArray, start: Int = 0, limit: Int = Int.MAX_VALUE, partial: Boolean = false): ByteArray? {
    val inflater = Inflater()
    try {
        inflater.setInput(data, start, data.size - start)
        val out = ByteArrayOutputStream(data.size * 2)
        val buffer = ByteArray(1 shl 16)
        while (!inflater.finished()) {
            val count = inflater.inflate(buffer)
            if (count == 0 && (inflater.needsInput() || inflater.needsDictionary())) return if (partial) out.toByteArray() else null
            if (count > limit - out.size()) return null
            out.write(buffer, 0, count)
        }
        return out.toByteArray()
    } catch (e: DataFormatException) {
        return null
    } finally {
        inflater.end()
    }
}
