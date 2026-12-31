package ds2p.core

/** Hides any file or text in the lowest bits of a sound or picture. See steg.py for the format. */
class Steganography(private val pictures: PictureDecoder? = null, private val sounds: SoundDecoder? = null) {
    /** [suffix] is the type of the new file [data]; [used] and [space] are in bytes. */
    class Hidden(val data: ByteArray, val suffix: String, val bits: Int, val used: Int, val space: Int)

    /** [name] is empty for text. */
    class Secret(val data: ByteArray, val name: String) {
        /**
         * The name without folders and control characters, or null if nothing usable is left. Hidden files
         * may come from anyone.
         */
        val safeName: String?
            get() = name.replace('\\', '/').substringAfterLast('/').filterNot { it.isISOControl() || it == ':' }
                .takeIf { it.isNotBlank() && it != "." && it != ".." }
    }

    /** Returns how many bytes can be hidden in a cover, for each number of bits. */
    fun space(cover: ByteArray): Map<Int, Int> {
        val samples = Cover.open(cover, pictures, sounds).low.size
        return MODES.associateWith { capacity(samples, it) }
    }

    /** Returns how many bytes a secret takes up. */
    fun neededSpace(secret: ByteArray, name: String, encrypted: Boolean): Int =
        pack(secret, name).second.size + if (encrypted) 1 + Crypt.OVERHEAD else 0

    /** Hides a file, or UTF-8 text if [name] is empty. By default as few [bits] as possible are used. */
    fun hide(cover: ByteArray, secret: ByteArray, name: String = "", bits: Int? = null, password: String? = null): Hidden {
        if (bits != null && bits !in MODES) throw Ds2pException("bits must be 1, 2 or 3")
        val packed = pack(secret, name)
        var (packing, content) = packed
        if (password != null) {
            // Encrypting needs much memory, so do it before opening the cover.
            content = Crypt.encrypt(join(listOf(byteArrayOf(packing.toByte()), content)), password)
            packing = ENCRYPTED
        }
        val opened = Cover.open(cover, pictures, sounds)
        val low = opened.low
        val fitting = MODES.firstOrNull { low.size >= HEADER_SAMPLES && content.size <= capacity(low.size, it) }
        if (fitting == null || (bits != null && bits < fitting)) {
            val mode = bits ?: MODES.last()
            throw Ds2pException(
                "not enough space: the secret needs ${"%,d".format(content.size)} bytes, but " +
                    "$mode-bit mode offers ${"%,d".format(capacity(low.size, mode))}" +
                    if (fitting != null) " (it would fit with $fitting bits)" else ""
            )
        }
        val used = bits ?: fitting
        val header = ByteArray(HEADER)
        MAGIC.toByteArray().copyInto(header)
        header[4] = used.toByte()
        header[5] = packing.toByte()
        header.put32(6, content.size.toLong())
        sha256(content).copyInto(header, 14)
        put(low, 0, header, 1)
        put(low, HEADER_SAMPLES, content, used)
        return Hidden(opened.build(low), opened.suffix, used, content.size, capacity(low.size, used))
    }

    /** Returns what [hide] has hidden. Throws [PasswordException] if the password is missing or wrong. */
    fun reveal(carrier: ByteArray, password: String? = null): Secret {
        val low = views(carrier).firstOrNull(::holdsSecret)
            ?: throw Ds2pException("nothing is hidden in this file, or it was changed afterwards")
        val header = get(low, 0, HEADER, 1)
        val bits = header.u8(4)
        var packing = header.u8(5)
        val size = header.u32(6)
        var content = get(low, HEADER_SAMPLES, size.toInt(), bits)
        if (!sha256(content).contentEquals(header.copyOfRange(14, HEADER))) {
            throw ChecksumException("the hidden data is damaged: the file was changed after hiding it")
        }
        if (packing == ENCRYPTED) {
            password ?: throw PasswordException("the hidden data is protected with a password")
            content = Crypt.decrypt(content, password)
            if (content.isEmpty()) damaged()
            packing = content.u8(0)
            content = content.copyOfRange(1, content.size)
        }
        if (packing == ZLIB) content = inflate(content) ?: damaged()
        if (content.size < 2) damaged()
        val start = minOf(2 + content.u16(0), content.size)
        val name = String(content, 2, start - 2)
        val data = content.copyOfRange(start, content.size)
        return Secret(if (packing == PICTURE) SoundPicture.decode(data) else data, name)
    }

