package ds2p.core

import java.io.ByteArrayOutputStream
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.Inflater
import kotlin.math.abs
import kotlin.math.round

/** Turns the sensor data of a DNG photo into sound, and gets the photo back. See photo.py. */
object PhotoSound {
    const val DEFAULT_RATE = 48000
    private const val MAX_RATE = 768000
    private const val PHOTO_CHUNK = "ds2p"
    private const val PACKED_CHUNK = "ds2z"

    /**
     * Converts a photo to a 16-bit WAV, one sample per pixel. Its left half is the left channel, or with
     * [mono] whole rows play one after another. The WAV carries the photo itself if [keepPhoto].
     */
    fun sonify(photo: ByteArray, rate: Int = DEFAULT_RATE, keepPhoto: Boolean = true, mono: Boolean = false): ByteArray {
        if (rate !in 1..MAX_RATE) throw Ds2pException("sample rate must be between 1 and $MAX_RATE")
        val tiff = Tiff(photo)
        if (Tiff.DNG_VERSION !in tiff.directories[0]) throw Ds2pException("not a DNG file")
        val raw = RawImage(tiff)
        val pixels = raw.pixels()
        val (top, left, bottom, right) = raw.activeArea()
        val colours = minOf(raw.samples, 3)
        fun brightness(y: Int, x: Int): Float {
            val at = (y * raw.width + x) * raw.samples
            var sum = 0
            for (c in 0 until colours) sum += pixels[at + c].toInt() and 0xFFFF
            return sum.toFloat() / colours
        }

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
        return Wav.build16(samples, channels, rate, if (keepPhoto) pack(photo) else null)
    }

    private fun pack(photo: ByteArray): Pair<String, List<ByteArray>> {
        val packed = deflate(photo)
        val small = packed.size < 0.99 * photo.size // most photos are compressed already
        return if (small) PACKED_CHUNK to listOf(sha256(photo), packed) else PHOTO_CHUNK to listOf(sha256(photo), photo)
    }

    internal fun isFlac(buf: ByteArray) = buf.hasAt(0, "fLaC")

    private fun find(sound: ByteArray): Pair<String, ByteArray>? {
        val names = listOf(PACKED_CHUNK, PHOTO_CHUNK)
        if (!isFlac(sound)) {
            val chunk = Wav.chunks(sound).firstOrNull { it.id in names } ?: return null
            return chunk.id to sound.copyOfRange(chunk.start, chunk.end)
        }
        val blocks = mutableListOf<ByteArray>()
        var name = ""
        var pos = 4
        while (pos + 4 <= sound.size) {
            val kind = sound.u8(pos)
            val end = pos + 4 + (sound.u8(pos + 1) shl 16) + sound.u16(pos + 2, true)
            if (end > sound.size) throw Ds2pException("FLAC file is damaged or incomplete")
            val id = names.firstOrNull { end - pos >= 8 && sound.hasAt(pos + 4, it) }
            if (kind and 0x7F == 2 && id != null) {
                name = id
                blocks += sound.copyOfRange(pos + 8, end)
            }
            pos = end
            if (kind >= 0x80) break
        }
        return if (blocks.isEmpty()) null else name to join(blocks)
    }

    fun hasPhoto(sound: ByteArray) = (Wav.isWav(sound) || isFlac(sound)) && find(sound) != null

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

/** Returns null if the data is damaged. */
internal fun inflate(data: ByteArray, start: Int = 0): ByteArray? {
    val inflater = Inflater()
    try {
        inflater.setInput(data, start, data.size - start)
        val out = ByteArrayOutputStream(data.size * 2)
        val buffer = ByteArray(1 shl 16)
        while (!inflater.finished()) {
            val count = inflater.inflate(buffer)
            if (count == 0 && (inflater.needsInput() || inflater.needsDictionary())) return null
            out.write(buffer, 0, count)
        }
        return out.toByteArray()
    } catch (e: DataFormatException) {
        return null
    } finally {
        inflater.end()
    }
}
