package ds2p.core

/** Convolutional code that doubles the number of bits, so that wrong bits can be repaired. Constraint length 7. */
internal object Viterbi {
    private const val STATES = 64
    private const val A = 0x79 // 171 octal
    private const val B = 0x5B // 133 octal

    private fun parity(x: Int) = Integer.bitCount(x) and 1

    /** The last 6 [bits] must be 0. */
    fun encode(bits: ByteArray): ByteArray {
        val out = ByteArray(bits.size * 2)
        var state = 0
        for ((i, bit) in bits.withIndex()) {
            val register = bit.toInt() shl 6 or state
            out[2 * i] = parity(register and A).toByte()
            out[2 * i + 1] = parity(register and B).toByte()
            state = register shr 1
        }
        return out
    }

    /** Finds the most likely bits. [soft] is positive for a likely 0 and negative for a 1; its size is the certainty. */
    fun decode(soft: FloatArray): ByteArray {
        val count = soft.size / 2
        var score = FloatArray(STATES) { if (it == 0) 0f else -1e9f }
        var next = FloatArray(STATES)
        val choices = LongArray(count)
        for (i in 0 until count) {
            val a = soft[2 * i]
            val b = soft[2 * i + 1]
            var choice = 0L
            for (state in 0 until STATES) {
                val bit = state shr 5 // the newest
                val before = state shl 1 and 63
                var best = 0f
                for (lost in 0..1) {
                    val register = bit shl 6 or before or lost
                    val value = score[before or lost] + (if (SIGN_A[register]) -a else a) + (if (SIGN_B[register]) -b else b)
                    if (lost == 0 || value > best) {
                        best = value
                        if (lost == 1) choice = choice or (1L shl state)
                    }
                }
                next[state] = best
            }
            choices[i] = choice
            score = next.also { next = score }
        }
        val out = ByteArray(count)
        var state = 0
        for (i in count - 1 downTo 0) {
            out[i] = (state shr 5).toByte()
            state = state shl 1 and 63 or (choices[i] ushr state and 1L).toInt()
        }
        return out
    }

    private val SIGN_A = BooleanArray(128) { parity(it and A) == 1 }
    private val SIGN_B = BooleanArray(128) { parity(it and B) == 1 }
}
