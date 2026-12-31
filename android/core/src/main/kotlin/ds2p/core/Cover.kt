package ds2p.core

/** Decodes pictures other than PNG, upright and in sRGB. Returns null if it cannot. */
fun interface PictureDecoder {
    fun decode(file: ByteArray): Picture?
}

/**
 * A sound or picture reduced to the lowest byte of each of its samples, and a way to rebuild the file
 * around a changed version of those bytes. See covers.py.
 */
internal class Cover(val low: ByteArray, val suffix: String, val build: (ByteArray) -> ByteArray) {
    companion object {
        fun open(buf: ByteArray, decoder: PictureDecoder?, sounds: SoundDecoder?): Cover {
            if (Wav.isWav(buf)) return wav(buf)
            if (Flac.isFlac(buf)) return flac(buf)
            if (Aiff.isAiff(buf)) return aiff(buf)
            // Compressed sounds: hiding only works after decoding.
            if (Sounds.isCompressed(buf)) return wav(Sounds.toWav(buf, sounds))
            if (Tiff.isTiff(buf)) {
                val tiff = Tiff(buf)
                if (Tiff.DNG_VERSION in tiff.directories[0]) {
                    return if (SoundPicture.privateData(tiff) != null) soundPicture(buf, RawImage(tiff).width) else photo(tiff)
                }
            }
            val picture = (if (Png.isPng(buf)) Png.read(buf) else null) ?: decoder?.decode(buf)
                ?: throw Ds2pException("this is not a supported sound or picture")
            return picture(picture)
        }

        private fun wav(buf: ByteArray): Cover {
            val info = Wav.parse(buf)
            val step = info.sampleBytes
            // Samples are little-endian, so the lowest byte comes first.
            val low = ByteArray((info.end - info.start) / step) { buf[info.start + it * step] }
            return Cover(low, ".wav") { new ->
                buf.copyOf().also { for (i in new.indices) it[info.start + i * step] = new[i] }
            }
        }

        private fun aiff(buf: ByteArray): Cover {
            val info = Aiff.parse(buf)
            val step = info.sampleBytes
            val first = info.start + if (info.little) 0 else step - 1
            val low = ByteArray((info.end - info.start) / step) { buf[first + it * step] }
            return Cover(low, ".aiff") { new ->
                buf.copyOf().also { for (i in new.indices) it[first + i * step] = new[i] }
            }
        }

        private fun flac(buf: ByteArray): Cover {
            val pcm = Flac.decode(buf)
            val tags = Flac.blocks(buf).first.filter { it.type != Flac.STREAMINFO && it.type != Flac.SEEKTABLE }
            val low = ByteArray(pcm.data.size / pcm.width) { pcm.data[it * pcm.width] }
            return Cover(low, ".flac") { new ->
                for (i in new.indices) pcm.data[i * pcm.width] = new[i]
                Flac.encode(pcm, tags)
            }
        }

        /** Hides in the sound of the picture, so that it still decodes. */
        private fun soundPicture(buf: ByteArray, width: Int): Cover {
            val sound = wav(SoundPicture.decode(buf))
            return Cover(sound.low, ".dng") { SoundPicture.encode(sound.build(it), width) }
        }

        private fun picture(picture: Picture): Cover {
            val step = picture.channels
            val used = if (picture.hasAlpha) step - 1 else step // keep transparency
            val low = ByteArray(picture.width * picture.height * used) { picture.data[it / used * step + it % used] }
            return Cover(low, ".png") { new ->
                val data = picture.data.copyOf()
                for (i in new.indices) data[i / used * step + i % used] = new[i]
                Png.write(Picture(picture.width, picture.height, step, data).also { it.extras = picture.extras })
            }
        }

        /** The raw image of a camera DNG, keeping its layout and compression. */
        private fun photo(tiff: Tiff): Cover {
            val raw = RawImage(tiff)
            val plain = raw.compression == 1 && raw.bits == 16
            if (!plain && raw.compression != 7) {
                throw Ds2pException(
                    "DNGs of this type cannot be used as cover (compression ${raw.compression}, ${raw.bits}-bit); " +
                        "only 16-bit uncompressed or lossless JPEG"
                )
            }
            val buf = tiff.buf
            val lowest = if (tiff.big) 1 else 0
            // Blocks are decoded again when building, to keep memory use low.
            val parts = parallel(raw.places.size) { number ->
                if (plain) {
                    val (at, size) = raw.places[number]
                    ByteArray(size / 2) { buf[at + 2 * it + lowest] }
                } else {
                    val data = raw.jpeg(number).data
                    ByteArray(data.size) { data[it].toByte() }
                }
            }
            val starts = parts.runningFold(0) { sum, part -> sum + part.size }
            return Cover(join(parts), ".dng") { low ->
                val blocks = parallel(raw.places.size) { number ->
                    val from = starts[number]
                    if (plain) {
                        val (at, size) = raw.places[number]
                        buf.copyOfRange(at, at + size).also {
                            for (i in 0 until size / 2) it[2 * i + lowest] = low[from + i]
                        }
                    } else {
                        val jpeg = raw.jpeg(number)
                        val data = jpeg.data
                        for (i in data.indices) data[i] = (data[i].toInt() and 0xFF.inv() or low.u8(from + i)).toShort()
                        LosslessJpeg.encode(data, 0, jpeg.width, jpeg.height, jpeg.components, jpeg.bits)
                    }
                }
                rebuild(raw, blocks)
            }
        }

        /** Puts new blocks where the old ones were, and the rest at the end. */
        private fun rebuild(raw: RawImage, blocks: List<ByteArray>): ByteArray {
            val buf = raw.tiff.buf
            val big = raw.tiff.big
            val room = mutableListOf<IntArray>() // start and end of merged old blocks
            for ((at, size) in raw.places.sortedBy { it.first }) {
                val last = room.lastOrNull()
                if (last != null && at <= last[1] + 16) last[1] = maxOf(last[1], at + size) // gaps are only alignment
                else room += intArrayOf(at, at + size)
            }
            // The last blocks may grow freely if nothing follows them.
            val keep = if (buf.size - room.last()[1] < 16) room.removeAt(room.size - 1)[0] else buf.size
            var end = keep.toLong()
            val offsets = blocks.map { block ->
                val spot = room.firstOrNull { it[1] - it[0] >= block.size }
                if (spot != null) {
                    spot[0].also { spot[0] = minOf(spot[1], it + block.size + 1 and 1.inv()) }
                } else {
                    val at = end + (end and 1)
                    end = at + block.size
                    if (end > Int.MAX_VALUE - 16) throw Ds2pException("the file would be too large")
                    at.toInt()
                }
            }
            val out = buf.copyOf(end.toInt())
            if (keep < out.size) out.fill(0, keep, out.size)
            for ((at, size) in raw.places) if (at + size <= keep) out.fill(0, at, at + size)
            blocks.forEachIndexed { i, block -> block.copyInto(out, offsets[i]) }
            patch(out, big, raw.offsetEntry!!, offsets)
            patch(out, big, raw.countEntry!!, blocks.map { it.size })
            removeDigests(out, big)
            return out
        }

        private fun patch(out: ByteArray, big: Boolean, entry: Tiff.Entry, values: List<Int>) {
            for ((i, value) in values.withIndex()) {
                if (entry.type != 3) {
                    out.put32(entry.at + 4 * i, value.toLong(), big)
                } else {
                    if (value > 0xFFFF) throw Ds2pException("this DNG has no room for larger image blocks")
                    out.put16(entry.at + 2 * i, value, big)
                }
            }
        }

        /** Checksums of the raw image would make raw converters report damage. */
        private fun removeDigests(out: ByteArray, big: Boolean) {
            val at = out.u32(4, big).toInt()
            val count = out.u16(at, big)
            val end = at + 2 + 12 * count
            val kept = (0 until count).map { at + 2 + 12 * it }
                .filter { out.u16(it, big) !in setOf(Tiff.RAW_DIGEST, Tiff.NEW_RAW_DIGEST) }
            val entries = kept.map { out.copyOfRange(it, it + 12) } + out.copyOfRange(end, end + 4)
            out.fill(0, at, end + 4)
            out.put16(at, kept.size, big)
            join(entries).copyInto(out, at + 2)
        }
    }
}
