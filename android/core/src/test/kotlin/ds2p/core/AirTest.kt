package ds2p.core

import java.io.File
import java.util.Random
import kotlin.math.PI
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AirTest {
    private val random = Random(5)
    private fun noise(size: Int) = ByteArray(size).also(random::nextBytes)

    /** What a microphone hears: echoes, noise, a clock that runs differently, and other sounds. */
    private fun room(
        sound: ShortArray, echoes: List<Pair<Int, Double>> = emptyList(), reverb: Double = 0.0, snr: Double = 40.0,
        ppm: Double = 0.0, gain: Double = 0.1, hum: Double = 0.0,
    ): ShortArray {
        val wet = DoubleArray(sound.size + 12_000)
        for (i in sound.indices) wet[i] += sound[i].toDouble()
        for ((delay, strength) in echoes) for (i in sound.indices) wet[i + delay] += sound[i] * strength
        if (reverb > 0) {
            // Many small echoes that fade within 0.3 s.
            val tail = List(400) { random.nextInt(8000) + 50 }.map { it to random.nextGaussian() * 10.0.pow(-3.0 * it / 13_000) }
            val scale = reverb / sqrt(tail.sumOf { it.second * it.second })
            for ((delay, strength) in tail) for (i in sound.indices) wet[i + delay] += sound[i] * strength * scale
        }
        val power = sqrt(sound.sumOf { it.toDouble() * it } / sound.size)
        val step = 1 + ppm / 1e6
        return ShortArray(((wet.size - 2) / step).toInt()) {
            val at = it * step
            val i = floor(at).toInt()
            val f = at - i
            val value = wet[i] * (1 - f) + wet[i + 1] * f + random.nextGaussian() * power / 10.0.pow(snr / 20) +
                sin(2 * PI * 100 * it / 44100) * power * hum
            (value * gain).coerceIn(-32768.0, 32767.0).toInt().toShort()
        }
    }

    private fun sound(sender: AirSender, packets: Int) = (1..packets).flatMap { sender.next().asList() }.toShortArray()

    /** Returns the share of packets that arrive. */
    private fun rate(speed: Speed, count: Int = 12, room: (ShortArray) -> ShortArray): Double {
        var found = 0
        val packets = List(count) { noise(Modem.BYTES - 2) }
        val listener = Listener { packet -> if (packets.any { it.contentEquals(packet) }) found++ }
        val sound = packets.flatMap { Modem.send(it, speed).asList() }.toShortArray()
        listener.add(ShortArray(3000))
        listener.add(room(sound))
        listener.add(ShortArray(20_000))
        return found.toDouble() / count
    }

    @Test
    fun recoversAnyLostBlocks() {
        for (count in listOf(1, 2, 7, 128)) {
            val data = List(count) { noise(20) }
            repeat(5) {
                val kept = (0 until Erasure.TOTAL).shuffled(random).take(count)
                val solved = Erasure.solve(kept.associateWith { Erasure.block(data, it) }, count)
                for (i in data.indices) assertArrayEquals(data[i], solved[i])
            }
        }
    }

    @Test
    fun repairsWrongBits() {
        val bits = ByteArray(2240) { if (it < 2234) random.nextInt(2).toByte() else 0 }
        val soft = Viterbi.encode(bits).map { if (it.toInt() == 0) 1f else -1f }.toFloatArray()
        for (i in soft.indices) if (random.nextInt(25) == 0) soft[i] = -soft[i]
        assertArrayEquals(bits, Viterbi.decode(soft))
    }

    @Test
    fun packetsSurviveTheRoom() {
        val near = listOf(40 to 0.5, 90 to -0.35, 150 to 0.2)
        val report = StringBuilder()
        for (speed in Speed.entries) {
            val results = linkedMapOf(
                "clean" to rate(speed) { room(it) },
                "quiet" to rate(speed) { room(it, gain = 0.003) },
                "echo" to rate(speed) { room(it, near, snr = 20.0) },
                "clock +200" to rate(speed) { room(it, near, snr = 20.0, ppm = 200.0) },
                "clock -200" to rate(speed) { room(it, near, snr = 20.0, ppm = -200.0) },
                "hum" to rate(speed) { room(it, hum = 3.0, snr = 20.0) },
                "reverb -10 dB" to rate(speed) { room(it, reverb = 0.32, snr = 20.0) },
                "reverb -6 dB" to rate(speed) { room(it, reverb = 0.5, snr = 20.0) },
                "reverb -3 dB" to rate(speed) { room(it, reverb = 0.7, snr = 20.0) },
                "reverb 0 dB" to rate(speed) { room(it, reverb = 1.0, snr = 20.0) },
                "noise 3 dB" to rate(speed) { room(it, snr = 3.0) },
                "noise 0 dB" to rate(speed) { room(it, snr = 0.0) },
                "noise -3 dB" to rate(speed) { room(it, snr = -3.0) },
                "noise -6 dB" to rate(speed) { room(it, snr = -6.0) },
            )
            report.append("$speed $results\n")
            // Beyond these limits, not every packet has to arrive.
            val hard = if (speed == Speed.FAST) setOf("reverb -3 dB", "reverb 0 dB", "noise 0 dB", "noise -3 dB", "noise -6 dB")
            else setOf("reverb 0 dB", "noise -3 dB", "noise -6 dB")
            for ((name, rate) in results) if (name !in hard) assertTrue("$speed $name: $rate", rate > 0.9)
        }
        println(report)
    }

    @Test
    fun hugeUnpackedFilesAreRejected() {
        val bomb = deflate(ByteArray(AirSender.MAX_FILE + 1))
        assertEquals(null, inflate(bomb, limit = AirSender.MAX_FILE))
        assertEquals(AirSender.MAX_FILE + 1, inflate(bomb)!!.size)
        assertThrows(Ds2pException::class.java) { AirSender(ByteArray(AirSender.MAX_FILE + 1), "x", Speed.FAST) }
    }

    @Test
    fun wholeFilesArriveUnchanged() {
        for ((size, speed) in listOf(0 to Speed.FAST, 1 to Speed.ROBUST, 5000 to Speed.FAST, 60_000 to Speed.FAST, 3000 to Speed.ROBUST)) {
            val file = noise(size)
            val sender = AirSender(file, "zdjęcie.jpg", speed)
            val receiver = AirReceiver()
            val got = mutableListOf<AirReceiver.File>()
            var sent = 0
            while (got.isEmpty() && sent < 3 * sender.packets + 20) {
                val part = room(sound(sender, 4), listOf(60 to 0.4), snr = 20.0, ppm = 80.0)
                sent += 4
                // Now and then something loud happens.
                if (random.nextInt(3) == 0) for (i in 0 until 30_000) part[20_000 + i] = (random.nextGaussian() * 5000).toInt().toShort()
                var at = 0
                while (at < part.size) { // in pieces, as from a microphone
                    val piece = part.copyOfRange(at, minOf(part.size, at + 4096))
                    got += receiver.add(piece)
                    at += piece.size
                }
            }
            println("$size bytes, $speed: ${sender.packets} packets needed, $sent sent")
            assertArrayEquals(file, got.single().data)
            assertEquals("zdjęcie.jpg", got.single().name)
            assertEquals(receiver.progress!!.needed, receiver.progress!!.received)
            // The sender goes on, but the file comes only once.
            assertTrue(receiver.add(sound(sender, 4)).isEmpty())
        }
    }

    @Test
    fun exchangesWithPython() {
        for (name in listOf("fast", "robust")) {
            val wav = File("src/test/resources/air_$name.wav").readBytes()
            val info = Wav.parse(wav)
            val sound = ShortArray((info.end - info.start) / 2) { wav.u16(info.start + 2 * it).toShort() }
            val got = AirReceiver().add(sound + ShortArray(20_000)).single()
            assertEquals("zdjęcie-$name.bin", got.name)
            assertArrayEquals(File("src/test/resources/secret.wav").readBytes().copyOf(if (name == "fast") 700 else 200), got.data)
        }
        // For check_interop.py; the first packets are missing.
        for (speed in Speed.entries) {
            val sender = AirSender(File("src/test/resources/secret.wav").readBytes(), "zdjęcie.wav", speed)
            repeat(2) { sender.next() }
            val sound = sound(sender, sender.packets)
            val bytes = ByteArray(sound.size * 2) { (sound[it / 2].toInt() shr 8 * (it % 2)).toByte() }
            File("build/interop").mkdirs()
            File("build/interop/air-$speed.wav").writeBytes(Sounds.wav16(bytes, 1, AirSender.RATE))
        }
    }

    @Test
    fun showsTheBeginningOfAFile() {
        for (file in listOf(noise(50_000), ByteArray(300_000) { (it / 1000 xor (it % 97)).toByte() })) {
            val sender = AirSender(file, "a.png", Speed.FAST)
            val receiver = AirReceiver()
            assertEquals(null, receiver.beginning())
            receiver.add(sound(sender, 9) + ShortArray(20_000))
            val first = receiver.beginning()!!
            assertTrue(first.size > 9 * 264 - 100 && first.size < file.size)
            assertArrayEquals(file.copyOf(first.size), first)
            sender.next() // lost, so what follows cannot be shown yet
            receiver.add(sound(sender, 5) + ShortArray(20_000))
            assertArrayEquals(first, receiver.beginning())
        }
    }

    /** A picture with soft shapes, bright on the left and dark on the right. */
    private fun scene(width: Int, height: Int) = Array(height) { y ->
        DoubleArray(width) { x -> 60 * sin(x * 0.03 + y * 0.01) + 50 * sin(x * 0.011 - y * 0.02) + 50 - 100.0 * x / width }
    }

    @Test
    fun picturesAppearWithoutBeingRecognised() {
        for ((width, rate) in listOf(700 to 48000, 1501 to 44100, 333 to 44100)) {
            val height = 250_000 / width
            val rows = scene(width, height)
            val step = rate / 44100.0 * 1.00005 // another clock, too
            val before = 12_345
            val played = ShortArray(before + ((width * height - 2) / step).toInt()) {
                if (it < before) return@ShortArray (random.nextGaussian() * 20).toInt().toShort()
                val at = (it - before) * step
                val i = floor(at).toInt()
                val value = rows[i / width][i % width] * (1 - at + i) + rows[(i + 1) / width][(i + 1) % width] * (at - i)
                (value * 20 + random.nextGaussian() * 200).toInt().toShort()
            }
            val view = SoundView()
            for (at in played.indices step 4096) view.add(played.copyOfRange(at, minOf(played.size, at + 4096)))
            assertTrue(view.found)
            assertEquals(1.0, view.period / (width / step), 0.0002) // the slanted shapes pull it a little
            // The same picture, apart from which rows are visible.
            val shown = view.picture()
            var best = 0.0
            for (last in height - 4 until height) {
                val a = mutableListOf<Double>()
                val b = mutableListOf<Double>()
                for (row in 0 until minOf(100, height - 5)) for (x in 0 until SoundView.WIDTH) {
                    a += shown.data.u8((SoundView.HEIGHT - 1 - row) * SoundView.WIDTH + x) - 128.0
                    b += rows[last - row][x * width / SoundView.WIDTH]
                }
                val meanA = a.average()
                val meanB = b.average()
                val product = a.indices.sumOf { (a[it] - meanA) * (b[it] - meanB) }
                best = maxOf(best, product / sqrt(a.sumOf { (it - meanA) * (it - meanA) } * b.sumOf { (it - meanB) * (it - meanB) }))
            }
            println("width $width: period ${view.period}, similarity $best")
            assertTrue("width $width: $best", best > 0.9)
        }
    }

    @Test
    fun roundShapesDoNotSlantThePicture() {
        val view = SoundView()
        for (part in 0 until 90) {
            view.add(ShortArray(4096) {
                val time = part * 4096 + it
                val x = time % 600 - 300
                val y = time / 600 % 400 - 200
                val value = if (x * x + y * y < 150 * 150) 6000 else -x * 5
                (value + random.nextGaussian() * 100).toInt().toShort()
            })
            // At any time, not only at the end.
            if (part > 40) assertEquals("part $part", 600.0, view.period, 0.03)
        }
    }

    @Test
    fun anySoundCanBeSeen() {
        val view = SoundView()
        assertTrue(view.picture().data.all { it.u() == 128 })
        view.add(ShortArray(100_000))
        assertTrue(view.picture().data.all { it.u() == 128 })
        view.add(ShortArray(300_000) { (random.nextGaussian() * 1000).toInt().toShort() })
        assertTrue(!view.found)
        assertTrue(view.picture().data.toSet().size > 200)
        view.add(ShortArray(300_000) { (sin(2 * PI * 440 * it / 44100) * 9000).toInt().toShort() })
        assertTrue(view.found) // stripes
    }

    private fun Byte.u() = toInt() and 0xFF

    @Test
    fun noiseIsNoFile() {
        val receiver = AirReceiver()
        val sound = ShortArray(44100 * 20) { (random.nextGaussian() * 3000).toInt().toShort() }
        assertTrue(receiver.add(sound).isEmpty())
        assertEquals(null, receiver.progress)
    }
}
