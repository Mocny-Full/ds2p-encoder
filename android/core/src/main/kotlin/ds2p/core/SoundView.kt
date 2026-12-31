package ds2p.core

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.sqrt

/**
 * Shows any sound as a moving picture: one sample after another becomes a pixel, row by row, as in the pictures and
 * sounds that ds2p makes. The newest row is at the bottom.
 *
 * If the sound repeats after some time, as the rows of a picture do, the rows of the view get this length. So a
 * picture that is being played somewhere appears without any marks in the sound.
 */
class SoundView {
    private val sound = FloatArray(SIZE) // a ring
    private var total = 0L
    private var checked = 0L

    /** Where a row starts, not far from the end of the sound. */
    private var anchor = 0.0

    /** The length of a row in samples. */
    var period = WIDTH.toDouble()
        private set

    /** Whether the length was found in the sound. */
    var found = false
        private set

    /** How similar the sound was to itself at every distance, with the last seconds counting most. */
    private val similar by lazy { DoubleArray(WINDOW) }
    private val fft by lazy { Fft(2 * WINDOW) }

    fun add(samples: ShortArray, count: Int = samples.size) {
        for (i in 0 until count) sound[(total++ and MASK).toInt()] = samples[i].toFloat()
        if (total - checked >= AirSender.RATE && total >= WINDOW) {
            checked = total
            findPeriod()
        }
        while (anchor + 2 * period <= total) anchor += period
    }

    private fun at(position: Long) = if (position < 0 || position < total - SIZE || position >= total) 0f else sound[(position and MASK).toInt()]

    /** Returns the last rows in grey; silence is medium grey. Loud and quiet sounds get the same contrast. */
    fun picture(): Picture {
        val data = ByteArray(WIDTH * HEIGHT)
        val values = FloatArray(data.size)
        var sum = 0.0
        var count = 0
        for (row in 0 until HEIGHT) {
            val start = anchor - (HEIGHT - 1 - row) * period
            if (start + period < 0 || start < total - SIZE) continue
            for (x in 0 until WIDTH) {
                val from = floor(start + x * period / WIDTH).toLong()
                val to = maxOf(from + 1, floor(start + (x + 1) * period / WIDTH).toLong())
                var value = 0f
                for (i in from until to) value += at(i)
                value /= (to - from).toInt()
                values[row * WIDTH + x] = value
                sum += value.toDouble() * value
                count++
            }
        }
        val scale = 50 / maxOf(sqrt(sum / maxOf(count, 1)), QUIET)
        for (i in data.indices) data[i] = (128 + values[i] * scale).toInt().coerceIn(0, 255).toByte()
        return Picture(WIDTH, HEIGHT, 1, data)
    }

    /** Compares the sound with itself at every distance (autocorrelation). */
    private fun findPeriod() {
        val re = DoubleArray(2 * WINDOW)
        val im = DoubleArray(2 * WINDOW)
        for (i in 0 until WINDOW) re[i] = at(total - WINDOW + i).toDouble()
        val mean = re.sum() / WINDOW
        for (i in 0 until WINDOW) re[i] -= mean
        fft.forward(re, im)
        for (i in re.indices) {
            re[i] = re[i] * re[i] + im[i] * im[i]
            im[i] = 0.0
        }
        fft.inverse(re, im)
        val power = re[0] / WINDOW
        if (power < QUIET * QUIET) return // keeps what was there before a pause
        for (i in similar.indices) similar[i] = similar[i] * MEMORY + re[i] / (WINDOW - i) / power
        val match = { distance: Int -> similar[distance] / similar[0] }
        // Neighbours are always similar, so start where that ends.
        var first = 1
        while (first < LONGEST && match(first) > 0.1) first++
        val candidates = maxOf(first, SHORTEST)..LONGEST
        if (candidates.isEmpty()) return
        val best = candidates.maxByOrNull(match)!!
        if (match(best) < CLEAR) {
            if (found) setPeriod(WIDTH.toDouble(), false)
            return
        }
        // Of the multiples of a length, the shortest is the right one.
        var length = best.toDouble()
        for (part in 8 downTo 2) {
            val near = peak(match, best.toDouble() / part, 2)
            if (near >= candidates.first && match(near.toInt()) > 0.85 * match(best)) {
                length = near
                break
            }
        }
        // Slanted and round shapes in a picture pull at the length, but sharp edges at its sides do not. They show best
        // in the differences between neighbours, whose similarity follows from that of the sound.
        val bend = { distance: Int -> 2 * similar[distance] - similar[distance - 1] - similar[distance + 1] }
        val whole = 2 * (similar[0] - similar[1])
        val edges = { distance: Int -> if (whole > 0) bend(distance) / whole else 0.0 }
        // Over many rows, the length can be measured much better than one sample.
        var rows = 1
        while (length * rows * 2 < WINDOW / 2) {
            rows *= 2
            val range = maxOf(2, rows / 2)
            val sharp = peak(edges, length * rows, range)
            val far = if (edges(Math.round(sharp).toInt()) > SHARP) sharp else peak(match, length * rows, range)
            if (match(far.toInt()) < CLEAR / 2) break
            length = far / rows
        }
        setPeriod(length, true)
    }

    /** Returns the exact place of the best match within [range] of [distance]. */
    private fun peak(match: (Int) -> Double, distance: Double, range: Int): Double {
        val middle = Math.round(distance).toInt()
        if (middle - range < 2) return 0.0
        val best = (middle - range..middle + range).maxByOrNull(match)!!
        val left = match(best - 1)
        val right = match(best + 1)
        val bend = left - 2 * match(best) + right
        return best + if (bend < 0) (0.5 * (left - right) / bend).coerceIn(-0.5, 0.5) else 0.0
    }

    private fun setPeriod(length: Double, clear: Boolean) {
        val same = clear && found && abs(length - period) < 1
        period = length
        found = clear
        if (clear) findEdge(same)
        while (anchor + period > total) anchor -= period
        while (anchor + 2 * period <= total) anchor += period
    }

    /** Rows start where the brightness jumps in most of them: from the right edge of the picture to the left one. */
    private fun findEdge(known: Boolean) {
        val columns = floor(period).toInt()
        val rows = (WINDOW / period).toInt() - 1
        if (rows < 8) return
        val jumps = DoubleArray(columns)
        for (row in 1..rows) {
            val start = Math.round(anchor - row * period)
            for (c in 0 until columns) jumps[c] += abs(at(start + c) - at(start + c - 1)).toDouble()
        }
        val best = jumps.indices.maxByOrNull { jumps[it] }!!
        val typical = jumps.average()
        // Do not let the picture jump about without need.
        if (jumps[best] > typical * (if (known) 3 else 2)) anchor += best
    }

    companion object {
        const val WIDTH = 512
        const val HEIGHT = 320
        private const val SIZE = 1 shl 21
        private const val MASK = SIZE - 1L
        private const val WINDOW = 1 shl 16
        private const val SHORTEST = 100
        private const val LONGEST = 8000
        private const val CLEAR = 0.35
        private const val SHARP = 0.2
        private const val MEMORY = 0.7
        private const val QUIET = 8.0
    }
}
