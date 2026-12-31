package ds2p.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/** How the bits are sent. [ROBUST] takes twice as long and copes with more noise and echo. */
enum class Speed(internal val bitsPerCarrier: Int) {
    FAST(2), ROBUST(1);

    internal val symbols get() = Modem.CODED / (Modem.CARRIERS * bitsPerCarrier)

    /** The length of a packet in samples. */
    internal val length get() = (symbols + 2) * Modem.SYMBOL
}

/**
 * Turns packets of bytes into sound that survives the way from a loudspeaker to a microphone.
 *
 * A packet starts with a chirp, which rises for [Speed.FAST] and falls for [Speed.ROBUST]. Then symbols follow, each
 * with [CARRIERS] tones at once and a cyclic prefix against echo (OFDM). Every tone carries its bits in the change of
 * its phase since the symbol before, so the first symbol holds no data.
 */
internal object Modem {
    const val RATE = 44100
    const val FFT = 1024
    const val PREFIX = 256
    const val SYMBOL = FFT + PREFIX
    const val FIRST = 24 // 1034 Hz
    const val CARRIERS = 112 // up to 5814 Hz
    const val BYTES = 280 // of a packet, with two empty ones at the end for the code
    const val CODED = BYTES * 8 * 2
    private const val STRIDE = 1013

    val chirps = Speed.entries.associateWith { speed ->
        DoubleArray(FFT) {
            val t = it.toDouble() / FFT
            val (from, to) = if (speed == Speed.FAST) 1000.0 to 5900.0 else 5900.0 to 1000.0
            val phase = 2 * PI * FFT / RATE * (from * t + (to - from) * t * t / 2)
            sin(phase) * minOf(1.0, 16 * t, 16 * (1 - t))
        }
    }

    /** Pseudo-random bits that keep the sound even, whatever the data is. */
    private val noise = ByteArray(CODED).also { bits ->
        var register = 0x5AA5
        for (i in bits.indices) {
            bits[i] = (register and 1).toByte()
            register = register shr 1 xor (if (register and 1 == 1) 0xB400 else 0)
        }
    }
    private val fft = Fft(FFT)

    fun send(content: ByteArray, speed: Speed): ShortArray {
        require(content.size <= BYTES - 2)
        val bits = ByteArray(BYTES * 8) { if (it / 8 < content.size) (content[it / 8].toInt() shr 7 - it % 8 and 1).toByte() else 0 }
        val coded = Viterbi.encode(bits)
        // Neighbours are sent far from each other, so that a disturbance does not hit them together.
        val mixed = ByteArray(CODED)
        for (i in coded.indices) mixed[position(i)] = (coded[i].toInt() xor noise[i].toInt()).toByte()

        val out = ShortArray(speed.length)
        for ((i, value) in chirps.getValue(speed).withIndex()) out[i] = (value * 0.5 * Short.MAX_VALUE).toInt().toShort()
        val phases = DoubleArray(CARRIERS) { PI * it * it / CARRIERS } // spreads the peaks of the tones
        val re = DoubleArray(FFT)
        val im = DoubleArray(FFT)
        for (symbol in 0..speed.symbols) {
            if (symbol > 0) for (c in 0 until CARRIERS) {
                val at = ((symbol - 1) * CARRIERS + c) * speed.bitsPerCarrier
                phases[c] += if (speed == Speed.ROBUST) PI * mixed[at] else when (mixed[at] * 2 + mixed[at + 1]) {
                    0 -> PI / 4
                    1 -> -PI / 4
                    2 -> 3 * PI / 4
                    else -> -3 * PI / 4
                }
            }
            re.fill(0.0)
            im.fill(0.0)
            for (c in 0 until CARRIERS) {
                re[FIRST + c] = cos(phases[c])
                im[FIRST + c] = sin(phases[c])
            }
            fft.inverse(re, im)
            val scale = 0.22 * FFT / sqrt(CARRIERS / 2.0) * Short.MAX_VALUE
            val start = (symbol + 1) * SYMBOL
            for (i in 0 until SYMBOL) {
                val value = re[(i + FFT - PREFIX) % FFT] * scale
                out[start + i] = value.coerceIn(-32767.0, 32767.0).toInt().toShort()
            }
        }
        return out
    }

    private fun position(i: Int) = i * STRIDE % CODED

