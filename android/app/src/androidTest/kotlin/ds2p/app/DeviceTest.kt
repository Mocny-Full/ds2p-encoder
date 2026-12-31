package ds2p.app

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import ds2p.core.FileKind
import ds2p.core.SoundPicture
import ds2p.core.Sounds
import ds2p.core.Steganography
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** What needs a real Android system: its decoders and its cryptography. */
@RunWith(AndroidJUnit4::class)
class DeviceTest {
    private fun asset(name: String) =
        InstrumentationRegistry.getInstrumentation().context.assets.open(name).use { it.readBytes() }

    private fun ByteArray.u16(at: Int) = (this[at].toInt() and 0xFF) or (this[at + 1].toInt() shl 8)

    /** The files hold a sine of 440 Hz at half volume for one second. */
    @Test
    fun decodesCompressedSounds() {
        for ((name, channels) in listOf("stereo.mp3" to 2, "mono.mp3" to 1, "stereo.m4a" to 2, "mono.m4a" to 1)) {
            val file = asset(name)
            assertEquals(name, FileKind.SOUND, FileKind.of(file))
            val wav = Sounds.toWav(file, ::decodeSound)
            assertEquals(name, channels, wav.u16(22))
            val rate = wav.u16(24) and 0xFFFF
            assertEquals(name, 44100, rate)
            val frames = (wav.size - 44) / 2 / channels
            assertTrue("$name $frames", abs(frames - rate) < rate / 10)
            for (c in 0 until channels) {
                var real = 0.0
                var imaginary = 0.0
                val count = rate / 2
                for (i in 0 until count) {
                    val value = wav.u16(44 + ((rate / 4 + i) * channels + c) * 2) / 32768.0
                    real += value * cos(2 * Math.PI * 440 * i / rate)
                    imaginary += value * sin(2 * Math.PI * 440 * i / rate)
                }
                val volume = 2 * hypot(real, imaginary) / count
                assertTrue("$name $volume", abs(volume - 0.5) < 0.03)
            }
            assertArrayEquals(name, wav, SoundPicture.decode(SoundPicture.encode(wav)))
        }
        assertNull(decodeSound("ID3".toByteArray() + ByteArray(500)))
        assertNull(decodeSound(asset("stereo.m4a").copyOf(300)))
    }

    @Test
    fun hidesInJpegWithPassword() {
        val bitmap = Bitmap.createBitmap(200, 100, Bitmap.Config.ARGB_8888)
        for (y in 0 until 100) for (x in 0 until 200) bitmap.setPixel(x, y, Color.rgb(x, 2 * y, 90))
        val jpeg = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it) }.toByteArray()
        val steganography = Steganography(::decodePicture, ::decodeSound)
        val hidden = steganography.hide(jpeg, "secret".toByteArray(), password = "zażółć")
        assertEquals(".png", hidden.suffix)
        assertEquals("secret", String(steganography.reveal(hidden.data, "zażółć").data))
    }

    @Test
    fun hidesInCompressedSound() {
        val steganography = Steganography(::decodePicture, ::decodeSound)
        val hidden = steganography.hide(asset("stereo.mp3"), "secret".toByteArray())
        assertEquals(".wav", hidden.suffix)
        assertEquals("secret", String(steganography.reveal(hidden.data).data))
    }
}
