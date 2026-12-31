package ds2p.core

/** Hides any file or text in the lowest bits of a sound or picture. See steg.py for the format. */
class Steganography(private val pictures: PictureDecoder? = null, private val sounds: SoundDecoder? = null) {
    /** [suffix] is the type of the new file [data]; [used] and [space] are in bytes. */
    class Hidden(val data: ByteArray, val suffix: String, val bits: Set<Int>, val used: Int, val space: Int)

    /**
     * Something to hide: a file, or UTF-8 text if [name] is empty. [bits] are the single bits to use: 1 is the
     * lowest. By default as few as possible of those that hold nothing yet are used.
     */
    class Item(val secret: ByteArray, val name: String = "", val bits: Set<Int>? = null, val password: String? = null)

    /** Something that is hidden in a file; [size] is in bytes. */
    data class Layer(val bits: Set<Int>, val size: Int, val encrypted: Boolean)

    /** The space in a file for each number of bits, and what it holds already. */
    class Contents(val space: Map<Int, Int>, val layers: List<Layer>)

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
    fun space(cover: ByteArray): Map<Int, Int> = space(Cover.open(cover, pictures, sounds).low.size)

    private fun space(samples: Int) = MODES.associateWith { capacity(samples, it) }

    fun inspect(cover: ByteArray): Contents {
        val low = Cover.open(cover, pictures, sounds).low
        return Contents(space(low.size), layers(cover, low).map { it.info })
    }

    /** Lists everything that is hidden in a file, without opening it. */
    fun find(carrier: ByteArray): List<Layer> = inspect(carrier).layers

    /** Returns how many bytes a secret takes up. */
    fun neededSpace(secret: ByteArray, name: String, encrypted: Boolean): Int =
        pack(secret, name).second.size + if (encrypted) 1 + Crypt.OVERHEAD else 0

    /** Hides a single secret in the [bits] lowest bits, see [Item]. */
    fun hide(cover: ByteArray, secret: ByteArray, name: String = "", bits: Int? = null, password: String? = null): Hidden {
        if (bits != null && bits !in MODES) throw Ds2pException("bits must be 1, 2 or 3")
        return hide(cover, listOf(Item(secret, name, bits?.let { (1..it).toSet() }, password))).single()
    }

    /** Hides several secrets at once, each on bits of its own. Every result holds the same file. */
    fun hide(cover: ByteArray, items: List<Item>): List<Hidden> {
        if (items.isEmpty()) throw Ds2pException("there is nothing to hide")
        val contents = items.map { item ->
            val packed = pack(item.secret, item.name)
            // Encrypting needs much memory, so do it before opening the cover.
            if (item.password == null) packed
            else ENCRYPTED to Crypt.encrypt(join(listOf(byteArrayOf(packed.first.toByte()), packed.second)), item.password)
        }
        val opened = Cover.open(cover, pictures, sounds)
        val low = opened.low
        val taken = layers(cover, low).flatMap { it.info.bits }.toMutableSet()
        for (item in items) {
            val bits = item.bits ?: continue
            if (bits.isEmpty() || !MODES.containsAll(bits)) throw Ds2pException("bits must be 1, 2 or 3")
            if (bits.any { it in taken }) throw Ds2pException("some of these bits already hold hidden data; use other bits or the original file")
            taken += bits
        }

        val chosen = items.indices.map { number ->
            val free = MODES.filter { it !in taken }
            val options = items[number].bits?.let { listOf(it) } ?: free.indices.map { free.take(it + 1).toSet() }
            val size = contents[number].second.size
            if (options.isEmpty()) throw Ds2pException("all three bits of this file already hold something")
            val bits = options.firstOrNull { low.size >= HEADER_SAMPLES && size <= capacity(low.size, it.size) } ?: throw Ds2pException(
                "not enough space: the secret needs ${"%,d".format(size)} bytes, but these bits offer " +
                    "%,d".format(capacity(low.size, options.last().size))
            )
            taken += bits
            bits.toSortedSet()
        }
        for ((bits, packed) in chosen.zip(contents)) {
            val (packing, content) = packed
            val header = ByteArray(HEADER)
            MAGIC.toByteArray().copyInto(header)
            header[4] = code(bits).toByte()
            header[5] = packing.toByte()
            header.put32(6, content.size.toLong())
            sha256(content).copyInto(header, 14)
            put(low, 0, header, setOf(bits.first()))
            put(low, HEADER_SAMPLES, content, bits)
        }
        val data = opened.build(low)
        return chosen.zip(contents) { bits, (_, content) -> Hidden(data, opened.suffix, bits, content.size, capacity(low.size, bits.size)) }
    }

