package ds2p.core

/** Decodes MP3 and M4A to a 16-bit WAV, see [Sounds.wav16]. Returns null if it cannot. */
fun interface SoundDecoder {
    fun decode(file: ByteArray): ByteArray?
}

/** Converts other sound formats to WAV, and restores the lossless ones. See sounds.py. */
object Sounds {
    internal const val SOURCE_CHUNK = "ds2o"
    // Pictures and raw photos that use the same container as M4A.
    private val NOT_SOUND = setOf("heic", "heix", "heim", "heis", "hevc", "mif1", "msf1", "avif", "avis", "crx ")

    /** A sound and its type, e.g. ".flac". */
    class Restored(val data: ByteArray, val suffix: String)

    internal fun isCompressed(buf: ByteArray) = isMp3(buf) || isM4a(buf)

    private fun isMp3(buf: ByteArray) = buf.hasAt(0, "ID3") || (
        buf.size > 4 && buf.u8(0) == 0xFF && buf.u8(1) and 0xE6 == 0xE2 && buf.u8(1) and 0x18 != 0x08 &&
            buf.u8(2) shr 4 != 15 && buf.u8(2) and 0x0C != 0x0C
        )

    private fun isM4a(buf: ByteArray) = buf.size >= 12 && buf.hasAt(4, "ftyp") && NOT_SOUND.none { buf.hasAt(8, it) }

    fun isSound(buf: ByteArray) = Wav.isWav(buf) || Flac.isFlac(buf) || Aiff.isAiff(buf) || isCompressed(buf)

    /** Builds a 16-bit WAV from little-endian samples. */
    fun wav16(samples: ByteArray, channels: Int, rate: Int): ByteArray = Wav.build16(samples, channels, rate, null)

    /** Returns any supported sound as WAV; a WAV is returned as it is. */
    fun toWav(buf: ByteArray, decoder: SoundDecoder?): ByteArray = when {
        Wav.isWav(buf) -> buf
        Flac.isFlac(buf) -> fromFlac(buf)
        Aiff.isAiff(buf) -> fromAiff(buf)
        isCompressed(buf) -> decoder?.decode(buf) ?: throw Ds2pException("this sound cannot be read on this device")
        else -> throw Ds2pException("not a supported sound (WAV, FLAC, AIFF, MP3 or M4A)")
    }

    /**
     * Returns the original format if [toWav] changed a lossless one. AIFF files are identical to the
     * original. FLAC files have the same sound and tags, but may be compressed differently.
     */
    fun restore(wav: ByteArray): Restored {
        val unchanged = Restored(wav, ".wav")
        val source = Wav.chunks(wav).firstOrNull { it.id == SOURCE_CHUNK } ?: return unchanged
        if (source.end - source.start < 8) return unchanged
        val from = source.start + 8
        val middle = minOf(from + wav.u32(source.start + 4), source.end.toLong()).toInt()
        val info = Wav.parse(wav)
        if (wav.hasAt(source.start, "aifb") || wav.hasAt(source.start, "aifl")) {
            val out = join(listOf(wav.copyOfRange(from, middle), wav.copyOfRange(info.start, info.end), wav.copyOfRange(middle, source.end)))
            val at = middle - from
            swap(out, at, at + info.end - info.start, info.sampleBytes, wav.hasAt(source.start, "aifl"))
            return Restored(out, ".aiff")
        }
        if (wav.hasAt(source.start, "flac") && info.kind != "float" && info.sampleBytes <= 3) {
            val tags = if (middle > from) Flac.blocks(wav.copyOfRange(from, middle)).first else emptyList()
            return Restored(Flac.encode(pcm(wav, info), tags), ".flac")
        }
        return unchanged
    }

    private fun pcm(wav: ByteArray, info: Wav): Pcm {
        val rate = info.rate.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        return Pcm(info.channels, rate, info.sampleBytes * 8, wav.copyOfRange(info.start, info.end))
    }

    private fun source(form: String, first: ByteArray, second: ByteArray = ByteArray(0)) =
        SOURCE_CHUNK to listOf(form.toByteArray() + ByteArray(4).also { it.put32(0, first.size.toLong()) }, first, second)

    private fun fromFlac(buf: ByteArray): ByteArray {
        val pcm = Flac.decode(buf)
        val tags = Flac.blocks(buf).first.filter { it.type != Flac.STREAMINFO && it.type != Flac.SEEKTABLE }
        val source = source("flac", if (tags.isEmpty()) ByteArray(0) else Flac.join(tags))
        return Wav.build(pcm.data, false, pcm.channels, pcm.rate.toLong(), pcm.width, source)
    }

    private fun fromAiff(buf: ByteArray): ByteArray {
        val info = Aiff.parse(buf)
        val data = buf.copyOfRange(info.start, info.end)
        swap(data, 0, data.size, info.sampleBytes, info.little)
        val source = source(if (info.little) "aifl" else "aifb", buf.copyOf(info.start), buf.copyOfRange(info.end, buf.size))
        return Wav.build(data, info.float, info.channels, info.rate, info.sampleBytes, source)
    }

    /** Converts samples from AIFF to WAV or back, in place. */
    private fun swap(data: ByteArray, from: Int, to: Int, width: Int, little: Boolean) {
        if (width == 1) { // signed in AIFF, unsigned in WAV
            for (i in from until to) data[i] = (data[i].toInt() xor 0x80).toByte()
        } else if (!little) {
            for (i in from until to step width) data.reverse(i, i + width)
        }
    }
}