    /** Returns the most likely content of the packet at [start] of the [sound]. Only a checksum can tell if it is right. */
    fun receive(sound: DoubleArray, start: Int, speed: Speed): ByteArray {
        val symbols = speed.symbols
        val re = DoubleArray(FFT)
        val im = DoubleArray(FFT)
        val lastRe = DoubleArray(CARRIERS)
        val lastIm = DoubleArray(CARRIERS)
        // The change of each tone from symbol to symbol.
        val x = Array(symbols) { DoubleArray(CARRIERS) }
        val y = Array(symbols) { DoubleArray(CARRIERS) }
        for (symbol in 0..symbols) {
            // Early enough for echoes that are weaker than what came before them, and the other way round.
            System.arraycopy(sound, start + (symbol + 1) * SYMBOL + PREFIX - EARLY, re, 0, FFT)
            im.fill(0.0)
            fft.forward(re, im)
            for (c in 0 until CARRIERS) {
                val a = re[FIRST + c]
                val b = im[FIRST + c]
                if (symbol > 0) {
                    x[symbol - 1][c] = a * lastRe[c] + b * lastIm[c]
                    y[symbol - 1][c] = b * lastRe[c] - a * lastIm[c]
                }
                lastRe[c] = a
                lastIm[c] = b
            }
        }
        turnBack(x, y, speed)

        val soft = FloatArray(CODED)
        for (c in 0 until CARRIERS) {
            // Tones that are weak or disturbed count less.
            var strength = 0.0
            for (s in 0 until symbols) strength += if (speed == Speed.ROBUST) abs(x[s][c]) else (abs(x[s][c]) + abs(y[s][c])) / 2
            strength /= symbols
            var error = 0.0
            for (s in 0 until symbols) {
                val dx = abs(x[s][c]) - strength
                val dy = if (speed == Speed.ROBUST) y[s][c] else abs(y[s][c]) - strength
                error += dx * dx + dy * dy
            }
            val weight = if (strength == 0.0) 0.0 else strength / (error / symbols + strength * strength * 0.01)
            for (s in 0 until symbols) {
                val at = (s * CARRIERS + c) * speed.bitsPerCarrier
                soft[at] = (x[s][c] * weight).toFloat().coerceIn(-50f, 50f)
                if (speed == Speed.FAST) soft[at + 1] = (y[s][c] * weight).toFloat().coerceIn(-50f, 50f)
            }
        }
        val bits = Viterbi.decode(FloatArray(CODED) { if (noise[it].toInt() == 1) -soft[position(it)] else soft[position(it)] })
        return ByteArray(BYTES - 2) { i -> (0 until 8).fold(0) { byte, b -> byte shl 1 or bits[i * 8 + b].toInt() }.toByte() }
    }

    /** The clocks of two devices differ, which turns high tones more than low ones. Finds out how much and undoes it. */
    private fun turnBack(x: Array<DoubleArray>, y: Array<DoubleArray>, speed: Speed) {
        // This power of the values does not depend on the data any more.
        val power = 2 * speed.bitsPerCarrier
        val re = DoubleArray(CARRIERS)
        val im = DoubleArray(CARRIERS)
        for (s in x.indices) for (c in 0 until CARRIERS) {
            val size = hypot(x[s][c], y[s][c])
            if (size == 0.0) continue
            var a = x[s][c] / size
            var b = y[s][c] / size
            var p = 1
            while (p < power) {
                val square = a * a - b * b
                b = 2 * a * b
                a = square
                p *= 2
            }
            if (speed == Speed.FAST) a = -a.also { b = -b }
            re[c] += a * size
            im[c] += b * size
        }
        var best = Double.NEGATIVE_INFINITY
        var turn = 0.0
        for (step in -60..60) {
            val angle = step * 0.01 / (FIRST + CARRIERS)
            var sum = 0.0
            for (c in 0 until CARRIERS) {
                val phase = power * angle * (FIRST + c)
                sum += re[c] * cos(phase) + im[c] * sin(phase)
            }
            if (sum > best) {
                best = sum
                turn = angle
            }
        }
        for (s in x.indices) for (c in 0 until CARRIERS) {
            val cos = cos(turn * (FIRST + c))
            val sin = sin(turn * (FIRST + c))
            val a = x[s][c]
            x[s][c] = a * cos + y[s][c] * sin
            y[s][c] = y[s][c] * cos - a * sin
        }
    }

    private const val EARLY = 96
}

/** Finds packets in a continuous sound. */
internal class Listener(private val onPacket: (ByteArray) -> Unit) {
    private class Candidate(val start: Long, val speed: Speed)

    private val fft = Fft(BLOCK)
    private val input = DoubleArray(BLOCK) // the last KERNEL samples come again at the start of the next block
    private var filled = KERNEL

    /** Filtered sound; [offset] is the position of its first sample. */
    private var sound = DoubleArray(1 shl 17)
    private var size = 0
    private var offset = 0L
    private val pending = mutableListOf<Candidate>()
    private val peaks = Speed.entries.associateWith { Peak() }