    /**
     * Returns what [hide] has hidden. If there are several secrets, this is the one that uses exactly [on], or the
     * lowest bit. Throws [PasswordException] if the password is missing or wrong.
     */
    fun reveal(carrier: ByteArray, password: String? = null, on: Set<Int>? = null): Secret {
        val layer = layers(carrier, Cover.open(carrier, pictures, sounds).low).firstOrNull { on == null || it.info.bits == on }
            ?: throw Ds2pException("nothing is hidden in this file, or it was changed afterwards")
        var packing = layer.packing
        var content = get(layer.low, HEADER_SAMPLES, layer.info.size, layer.info.bits)
        if (!sha256(content).contentEquals(layer.checksum)) {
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

    private class Found(val info: Layer, val low: ByteArray, val packing: Int, val checksum: ByteArray)

    /** All secrets by their lowest bit; [low] are the lowest bytes of the [carrier]. */
    private fun layers(carrier: ByteArray, low: ByteArray): List<Found> {
        val found = sortedMapOf<Int, Found>()
        fun search(low: ByteArray) {
            if (low.size < HEADER_SAMPLES) return
            for (bit in MODES) {
                val header = get(low, 0, HEADER, setOf(bit))
                val bits = decode(header.u8(4))
                val size = header.u32(6)
                if (bit !in found && header.hasAt(0, MAGIC) && bits.firstOrNull() == bit && header.u32(10) == 0L &&
                    size <= capacity(low.size, bits.size)
                ) {
                    val packing = header.u8(5)
                    found[bit] = Found(Layer(bits, size.toInt(), packing == ENCRYPTED), low, packing, header.copyOfRange(14, HEADER))
                }
            }
        }
        search(low)
        // Pictures can become sounds directly and the other way round, with the same bytes in a different order.
        try {
            DirectSound.otherOrders(carrier, pictures).forEach(::search)
        } catch (_: Ds2pException) {
            // not convertible, so nothing can be hidden this way
        }
        return found.values.toList()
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
        private const val COMBINATION = 0x10 // plus 1, 2 and 4 for the bits, if these are not just the lowest ones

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

        /** The byte of the header that says which bits are used. */
        private fun code(bits: Set<Int>) =
            if (bits == (1..bits.size).toSet()) bits.size // as in older versions, which know no other
            else COMBINATION or bits.sumOf { 1 shl (it - 1) }

        private fun decode(code: Int): Set<Int> = when {
            code in MODES -> (1..code).toSet()
            code and 7.inv() == COMBINATION -> MODES.filter { code shr (it - 1) and 1 == 1 }.toSet()
            else -> emptySet()
        }

        private fun put(low: ByteArray, start: Int, data: ByteArray, bits: Set<Int>) {
            val shifts = bits.sortedDescending().map { it - 1 }.toIntArray()
            val keep = shifts.fold(0xFF) { mask, shift -> mask and (1 shl shift).inv() }
            val total = data.size * 8L
            var at = start
            var done = 0L
            while (done < total) {
                var value = low[at].toInt() and keep
                for (shift in shifts) {
                    if (done < total) value = value or ((data[(done shr 3).toInt()].toInt() shr (7 - (done and 7).toInt()) and 1) shl shift)
                    done++
                }
                low[at++] = value.toByte()
            }
        }

        private fun get(low: ByteArray, start: Int, size: Int, bits: Set<Int>): ByteArray {
            val shifts = bits.sortedDescending().map { it - 1 }.toIntArray()
            val out = ByteArray(size)
            val total = size * 8L
            var done = 0L
            var at = start
            while (done < total) {
                val value = low[at++].toInt()
                for (shift in shifts) {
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
