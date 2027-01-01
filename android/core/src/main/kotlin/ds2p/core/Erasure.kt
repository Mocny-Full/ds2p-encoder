package ds2p.core

/**
 * Reed-Solomon code against lost blocks: any [data] different ones of the [TOTAL] possible blocks are enough to
 * get everything back. Blocks below [data] are the data itself; the others are recovery blocks.
 */
internal object Erasure {
    const val TOTAL = 255
    private val exp = IntArray(510)
    private val log = IntArray(256)

    init {
        var x = 1
        for (i in 0 until 255) {
            exp[i] = x
            exp[i + 255] = x
            log[x] = i
            x = x shl 1
            if (x > 255) x = x xor 0x11D
        }
    }

    private fun times(a: Int, b: Int) = if (a == 0 || b == 0) 0 else exp[log[a] + log[b]]
    private fun inverse(a: Int) = exp[255 - log[a]]

    /** The factor of data block [column] in recovery block [index]: a Cauchy matrix, so every selection can be solved. */
    private fun factor(index: Int, column: Int) = inverse(index xor column)

    private fun addScaled(to: ByteArray, from: ByteArray, factor: Int) {
        if (factor == 0) return
        val shift = log[factor]
        for (i in to.indices) {
            val value = from[i].toInt() and 0xFF
            if (value != 0) to[i] = (to[i].toInt() xor exp[log[value] + shift]).toByte()
        }
    }

    fun block(data: List<ByteArray>, index: Int): ByteArray {
        if (index < data.size) return data[index]
        val out = ByteArray(data[0].size)
        for ((column, block) in data.withIndex()) addScaled(out, block, factor(index, column))
        return out
    }

    /** Returns the [count] data blocks from at least that many blocks by their index. */
    fun solve(blocks: Map<Int, ByteArray>, count: Int): List<ByteArray> {
        val missing = (0 until count).filter { it !in blocks }
        val indices = blocks.keys.filter { it >= count }.sorted().take(missing.size)
        require(indices.size == missing.size)
        val rows = indices.map { index -> IntArray(missing.size) { factor(index, missing[it]) } }
        val values = indices.map { index ->
            blocks.getValue(index).copyOf().also { value ->
                for (column in 0 until count) blocks[column]?.let { addScaled(value, it, factor(index, column)) }
            }
        }
        // Gauss-Jordan elimination. The pivots of a Cauchy matrix are never zero.
        for (p in missing.indices) {
            val scale = inverse(rows[p][p])
            for (c in missing.indices) rows[p][c] = times(rows[p][c], scale)
            for (i in values[p].indices) values[p][i] = times(values[p][i].toInt() and 0xFF, scale).toByte()
            for (r in missing.indices) {
                val factor = rows[r][p]
                if (r == p || factor == 0) continue
                for (c in missing.indices) rows[r][c] = rows[r][c] xor times(factor, rows[p][c])
                addScaled(values[r], values[p], factor)
            }
        }
        val solved = missing.zip(values).toMap()
        return List(count) { blocks[it] ?: solved.getValue(it) }
    }
}
