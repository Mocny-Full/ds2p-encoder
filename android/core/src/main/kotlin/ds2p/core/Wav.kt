package ds2p.core

/** Locates the sample data inside a RIFF/WAVE (or RF64) file. */
internal class Wav(
    val kind: String, // "uint" (8-bit PCM), "int" or "float"
    val channels: Int,
    val rate: Long,
    val sampleBytes: Int,
    val start: Int, // range of whole sample frames in the file
    val end: Int,
) {
    class Chunk(val id: String, val start: Int, val end: Int)

    companion object {
        fun isWav(buf: ByteArray) =
            buf.size >= 12 && (buf.hasAt(0, "RIFF") || buf.hasAt(0, "RF64")) && buf.hasAt(8, "WAVE")

        /** Every chunk, cut off at the end of the file. */
        fun chunks(buf: ByteArray): Sequence<Chunk> = sequence {
            if (!isWav(buf)) throw Ds2pException("not a WAV file")
            var data64: Long? = null
            var pos = 12L
            while (pos + 8 <= buf.size) {
                val at = pos.toInt()
                val id = String(buf, at, 4, Charsets.ISO_8859_1)
                var size = buf.u32(at + 4)
                pos += 8
                if (id == "ds64" && pos + 16 <= buf.size) {
                    val low = buf.u32(at + 16)
                    val high = buf.u32(at + 20)
                    data64 = if (high == 0L) low else buf.size.toLong()
                } else if (id == "data" && size == 0xFFFFFFFFL && data64 != null) {
                    size = data64
                }
                // Streamed or truncated files may claim more data than they have.
                yield(Chunk(id, pos.toInt(), minOf(pos + size, buf.size.toLong()).toInt()))
                pos += size + (size and 1)
            }
        }

        fun parse(buf: ByteArray): Wav {
            var fmt: Chunk? = null
            for (chunk in chunks(buf)) {
                if (chunk.id == "fmt ") fmt = chunk
                if (chunk.id == "data") {
                    fmt ?: throw Ds2pException("WAV has no format chunk before its data")
                    return describe(buf, fmt, chunk)
                }
            }
            throw Ds2pException("WAV has no data chunk")
        }

        private fun describe(buf: ByteArray, fmt: Chunk, data: Chunk): Wav {
            val at = fmt.start
            if (fmt.end - at < 16) throw Ds2pException("WAV format chunk is too short")
            var tag = buf.u16(at)
            val channels = buf.u16(at + 2)
            val align = buf.u16(at + 12)
            if (tag == 0xFFFE && fmt.end - at >= 26) tag = buf.u16(at + 24)
            if (channels == 0 || align == 0 || align % channels != 0) {
                throw Ds2pException("WAV format chunk is invalid")
            }
            val width = align / channels
            val kind = when {
                tag == 1 && width == 1 -> "uint"
                tag == 1 && width in 2..4 -> "int"
                tag == 3 && (width == 4 || width == 8) -> "float"
                else -> throw Ds2pException(
                    "unsupported WAV encoding (format $tag, ${width * 8}-bit); " +
                        "only uncompressed PCM and float are supported"
                )
            }
            val size = data.end - data.start
            return Wav(kind, channels, buf.u32(at + 4), width, data.start, data.start + size - size % align)
        }

        /** Builds a 16-bit WAV, optionally followed by another chunk. */
        fun build16(samples: ByteArray, channels: Int, rate: Int, extra: Pair<String, List<ByteArray>>?) =
            build(samples, false, channels, rate.toLong(), 2, extra)

        fun build(
            samples: ByteArray, float: Boolean, channels: Int, rate: Long, width: Int, extra: Pair<String, List<ByteArray>>?,
        ): ByteArray {
            val head = ByteArray(44)
            "RIFF".toByteArray().copyInto(head, 0)
            "WAVEfmt ".toByteArray().copyInto(head, 8)
            head.put32(16, 16)
            head.put16(20, if (float) 3 else 1)
            head.put16(22, channels)
            head.put32(24, rate)
            head.put32(28, rate * channels * width)
            head.put16(32, channels * width)
            head.put16(34, width * 8)
            "data".toByteArray().copyInto(head, 36)
            head.put32(40, samples.size.toLong())
            val parts = mutableListOf(head, samples, ByteArray(samples.size and 1))
            if (extra != null) {
                val size = extra.second.sumOf { it.size }
                parts += extra.first.toByteArray() + ByteArray(4).also { it.put32(0, size.toLong()) }
                parts += extra.second
                parts += ByteArray(size and 1)
            }
            head.put32(4, parts.sumOf { it.size.toLong() } - 8)
            return join(parts)
        }
    }
}
