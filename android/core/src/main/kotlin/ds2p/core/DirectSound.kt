package ds2p.core

import kotlin.math.floor

/**
 * Turns a picture into sound that is the picture, and rebuilds the picture from the sound, with all changes.
 * See direct.py for the format.
 */
object DirectSound {
    private const val SILENCE = 128
    private const val VORBIS_COMMENT = 4
    private val COMMENTS = setOf("LIST", "id3 ", "ID3 ", Sounds.SOURCE_CHUNK)
    private val SIZE = Regex("ds2p-picture 1 (\\d{1,6})x(\\d{1,6})x([1-4]) (mono|stereo)")

    private class Size(val width: Int, val height: Int, val colours: Int, val mono: Boolean) {
        val count get() = width.toLong() * height * colours
    }

    /** Whether [fromPicture] can read this file. */
    fun isPicture(file: ByteArray) = PhotoSound.isPicture(file)

    /** Converts a JPEG or PNG to a WAV or [flac]. JPEG and rare kinds of PNG need the [decoder] of the platform. */
    fun fromPicture(
        file: ByteArray, rate: Int = PhotoSound.DEFAULT_RATE, flac: Boolean = false, mono: Boolean = false, decoder: PictureDecoder? = null,
    ): ByteArray {
        if (rate !in 1..PhotoSound.MAX_RATE) throw Ds2pException("sample rate must be between 1 and ${PhotoSound.MAX_RATE}")
        if (!isPicture(file)) throw Ds2pException("only JPEG and PNG pictures can be turned into sound directly")
        val picture = PhotoSound.readPicture(file, decoder)
        val size = Size(picture.width, picture.height, picture.channels, mono)
        val channels = if (mono) 1 else 2
        val samples = samples(picture, size)
        val comment = "ds2p-picture 1 ${size.width}x${size.height}x${size.colours} ${if (mono) "mono" else "stereo"}"

        if (flac) {
            val text = "COMMENT=$comment".toByteArray()
            val vendor = "ds2p".toByteArray()
            val content = ByteArray(16 + text.size)
            content.put32(0, vendor.size.toLong())
            vendor.copyInto(content, 4)
            content.put32(8, 1)
            content.put32(12, text.size.toLong())
            text.copyInto(content, 16)
            return Flac.encode(Pcm(channels, rate, 8, samples), listOf(Flac.Block(VORBIS_COMMENT, content)))
        }
        val text = comment.toByteArray().let { it.copyOf(it.size + 2 - it.size % 2) }
        val info = "INFOICMT".toByteArray() + ByteArray(4).also { it.put32(0, text.size.toLong()) } + text
        return Wav.build(samples, false, channels, rate.toLong(), 1, "LIST" to listOf(info))
    }

    /** Whether [toPicture] can turn this sound back into a picture. */
    fun isDirect(sound: ByteArray) = size(sound) != null

    /** Rebuilds the picture from a sound made by [fromPicture], edited or not, as PNG. */
    fun toPicture(sound: ByteArray): ByteArray = Png.write(rebuild(sound))

    /** The lowest bytes of a picture as in its sound, or of such a sound as in its picture. */
    internal fun otherOrders(file: ByteArray, decoder: PictureDecoder?): Sequence<ByteArray> = sequence {
        if (isDirect(file)) {
            val picture = rebuild(file)
            val step = picture.channels
            val used = if (picture.hasAlpha) step - 1 else step
            yield(if (used == step) picture.data else ByteArray(picture.data.size / step * used) { picture.data[it / used * step + it % used] })
        } else if (Png.isPng(file)) {
            val picture = PhotoSound.readPicture(file, decoder)
            for (mono in listOf(false, true)) yield(samples(picture, Size(picture.width, picture.height, picture.channels, mono)))
        }
    }

    private fun samples(picture: Picture, size: Size): ByteArray {
        val channels = if (size.mono) 1 else 2
        if (size.count > Int.MAX_VALUE - 1024) throw Ds2pException("the picture is too large")
        val samples = ByteArray(ceilDiv(size.count.toInt(), channels) * channels) { SILENCE.toByte() }
        order(size) { sample, value -> samples[sample] = picture.data[value] }
        return samples
    }

    private fun rebuild(sound: ByteArray): Picture {
        val size = size(sound) ?: throw Ds2pException("this sound was not made directly from a picture")
        val wav = Sounds.toWav(sound, null)
        val info = Wav.parse(wav)
        if (info.channels != if (size.mono) 1 else 2) {
            throw Ds2pException("to become a picture again, this sound must be ${if (size.mono) "mono" else "stereo"}")
        }
        val available = (info.end - info.start) / info.sampleBytes
        // Also keeps a forged size from filling the memory.
        if (size.count == 0L || available < size.count / 2.0) throw Ds2pException("more than half of the picture is missing in this sound")
        if (size.count > Int.MAX_VALUE - 1024) throw Ds2pException("the picture is too large")
        val data = ByteArray(size.count.toInt()) { SILENCE.toByte() }
        val read = reader(wav, info)
        order(size) { sample, value -> if (sample < available) data[value] = read(sample).toByte() }
        return Picture(size.width, size.height, size.colours, data)
    }

    private fun size(sound: ByteArray): Size? {
        val texts = when {
            Flac.isFlac(sound) -> Flac.blocks(sound).first.asSequence().filter { it.type == VORBIS_COMMENT }.map { it.data }
            Wav.isWav(sound) -> Wav.chunks(sound).filter { it.id in COMMENTS }.map { sound.copyOfRange(it.start, it.end) }
            else -> return null
        }
        val found = texts.firstNotNullOfOrNull { SIZE.find(String(it, Charsets.ISO_8859_1)) } ?: return null
        val (width, height, colours, layout) = found.destructured
        return Size(width.toInt(), height.toInt(), colours.toInt(), layout == "mono")
    }

    /** Calls [action] for every sample with the value of the picture (row by row) that it holds. */
    private inline fun order(size: Size, action: (sample: Int, value: Int) -> Unit) {
        val width = size.width
        val height = size.height
        val colours = size.colours
        var sample = 0
        if (size.mono) {
            for (c in 0 until colours) for (i in 0 until width * height) action(sample++, i * colours + c)
            return
        }
        val half = width / 2
        for (c in 0 until colours) for (y in 0 until height) for (x in 0 until half) {
            action(sample++, (y * width + x) * colours + c)
            action(sample++, (y * width + width - half + x) * colours + c)
        }
        if (width % 2 == 1) for (c in 0 until colours) for (y in 0 until height) action(sample++, (y * width + half) * colours + c)
    }

    /** Reads samples as values of a picture. Sound editors may have changed their type. */
    private fun reader(wav: ByteArray, info: Wav): (Int) -> Int {
        val width = info.sampleBytes
        val start = info.start
        fun float(value: Double) = if (value.isNaN()) SILENCE else (floor(value.coerceIn(-1.0, 1.0) * 128 + 0.5).toInt() + SILENCE).coerceIn(0, 255)
        return when {
            info.kind == "float" && width == 4 -> { i -> float(Float.fromBits(wav.u32(start + 4 * i).toInt()).toDouble()) }
            info.kind == "float" -> { i -> float(Double.fromBits(wav.u32(start + 8 * i) or (wav.u32(start + 8 * i + 4) shl 32))) }
            width == 1 -> { i -> wav.u8(start + i) }
            else -> { i -> // only the highest byte and the first bit below it matter
                val high = start + (i + 1) * width - 1
                (wav[high] + (wav.u8(high - 1) shr 7) + SILENCE).coerceIn(0, 255)
            }
        }
    }
}
