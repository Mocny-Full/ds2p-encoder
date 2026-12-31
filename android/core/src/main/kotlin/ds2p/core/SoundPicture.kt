package ds2p.core

import kotlin.math.ceil
import kotlin.math.sqrt

/**
 * Maps audio samples to pixels and back. See codec.py for the description of the format; files are
 * interchangeable with the Python version.
 */
object SoundPicture {
    private val MAGIC = "ds2p\u0000".toByteArray()
    private const val MIN_SIDE = 64

    /** Converts a WAV file to a DNG file. */
    fun encode(wav: ByteArray, preferredWidth: Int? = null, preview: Boolean = true): ByteArray {
        val info = Wav.parse(wav)
        val size = info.sampleBytes
        val channels = info.channels
        val depth = (size + 1) / 2
        val planes = channels * depth
        val frames = (info.end - info.start) / (size * channels)

        var width = preferredWidth ?: maxOf(MIN_SIDE, ceil(sqrt(1.5 * frames * planes)).toInt())
        if (width !in MIN_SIDE..DngWriter.MAX_SIDE) {
            throw Ds2pException("width must be between $MIN_SIDE and ${DngWriter.MAX_SIDE}")
        }
        width = ceilDiv(width, 16) * 16
        var rows = maxOf(ceilDiv(frames, width), ceilDiv(MIN_SIDE, planes))
        val tile = minOf(DngWriter.tileRows(width), ceilDiv(rows, 16) * 16)
        rows = ceilDiv(rows, tile) * tile
        if (rows * planes > DngWriter.MAX_SIDE) throw Ds2pException("picture would be too tall; use a larger width")

        val white = if (size == 1) 0xFF else 0xFFFF
        val plane = rows * width
        if (plane.toLong() * planes > Int.MAX_VALUE - 16) throw Ds2pException("this sound is too long")
        val pixels = ShortArray(plane * planes)
        pixels.fill(((white + 1) / 2).toShort(), 0, plane * channels)
        for (c in 0 until channels) {
            for (f in 0 until frames) {
                val at = info.start + (f * channels + c) * size
                // Read words from the lowest up; an odd size leaves the lowest word half empty.
                val high = if (size == 1) wav.u8(at) else {
                    val word = wav.u16(at + size - 2)
                    if (info.kind == "uint") word else word xor 0x8000
                }
                val negative = info.kind == "float" && high < 0x8000
                pixels[c * plane + f] = (if (negative) high.inv() and 0x7FFF else high).toShort()
                for (k in 1 until depth) {
                    val word = if (size == 3) wav.u8(at) else wav.u16(at + size - 2 - 2 * k)
                    pixels[(k * channels + c) * plane + f] = (if (negative) word.inv() else word).toShort()
                }
            }
        }

        val prefix = wav.copyOf(info.start)
        val suffix = wav.copyOfRange(info.end, wav.size)
        val hash = sha256(wav).joinToString("") { "%02x".format(it) }
        val meta = ("{\"version\": 2, \"kind\": \"${info.kind}\", \"sample_bytes\": $size, " +
            "\"channels\": $channels, \"rate\": ${info.rate}, \"frames\": $frames, " +
            "\"prefix\": ${prefix.size}, \"suffix\": ${suffix.size}, \"sha256\": \"$hash\"}").toByteArray()
        val length = ByteArray(4).also { it.put32(0, meta.size.toLong()) }
        val private = join(listOf(MAGIC, length, meta, prefix, suffix))
        return DngWriter.write(pixels, width, private, tile, white, if (preview) 256 else 1)
    }

    internal fun privateData(tiff: Tiff): ByteArray? =
        tiff.bytes(tiff.directories[0], Tiff.PRIVATE_DATA)?.takeIf { data ->
            data.size >= MAGIC.size + 4 && MAGIC.indices.all { data[it] == MAGIC[it] }
        }

    /** Restores the WAV file from a DNG made by [encode]. */
    fun decode(dng: ByteArray, verify: Boolean = true): ByteArray {
        val tiff = Tiff(dng)
        val private = privateData(tiff) ?: throw NoSoundException()
        val raw = RawImage(tiff)
        if (raw.samples != 1) throw Ds2pException("raw image was converted by other software and cannot be decoded")

        val metaAt = MAGIC.size + 4
        val metaSize = private.u32(MAGIC.size)
        if (metaAt + metaSize > private.size) damaged()
        val meta = String(private, metaAt, metaSize.toInt())
        fun number(key: String) =
            Regex("\"$key\"\\s*:\\s*(\\d{1,9})\\b").find(meta)?.groupValues?.get(1)?.toInt() ?: damaged()
        fun text(key: String) =
            Regex("\"$key\"\\s*:\\s*\"(\\w*)\"").find(meta)?.groupValues?.get(1) ?: damaged()

        val version = number("version")
        if (version !in 1..2) throw Ds2pException("unsupported ds2p format version $version")
        val kind = text("kind")
        val size = number("sample_bytes")
        val channels = number("channels")
        val frames = number("frames")
        val prefix = number("prefix")
        val suffix = number("suffix")
        val rest = metaAt + metaSize.toInt()
        val depth = (size + 1) / 2
        val planes = channels.toLong() * depth
        val count = raw.width.toLong() * raw.height
        if (size !in 1..8 || channels == 0 || count % planes != 0L || count / planes < frames ||
            rest.toLong() + prefix + suffix > private.size
        ) damaged()
        val total = prefix + frames.toLong() * channels * size + suffix
        if (total > Int.MAX_VALUE - 16) throw Ds2pException("this sound is too long")

        val plane = (count / planes).toInt()
        val pixels = raw.pixels()
        val out = ByteArray(total.toInt())
        private.copyInto(out, 0, rest, rest + prefix)
        private.copyInto(out, out.size - suffix, rest + prefix, rest + prefix + suffix)
        val oldLayout = if (version == 1) 8 else 0 // half words were in the upper byte
        for (c in 0 until channels) {
            for (f in 0 until frames) {
                val at = prefix + (f * channels + c) * size
                val pixel = pixels[c * plane + f].toInt() and 0xFFFF
                if (size == 1) {
                    out[at] = (pixel shr oldLayout).toByte()
                    continue
                }
                val negative = kind == "float" && pixel < 0x8000
                out.put16(at + size - 2, if (negative) pixel.inv() else pixel xor 0x8000)
                for (k in 1 until depth) {
                    val word = pixels[(k * channels + c) * plane + f].toInt() and 0xFFFF
                    if (size == 3) out[at] = (word shr oldLayout).toByte()
                    else out.put16(at + size - 2 - 2 * k, if (negative) word.inv() else word)
                }
            }
        }
        if (verify && sha256(out).joinToString("") { "%02x".format(it) } != text("sha256")) {
            throw ChecksumException("the picture was modified: sound differs from the original")
        }
        return out
    }

    private fun damaged(): Nothing = throw Ds2pException("ds2p metadata is damaged or does not match the picture")
}
