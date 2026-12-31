package ds2p.core

import java.util.zip.CRC32

/**
 * Sends a file as sound, so that another phone gets exactly the same file through its microphone.
 *
 * The file is cut into blocks. After all blocks, recovery blocks follow, which replace any that got lost. This never
 * ends by itself: the sender cannot know when the receiver has everything.
 *
 * Packet: checksum of the content (4 bytes), length of the content (3), number of the packet (3), block, CRC-32.
 * Content: length of the name (1 byte), name, SHA-256 of the file, 1 if compressed or 0, file.
 */
class AirSender(file: ByteArray, name: String, private val speed: Speed) {
    private val content: ByteArray
    private val groups: List<List<ByteArray>>
    private val id: ByteArray
    private var number = 0

    init {
        if (file.size > MAX_FILE) throw Ds2pException("the file is too large to be sent as sound")
        var title = name
        while (title.toByteArray().size > 255) title = title.drop(1) // keeps the extension
        val packed = deflate(file, 9)
        val small = packed.size < file.size
        content = join(
            listOf(
                byteArrayOf(title.toByteArray().size.toByte()), title.toByteArray(), sha256(file),
                byteArrayOf(if (small) 1 else 0), if (small) packed else file,
            )
        )
        id = ByteArray(4).also { it.put32(0, crc(content)) }
        val blocks = content.indices.step(BLOCK).map { content.copyOfRange(it, minOf(it + BLOCK, content.size)).copyOf(BLOCK) }
        val count = ceilDiv(blocks.size, GROUP)
        groups = List(count) { g -> blocks.filterIndexed { i, _ -> i % count == g } }
    }

    /** How many packets are needed at least. */
    val packets = groups.sumOf { it.size }

    /** Returns the sound of the next packet, without end: 16-bit mono at [RATE]. */
    fun next(): ShortArray {
        val group = number % groups.size
        val block = Erasure.block(groups[group], number / groups.size % Erasure.TOTAL)
        val packet = ByteArray(PACKET)
        id.copyInto(packet)
        packet.put24(4, content.size)
        packet.put24(7, number)
        block.copyInto(packet, HEADER)
        packet.put32(PACKET - 4, crc(packet, PACKET - 4))
        number = (number + 1) % (groups.size * Erasure.TOTAL)
        return Modem.send(packet, speed)
    }

    companion object {
        const val RATE = Modem.RATE
        const val MAX_FILE = 16_000_000

        /** How long it takes to send this many packets. */
        fun seconds(packets: Int, speed: Speed) = packets * speed.length.toLong() / RATE
    }
}

/** Listens for files from [AirSender]. */
class AirReceiver {
    class File(val name: String, val data: ByteArray)

    /** The state of a transfer in blocks. */
    data class Progress(val received: Int, val needed: Int)

    private class Transfer(val length: Int) {
        val blocks = ceilDiv(length, BLOCK)
        val groups = List(ceilDiv(blocks, GROUP)) { HashMap<Int, ByteArray>() }
        var done = false

        fun count(group: Int) = ceilDiv(blocks - group, groups.size)
        val progress get() = Progress(groups.indices.sumOf { minOf(groups[it].size, count(it)) }, blocks)

        /** The content up to the first block that is missing. */
        fun beginning(): ByteArray {
            val parts = (0 until blocks).asSequence().map { groups[it % groups.size][it / groups.size] }.takeWhile { it != null }
            return join(parts.filterNotNull().toList()).let { if (it.size > length) it.copyOf(length) else it }
        }

        fun content(): ByteArray {
            val solved = groups.mapIndexed { g, blocks -> Erasure.solve(blocks, count(g)) }
            return join(List(blocks) { solved[it % groups.size][it / groups.size] }).copyOf(length)
        }
    }

    // Two senders at a time are possible if their packets do not overlap.
    private val transfers = object : LinkedHashMap<String, Transfer>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<String, Transfer>) = size > 4
    }
    private val finished = mutableListOf<File>()
    private val listener = Listener(::packet)

    /** The transfer of the last packet, or null before the first. */
    var progress: Progress? = null
        private set

    private var latest: Transfer? = null

    /** Returns the file of the last packet as far as it is known from its start, without a check, or null. */
    fun beginning(): ByteArray? {
        val content = latest?.takeIf { !it.done }?.beginning() ?: return null
        if (content.isEmpty()) return null
        val at = 1 + content.u8(0) + 33
        if (content.size <= at) return null
        val data = content.copyOfRange(at, content.size)
        return if (content.u8(at - 1) == 1) inflate(data, limit = AirSender.MAX_FILE, partial = true) else data
    }

    /** Takes the next sound from the microphone and returns files that have become complete. */
    fun add(samples: ShortArray, count: Int = samples.size): List<File> {
        listener.add(samples, count)
        return finished.toList().also { finished.clear() }
    }

    private fun packet(packet: ByteArray) {
        if (packet.u32(PACKET - 4) != crc(packet, PACKET - 4)) return
        val length = packet.u24(4)
        val number = packet.u24(7)
        if (length < MIN_CONTENT || length > AirSender.MAX_FILE + 1000) return
        val transfer = transfers.getOrPut("${packet.u32(0)} $length") { Transfer(length) }
        val groups = transfer.groups
        latest = transfer
        if (transfer.done) return
        val group = number % groups.size
        val index = number / groups.size
        if (index >= Erasure.TOTAL) return
        // More than enough blocks are of no use.
        if (groups[group].size < transfer.count(group)) groups[group].putIfAbsent(index, packet.copyOfRange(HEADER, HEADER + BLOCK))
        progress = transfer.progress
        if (groups.indices.any { groups[it].size < transfer.count(it) }) return

        val content = transfer.content()
        transfer.done = true
        groups.forEach { it.clear() }
        if (crc(content) == packet.u32(0)) open(content)?.let(finished::add)
    }

    private fun open(content: ByteArray): File? {
        val at = 1 + content.u8(0)
        if (at + 33 > content.size) return null
        val data = content.copyOfRange(at + 33, content.size)
        val file = if (content.u8(at + 32) == 1) inflate(data, limit = AirSender.MAX_FILE) ?: return null else data
        if (!sha256(file).contentEquals(content.copyOfRange(at, at + 32))) return null
        return File(String(content, 1, at - 1), file)
    }

    private companion object {
        const val MIN_CONTENT = 34
    }
}

private const val BLOCK = 264
private const val HEADER = 10
private const val PACKET = HEADER + BLOCK + 4
private const val GROUP = 128 // as many recovery blocks are possible

private fun crc(data: ByteArray, size: Int = data.size) = CRC32().apply { update(data, 0, size) }.value
private fun ByteArray.u24(at: Int) = u8(at) or (u8(at + 1) shl 8) or (u8(at + 2) shl 16)
private fun ByteArray.put24(at: Int, value: Int) = repeat(3) { this[at + it] = (value shr 8 * it).toByte() }