    /** The best match with a chirp lately. */
    private class Peak(var at: Long = -1, var score: Double = 0.0)

    private val filterRe = DoubleArray(BLOCK)
    private val filterIm = DoubleArray(BLOCK)
    private val chirpRe = Speed.entries.associateWith { DoubleArray(BLOCK) }
    private val chirpIm = Speed.entries.associateWith { DoubleArray(BLOCK) }

    init {
        // Lets only the frequencies pass that are used.
        val low = 850.0 / Modem.RATE
        val high = 6050.0 / Modem.RATE
        for (i in 0 until TAPS) {
            val t = i - TAPS / 2
            val ideal = if (t == 0) 2 * (high - low) else (sin(2 * PI * high * t) - sin(2 * PI * low * t)) / (PI * t)
            filterRe[i] = ideal * (0.54 - 0.46 * cos(2 * PI * i / (TAPS - 1)))
        }
        fft.forward(filterRe, filterIm)
        for ((speed, chirp) in Modem.chirps) {
            val re = chirpRe.getValue(speed)
            val im = chirpIm.getValue(speed)
            for (i in chirp.indices) re[i] = chirp[chirp.size - 1 - i]
            fft.forward(re, im)
            multiply(re, im, filterRe, filterIm)
        }
    }

    private fun multiply(re: DoubleArray, im: DoubleArray, byRe: DoubleArray, byIm: DoubleArray) {
        for (i in re.indices) {
            val a = re[i]
            re[i] = a * byRe[i] - im[i] * byIm[i]
            im[i] = a * byIm[i] + im[i] * byRe[i]
        }
    }

    fun add(samples: ShortArray, count: Int = samples.size) {
        for (i in 0 until count) {
            input[filled++] = samples[i] / 32768.0
            if (filled == BLOCK) {
                process()
                System.arraycopy(input, BLOCK - KERNEL, input, 0, KERNEL)
                filled = KERNEL
            }
        }
    }

    private fun process() {
        val re = input.copyOf()
        val im = DoubleArray(BLOCK)
        fft.forward(re, im)
        val matches = Speed.entries.map { speed ->
            val a = re.copyOf()
            val b = im.copyOf()
            multiply(a, b, chirpRe.getValue(speed), chirpIm.getValue(speed))
            fft.inverse(a, b)
            a
        }
        multiply(re, im, filterRe, filterIm)
        fft.inverse(re, im)
        val hop = BLOCK - KERNEL
        if (size + hop > sound.size) sound = sound.copyOf(sound.size * 2)
        System.arraycopy(re, KERNEL, sound, size, hop)
        val before = size
        size += hop

        val length = Modem.FFT
        var energy = 0.0
        for (i in maxOf(0, before - length) until before) energy += sound[i] * sound[i]
        for (i in before until size) {
            energy += sound[i] * sound[i]
            if (i >= length) energy -= sound[i - length] * sound[i - length]
            val start = offset + i - length + 1
            for ((speed, match) in Speed.entries.zip(matches)) {
                val value = match[KERNEL + i - before]
                val score = if (energy > SILENCE) value * abs(value) / (energy * CHIRP_ENERGY.getValue(speed)) else 0.0
                val peak = peaks.getValue(speed)
                if (abs(score) > THRESHOLD && abs(score) > peak.score && start >= 0) {
                    peak.score = abs(score)
                    peak.at = start
                } else if (peak.score > 0 && start - peak.at > NEAR) {
                    pending += Candidate(peak.at, speed)
                    peak.score = 0.0
                }
            }
        }

        val ready = pending.filter { it.start + it.speed.length <= offset + size }
        pending -= ready.toSet()
        for (candidate in ready.sortedBy { it.start }) {
            onPacket(Modem.receive(sound, (candidate.start - offset).toInt(), candidate.speed))
        }
        val needed = (pending.map { it.start } + peaks.values.filter { it.score > 0 }.map { it.at } + (offset + size - length)).min()
        val drop = (needed - offset).toInt()
        if (drop > sound.size / 2) {
            System.arraycopy(sound, drop, sound, 0, size - drop)
            size -= drop
            offset += drop
        }
    }

    private companion object {
        const val BLOCK = 8192
        const val TAPS = 257
        const val KERNEL = TAPS - 1 + Modem.FFT - 1
        const val THRESHOLD = 0.08 // of 1, the square of a correlation
        const val NEAR = 600
        const val SILENCE = 1e-7
        val CHIRP_ENERGY = Modem.chirps.mapValues { (_, chirp) -> chirp.sumOf { it * it } }
    }
}