    /**
     * The lowest bytes in every order in which data can be hidden in them. Pictures can become sounds directly
     * and the other way round, with the same bytes in a different order.
     */
    private fun views(carrier: ByteArray): Sequence<ByteArray> = sequence {
        yield(Cover.open(carrier, pictures, sounds).low)
        try {
            if (DirectSound.isDirect(carrier)) {
                yield(Cover.open(DirectSound.toPicture(carrier), pictures, sounds).low)
            } else if (Png.isPng(carrier)) {
                for (mono in listOf(false, true)) {
                    yield(Cover.open(DirectSound.fromPicture(carrier, mono = mono, decoder = pictures), pictures, sounds).low)
                }
            }
        } catch (_: Ds2pException) {
            // not convertible, so nothing can be hidden this way
        }
    }

    private fun holdsSecret(low: ByteArray): Boolean {
        if (low.size < HEADER_SAMPLES) return false
        val header = get(low, 0, HEADER, 1)
        val bits = header.u8(4)
        return header.hasAt(0, MAGIC) && bits in MODES && header.u32(10) == 0L && header.u32(6) <= capacity(low.size, bits)
    }

    companion object {
        val MODES = listOf(1, 2, 3)
        private const val MAGIC = "ds2s"
        private const val HEADER = 46 // magic, bits, packing, size (8 bytes), SHA-256
        private const val HEADER_SAMPLES = HEADER * 8
        private const val PLAIN = 0
        private const val ZLIB = 1
        private const val PICTURE = 2
        private const val ENCRYPTED = 3

        private fun damaged(): Nothing = throw Ds2pException("the hidden data is damaged")

        private fun capacity(samples: Int, bits: Int) =
            (maxOf(0, samples - HEADER_SAMPLES).toLong() * bits / 8).toInt()

        /** Returns the packing and content in the smallest form. */
        private fun pack(secret: ByteArray, name: String): Pair<Int, ByteArray> {
            val title = name.toByteArray().let { it.copyOf(minOf(it.size, 1000)) }
            val start = ByteArray(2).also { it.put16(0, title.size) } + title
            val content = join(listOf(start, secret))
            var best = PLAIN to content
            deflate(content, 9).let { if (it.size < best.second.size) best = ZLIB to it }
            if (Wav.isWav(secret)) {
                try {
                    // Pictures compress sound far better than zlib.
                    val picture = join(listOf(start, SoundPicture.encode(secret, preview = false)))
                    if (picture.size < best.second.size) best = PICTURE to picture
                } catch (_: Ds2pException) {
                    // e.g. compressed WAV: hide it like any other file
                }
            }
            return best
        }

        private fun put(low: ByteArray, start: Int, data: ByteArray, bits: Int) {
            val total = data.size * 8L
            var at = start
            var done = 0L
            while (done < total) {
                var value = 0
                repeat(bits) {
                    val bit = if (done < total) data[(done shr 3).toInt()].toInt() shr (7 - (done and 7).toInt()) and 1 else 0
                    value = value shl 1 or bit
                    done++
                }
                low[at] = (low[at].toInt() shr bits shl bits or value).toByte()
                at++
            }
        }

        private fun get(low: ByteArray, start: Int, size: Int, bits: Int): ByteArray {
            val out = ByteArray(size)
            val total = size * 8L
            var done = 0L
            var at = start
            while (done < total) {
                val value = low[at++].toInt()
                for (shift in bits - 1 downTo 0) {
                    if (done == total) break
                    val i = (done shr 3).toInt()
                    out[i] = (out[i].toInt() shl 1 or (value shr shift and 1)).toByte()
                    done++
                }
            }
            return out
        }
    }
}
