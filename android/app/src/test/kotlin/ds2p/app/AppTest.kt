package ds2p.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModelProvider
import ds2p.core.FileKind
import ds2p.core.Steganography
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.abs
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xhdpi")
class AppTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private val model get() = ViewModelProvider(compose.activity)[MainViewModel::class.java]
    private val folder = File("../core/src/test/resources")

    private fun resource(name: String) = folder.resolve(name).readBytes()
    private fun uri(name: String) = Uri.fromFile(folder.resolve(name).absoluteFile)

    /** Runs an action of the model and waits until it is done. */
    private fun act(action: () -> Unit) {
        compose.runOnUiThread(action)
        compose.waitUntil(20_000) { !model.busy }
        compose.waitForIdle()
    }

    /** Tells the buttons from the tabs with the same title. */
    private fun hasNoTab() = !SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)

    private fun screenshot(name: String) {
        val file = File("build/screenshots/$name.png").apply { parentFile!!.mkdirs() }
        compose.runOnUiThread {
            val view = compose.activity.window.decorView
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            // The background must reach the bottom of the screen.
            assertEquals(bitmap.getPixel(2, 2), bitmap.getPixel(2, view.height - 3))
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    @Test
    fun convertsAndSaves() {
        act { model.openSource(uri("photo_jpeg.dng")) }
        assertEquals(FileKind.PHOTO, model.kind)
        screenshot("convert")
        compose.onNodeWithText("Make sound").performScrollTo().performClick()
        compose.waitUntil(20_000) { model.result != null }
        val file = File.createTempFile("saved", ".wav")
        act { model.save(Uri.fromFile(file)) }
        assertEquals("Saved.", model.message)

        act { model.openSource(Uri.fromFile(file)) }
        assertEquals(FileKind.SOUND_WITH_PHOTO, model.kind)
        compose.onNodeWithText("Restore photo").performScrollTo().performClick()
        compose.waitUntil(20_000) { model.result != null }
        assertArrayEquals(resource("photo_jpeg.dng"), model.result!!.data)
    }

    @Test
    fun hidesAndRevealsTextWithPassword() {
        compose.onNodeWithText("Hide").performClick()
        act { model.openCover(uri("photo_plain.dng")) }
        compose.onNode(hasText("Text") and hasSetTextAction()).performScrollTo().performTextInput("meet at noon")
        compose.onNode(hasText("Password (optional)")).performScrollTo().performTextInput("abc")
        compose.onNode(hasText("Hide") and hasNoTab()).assertIsNotEnabled()
        compose.onNode(hasText("Repeat password")).performScrollTo().performTextInput("abc")
        compose.onNode(hasText("Hide") and hasNoTab()).performScrollTo().assertIsEnabled()
        screenshot("hide")
        compose.onNode(hasText("Hide") and hasNoTab()).performClick()
        compose.waitUntil(20_000) { model.result != null }
        assertEquals("photo_plain-hidden.dng", model.result!!.name)
        val file = File.createTempFile("hidden", ".dng").apply { writeBytes(model.result!!.data) }

        act { model.selectTab(2) }
        act { model.openCarrier(Uri.fromFile(file)) }
        act { model.reveal("") }
        assertTrue(model.passwordNeeded)
        assertEquals("The secret is protected with a password.", model.message)
        act { model.reveal("wrong") }
        assertEquals("wrong password", model.message)
        act { model.reveal("abc") }
        assertEquals("meet at noon", model.revealedText)
        screenshot("reveal")
    }

    @Test
    fun convertsFlacBothWays() {
        act { model.openSource(uri("flac_PCM_16_2.flac")) }
        assertEquals(FileKind.SOUND, model.kind)
        compose.onNodeWithText("Make picture").performScrollTo().performClick()
        compose.waitUntil(20_000) { model.result != null }
        val picture = File.createTempFile("picture", ".dng").apply { writeBytes(model.result!!.data) }
        act { model.openSource(Uri.fromFile(picture)) }
        compose.onNodeWithText("Restore sound").performScrollTo().performClick()
        compose.waitUntil(20_000) { model.result != null }
        assertTrue(model.result!!.name.endsWith(".flac"))

        act { model.openSource(uri("photo_jpeg.dng")) }
        compose.onNodeWithText("Save as FLAC", substring = true).performScrollTo().performClick()
        compose.onNodeWithText("Make sound").performScrollTo().performClick()
        compose.waitUntil(20_000) { model.result != null }
        assertEquals("photo_jpeg.flac", model.result!!.name)
    }

    @Test
    fun showsErrors() {
        act { model.openSource(Uri.fromFile(File("missing"))) }
        assertEquals("The file could not be read.", model.message)
        act { model.selectTab(1) }
        act { model.openCover(uri("v1_8bit.wav")) }
        assertTrue(model.space.isNotEmpty())
        act { model.openCover(Uri.fromFile(File("build.gradle.kts").absoluteFile)) }
        assertEquals("this is not a supported sound or picture", model.message)
        assertNull(model.cover)
    }

    @Test
    fun savesWithTheTypeOfTheExtension() {
        for ((name, type) in mapOf("a.b.DNG" to "image/x-adobe-dng", "a.unknown" to "application/octet-stream", "a" to "application/octet-stream")) {
            val intent = SaveDocument().createIntent(compose.activity, name)
            assertEquals(type, intent.type)
            assertEquals(name, intent.getStringExtra(Intent.EXTRA_TITLE))
        }
    }

    @Test
    fun usesJpegAsCover() {
        val bitmap = Bitmap.createBitmap(200, 100, Bitmap.Config.ARGB_8888)
        for (y in 0 until 100) for (x in 0 until 200) bitmap.setPixel(x, y, Color.rgb(x, 2 * y, 90))
        val jpeg = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it) }.toByteArray()
        val picture = decodePicture(jpeg)!!
        assertEquals(listOf(200, 100, 3), listOf(picture.width, picture.height, picture.channels))
        val at = (50 * 200 + 120) * 3
        for ((i, expected) in listOf(120, 100, 90).withIndex()) {
            assertTrue(abs((picture.data[at + i].toInt() and 0xFF) - expected) < 12)
        }
        val hidden = Steganography(::decodePicture).hide(jpeg, "hi".toByteArray())
        assertEquals("hi", String(Steganography().reveal(hidden.data).data))
        assertNull(decodePicture(byteArrayOf(1, 2, 3)))
    }
}
