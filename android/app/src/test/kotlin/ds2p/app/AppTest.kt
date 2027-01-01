package ds2p.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.content.Intent
import android.Manifest
import android.net.Uri
import android.os.Looper
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.core.content.IntentCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import ds2p.core.AirReceiver
import ds2p.core.AirSender
import ds2p.core.FileKind
import ds2p.core.SoundPicture
import ds2p.core.Speed
import ds2p.core.Steganography
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.abs
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowAudioRecord
import org.robolectric.shadows.ShadowAudioTrack
import org.robolectric.shadows.ShadowMediaPlayer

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

    /** Background work that often returns to the main thread stands still unless this runs it. */
    private fun waitWithLooper(condition: () -> Boolean) = compose.waitUntil(20_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    /** Tells the buttons from the tabs with the same title. */
    private fun hasNoTab() = !SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)

    private fun screenshot(name: String) {
        compose.waitForIdle()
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
        assertEquals("photo_jpeg.wav", model.result!!.name) // still there, e.g. to share it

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
        compose.onNode(hasText("Your message") and hasSetTextAction()).performScrollTo().performTextInput("meet at noon")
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
    fun hidesSeveralSecretsTogether() {
        compose.onNodeWithText("Hide").performClick()
        act { model.openCover(uri("photo_plain.dng")) }
        val hide = compose.onNode(hasText("Hide") and hasNoTab())
        compose.onNodeWithText("Bit 1").performScrollTo().assertIsOn()
        compose.onNode(hasText("Your message") and hasSetTextAction()).performScrollTo().performTextInput("one")
        // Bits 1 and 3 for the first secret.
        compose.onNodeWithText("Bit 3").performScrollTo().performClick()
        compose.onNodeWithText("Bit 3").assertIsOn()
        compose.onNode(hasText("Password (optional)")).performScrollTo().performTextInput("abc")
        compose.onNode(hasText("Repeat password")).performScrollTo().performTextInput("abc")
        compose.onNodeWithText("Add another secret").performScrollTo().performClick()
        assertEquals(listOf(setOf(1, 3)), model.queue.map { it.bits })
        compose.onNodeWithText("Bit 1").performScrollTo().assertIsNotEnabled()
        hide.performScrollTo().assertIsEnabled() // the first alone
        compose.onNode(hasText("Your message") and hasSetTextAction()).performScrollTo().performTextInput("two")
        compose.onNodeWithText("Bit 2").performScrollTo().assertIsOn()
        compose.onNodeWithText("Add another secret").assertDoesNotExist() // no bits left
        screenshot("hide-several")
        hide.performScrollTo().performClick()
        compose.waitUntil(20_000) { model.result != null }
        assertEquals(2, model.message!!.lines().size)
        val file = File.createTempFile("hidden", ".dng").apply { writeBytes(model.result!!.data) }

        act { model.selectTab(2) }
        act { model.openCarrier(Uri.fromFile(file)) }
        assertTrue(model.passwordNeeded)
        screenshot("reveal-several")
        act { model.reveal("abc") }
        assertEquals("one", model.revealedText)
        compose.onNode(hasText("Bits 2")).performScrollTo().performClick()
        assertFalse(model.passwordNeeded)
        act { model.reveal("") }
        assertEquals("two", model.revealedText)

        // Nothing fits into this file any more.
        act { model.selectTab(1) }
        act { model.openCover(Uri.fromFile(file)) }
        assertEquals(emptySet<Int>(), model.freeBits)
        compose.onNodeWithText("All three bits are used.").performScrollTo()
        hide.assertIsNotEnabled()
    }

    @Test
    fun removesQueuedSecrets() {
        act { model.selectTab(1) }
        act { model.openCover(uri("photo_plain.dng")) }
        val file = File.createTempFile("secret", ".txt").apply { writeText("one") }
        act { model.openSecret(Uri.fromFile(file)) }
        compose.onNodeWithText("Add another secret").performScrollTo().performClick()
        assertEquals(file.name, model.queue.single().item.name)
        assertNull(model.secret)
        compose.onNodeWithContentDescription("Remove").performScrollTo().performClick()
        assertTrue(model.queue.isEmpty())
        assertEquals(setOf(1, 2, 3), model.freeBits)
    }

    @Test
    fun receivesFilesThroughTheMicrophone() {
        val file = resource("hidden1.png").copyOf(3000)
        val sender = AirSender(file, "../photo.png", Speed.FAST)
        var piece = ShortArray(0)
        var at = 0
        var missed = 0
        @Suppress("DEPRECATION")
        ShadowAudioRecord.setSource(object : ShadowAudioRecord.AudioRecordSource {
            override fun readInShortArray(data: ShortArray, offset: Int, size: Int, blocking: Boolean): Int {
                for (i in 0 until size) {
                    if (at == piece.size) {
                        piece = sender.next()
                        if (missed++ in 3..5) piece.fill(0) // lost
                        at = 0
                    }
                    data[offset + i] = piece[at++]
                }
                return size
            }
        })
        compose.onNodeWithText("Live").performClick()
        screenshot("live")
        // Without the permission, Android asks; the test says no.
        compose.runOnUiThread { model.listen() }
        compose.waitUntil(20_000) { model.message != null }
        assertEquals("The microphone cannot be used. Another app may be using it.", model.message)
        assertFalse(model.listening)

        shadowOf(compose.activity.application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        compose.onNodeWithText("Listen").performScrollTo().performClick()
        compose.waitUntil(30_000) { model.result != null }
        assertEquals("photo.png", model.result!!.name)
        assertArrayEquals(file, model.result!!.data)
        compose.waitUntil(5_000) { !model.listening } // the microphone is off again
        assertNull(model.heard)
        screenshot("live-received")
    }

    @Test
    fun showsPicturesWhileListening() {
        ShadowMediaPlayer.setMediaInfoProvider { ShadowMediaPlayer.MediaInfo(5000, 0) }
        shadowOf(compose.activity.application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        // First a sound that is no file, but a picture: a bright disc.
        var time = 0
        var piece = ShortArray(0)
        var at = 0
        var left = Int.MAX_VALUE
        val heard = ByteArrayOutputStream()
        val sender = AirSender(resource("picture_rgb.png"), "photo.png", Speed.FAST)
        @Suppress("DEPRECATION")
        ShadowAudioRecord.setSource(object : ShadowAudioRecord.AudioRecordSource {
            override fun readInShortArray(data: ShortArray, offset: Int, size: Int, blocking: Boolean): Int {
                Thread.sleep(5)
                for (i in 0 until size) {
                    data[offset + i] = if (left == Int.MAX_VALUE) {
                        val x = time % 600 - 300
                        val y = time++ / 600 % 400 - 200
                        if (x * x + y * y < 150 * 150) 6000 else (-x * 5).toShort()
                    } else if (at < piece.size) piece[at++] else if (left > 0) {
                        left--
                        piece = sender.next()
                        at = 1
                        piece[0]
                    } else 0
                    heard.write(data[offset + i].toInt())
                    heard.write(data[offset + i].toInt() shr 8)
                }
                return size
            }
        })
        act { model.selectTab(3) }
        act { model.listen() }
        waitWithLooper { time > 600 * 400 }
        screenshot("live-heard")
        assertNull(model.arriving)
        // Then most of a real one.
        left = sender.packets - 5
        waitWithLooper { model.emerging != null && left == 0 }
        screenshot("live-emerging")
        assertNull(model.result)
        compose.onNodeWithText("Stop").performScrollTo().performClick()
        waitWithLooper { !model.listening && model.preview != null }
        assertNull(model.emerging)

        // The picture holds exactly what the microphone heard.
        assertEquals("recording.dng", model.result!!.name)
        val sound = SoundPicture.decode(model.result!!.data)
        val expected = heard.toByteArray()
        assertTrue(sound.size - 44 in expected.size - 8192..expected.size) // the last piece may be too late
        assertArrayEquals(expected.copyOf(sound.size - 44), sound.copyOfRange(44, sound.size))
        screenshot("live-recorded")
        compose.onNodeWithText("Sound").performScrollTo().performClick()
        waitWithLooper { model.preview is ResultPreview.Sound } // it can be played
        assertEquals("recording.wav", model.result!!.name)
        assertArrayEquals(sound, model.result!!.data)
        compose.onNodeWithText("Picture").performScrollTo().performClick()
        waitWithLooper { model.preview is ResultPreview.Image }
        assertEquals("recording.dng", model.result!!.name)
    }

    @Test
    fun keepsTheRecordingWhenTheAppIsLeft() {
        shadowOf(compose.activity.application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        var reads = 0
        @Suppress("DEPRECATION")
        ShadowAudioRecord.setSource(object : ShadowAudioRecord.AudioRecordSource {
            override fun readInShortArray(data: ShortArray, offset: Int, size: Int, blocking: Boolean): Int {
                Thread.sleep(5)
                for (i in 0 until size) data[offset + i] = (i * 3).toShort()
                reads++
                return size
            }
        })
        act { model.selectTab(3) }
        act { model.listen() }
        waitWithLooper { reads > 5 }
        compose.onNodeWithText("Convert").assertIsNotEnabled()
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        waitWithLooper { model.preview != null }
        assertFalse(model.listening)
        assertEquals("recording.dng", model.result!!.name)
    }

    @Test
    fun sendsFilesAsSound() {
        val heard = ByteArrayOutputStream()
        ShadowAudioTrack.addAudioDataListener { _, data, _ -> synchronized(heard) { heard.write(data) } }
        act { model.selectTab(3) }
        act { model.openOutgoing(uri("picture_jpeg.jpg")) }
        compose.onNode(hasText("Send") and hasClickAction()).performScrollTo().performClick()
        compose.waitUntil(20_000) { (model.sent ?: 0) > model.outgoing!!.packets + 2 }
        screenshot("live-sending")
        compose.onNodeWithText("Stop").performScrollTo().performClick()
        compose.waitUntil(5_000) { model.sent == null }
        val bytes = synchronized(heard) { heard.toByteArray() }
        val samples = ShortArray(bytes.size / 2) { ((bytes[2 * it].toInt() and 0xFF) or (bytes[2 * it + 1].toInt() shl 8)).toShort() }
        val got = AirReceiver().add(samples + ShortArray(20_000)).single()
        assertEquals("picture_jpeg.jpg", got.name)
        assertArrayEquals(resource("picture_jpeg.jpg"), got.data)

        // Large pictures can be made smaller.
        act { model.openOutgoing(uri("photo_plain.dng")) }
        assertTrue(model.smaller!!.packets < model.outgoing!!.packets)
        assertEquals("photo_plain-small.jpg", model.smaller!!.file.name)
        compose.onNodeWithText("Shrink the picture").performScrollTo().performClick()
        screenshot("live-send")

        // Leaving the tab stops the sound.
        compose.onNode(hasText("Send") and hasClickAction()).performScrollTo().performClick()
        compose.waitUntil(20_000) { model.sent != null }
        act { model.selectTab(0) }
        compose.waitUntil(5_000) { model.sent == null }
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
        compose.onNodeWithText("Options").performScrollTo().performClick()
        compose.onNodeWithText("FLAC").performScrollTo().performClick()
        compose.onNodeWithText("Make sound").performScrollTo().performClick()
        compose.waitUntil(20_000) { model.result != null }
        assertEquals("photo_jpeg.flac", model.result!!.name)
    }

    @Test
    fun previewsPictures() {
        act { model.openSource(uri("flac_PCM_16_2.flac")) }
        compose.onNodeWithText("Make picture").performScrollTo().performClick()
        compose.waitUntil(20_000) { model.preview != null }
        assertTrue(model.preview is ResultPreview.Image)
        compose.onNodeWithContentDescription("Preview").performScrollTo().assertIsDisplayed()
        screenshot("preview-picture")
        act { model.selectTab(1) }
        assertNull(model.preview)
        // Neither picture nor sound.
        assertNull(compose.activity.previewOf("text".toByteArray()))
    }

    @Test
    fun playsSounds() {
        ShadowMediaPlayer.setMediaInfoProvider { ShadowMediaPlayer.MediaInfo(5000, 0) }
        act { model.openSource(uri("photo_jpeg.dng")) }
        compose.onNodeWithText("Make sound").performScrollTo().performClick()
        compose.waitUntil(20_000) { model.preview != null }
        val player = (model.preview as ResultPreview.Sound).player
        assertEquals(5000, player.duration)
        compose.onNodeWithContentDescription("Play").performScrollTo().performClick()
        assertTrue(player.playing)
        compose.onNodeWithContentDescription("Pause").assertIsDisplayed()
        screenshot("preview-sound")
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED) // in the background
        assertFalse(player.playing)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        act { player.play() }
        act { model.selectTab(1) }
        assertFalse(player.playing)
        act { player.play() } // too late, but harmless
        assertFalse(player.playing)
        for (name in listOf("aiff_24.aiff", "flac_PCM_24_2.flac", "pcm16.wav")) {
            assertTrue(name, compose.activity.previewOf(resource(name)) is ResultPreview.Sound)
        }
    }

    /** One test for everything about sharing, because FileProvider remembers the folders of the first test. */
    @Test
    fun sharesResults() {
        act { model.openSource(uri("flac_PCM_16_2.flac")) }
        compose.onNodeWithText("Make picture").performScrollTo().performClick()
        compose.waitUntil(20_000) { model.preview != null }
        compose.onNodeWithText("Share").performScrollTo().performClick()
        compose.waitUntil(20_000) { !model.busy }
        compose.waitForIdle()
        val chooser = shadowOf(compose.activity).nextStartedActivity
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val send = IntentCompat.getParcelableExtra(chooser, Intent.EXTRA_INTENT, Intent::class.java)!!
        val uri = IntentCompat.getParcelableExtra(send, Intent.EXTRA_STREAM, Uri::class.java)!!
        val resolver = compose.activity.contentResolver
        // Messengers would compress a picture.
        assertEquals(listOf("application/octet-stream", "application/octet-stream"), listOf(send.type, resolver.getType(uri)))
        assertTrue(chooser.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        val copy = compose.activity.readFile(uri)
        assertEquals("flac_PCM_16_2.dng", copy.name)
        assertArrayEquals(model.result!!.data, copy.data)

        val other = compose.activity.shareIntent(Result("../../a/b.png", byteArrayOf(1)))
        val otherSend = IntentCompat.getParcelableExtra(other, Intent.EXTRA_INTENT, Intent::class.java)!!
        val otherUri = IntentCompat.getParcelableExtra(otherSend, Intent.EXTRA_STREAM, Uri::class.java)!!
        assertEquals(listOf("image/png", "image/png"), listOf(otherSend.type, resolver.getType(otherUri)))
        assertEquals(".._.._a_b.png", compose.activity.readFile(otherUri).name)

        val folder = File(compose.activity.cacheDir, "shared")
        compose.activity.deleteOldShared()
        assertEquals(2, folder.walk().count { it.isFile })
        compose.activity.deleteOldShared(System.currentTimeMillis() + 2 * 60 * 60 * 1000)
        assertEquals(0, folder.walk().count { it.isFile })
    }

    @Test
    fun receivesFilesFromOtherApps() {
        val shared = Uri.parse("content://gallery/photo_plain.dng")
        val send = Intent(Intent.ACTION_SEND).setType("image/x-adobe-dng").putExtra(Intent.EXTRA_STREAM, shared)
        assertEquals(shared, send.sharedFile())
        assertNull(Intent(Intent.ACTION_MAIN).sharedFile())
        assertNull(Intent(send).putExtra(Intent.EXTRA_STREAM, Uri.parse("file:///data/data/ds2p.app/x")).sharedFile())
        for (type in listOf("image/x-adobe-dng", "audio/mpeg", "application/octet-stream")) {
            val found = compose.activity.packageManager.queryIntentActivities(Intent(Intent.ACTION_SEND).setType(type).addCategory(Intent.CATEGORY_DEFAULT), 0)
            assertTrue(type, found.any { it.activityInfo.name == "ds2p.app.MainActivity" })
        }

        fun register() = shadowOf(compose.activity.contentResolver).registerInputStream(shared, resource("photo_plain.dng").inputStream())
        register()
        act { model.receive(shared) }
        screenshot("received")
        compose.onNodeWithText("Convert it").performClick()
        compose.waitUntil(20_000) { model.source != null }
        assertEquals(FileKind.PHOTO, model.kind)
        register()
        act { model.receive(shared) }
        compose.onNodeWithText("Hide it in another file").performClick()
        compose.waitUntil(20_000) { model.secret != null }
        compose.waitForIdle()
        assertEquals(1, model.tab)
        compose.onNodeWithText("photo_plain.dng", substring = true).performScrollTo().assertIsDisplayed()
        act { model.receive(shared) }
        compose.onNodeWithText("Cancel").performClick()
        compose.waitForIdle()
        assertNull(model.received)
    }

    @Test
    fun opensWithSharedFile() {
        val shared = Uri.parse("content://gallery/a.wav")
        val intent = Intent(compose.activity, MainActivity::class.java).setAction(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, shared)
        ActivityScenario.launch<MainActivity>(intent).use { scenario ->
            scenario.onActivity { assertEquals(shared, ViewModelProvider(it)[MainViewModel::class.java].received) }
        }
    }

    @Test
    fun convertsJpegAndPng() {
        for (name in listOf("picture_jpeg.jpg", "picture_palette.png", "picture_rgb.png")) {
            act { model.openSource(uri(name)) }
            compose.onNodeWithText("Make sound").performScrollTo().performClick()
            compose.waitUntil(20_000) { model.result != null }
            // Close to Python: JPEG decoders round differently.
            val expected = resource(name.substringBefore('.') + ".wav")
            val sound = model.result!!.data
            fun sample(file: ByteArray, i: Int) = (file[44 + 2 * i].toInt() and 0xFF) or (file[45 + 2 * i].toInt() shl 8)
            val count = (expected.size - 44) / 2
            val difference = (0 until count).sumOf { abs(sample(expected, it) - sample(sound, it)) } / count
            assertTrue("$name $difference", difference < 600)
            val file = File.createTempFile("sound", ".wav").apply { writeBytes(sound) }
            act { model.openSource(Uri.fromFile(file)) }
            compose.onNodeWithText("Restore photo").performScrollTo().performClick()
            compose.waitUntil(20_000) { model.result != null }
            assertArrayEquals(resource(name), model.result!!.data)
            assertEquals(name.substringAfter('.'), model.result!!.name.substringAfterLast('.'))
        }
    }

    @Test
    fun rebuildsPicturesFromTheirSound() {
        act { model.openSource(uri("picture_jpeg.jpg")) }
        compose.onNodeWithText("From the sound itself").performScrollTo().performClick()
        compose.onNodeWithText("From a copy inside the sound").assertIsNotSelected()
        screenshot("direct")
        compose.onNodeWithText("Make sound").performScrollTo().performClick()
        compose.waitUntil(20_000) { model.result != null }

        // What the user would expect: hide in the sound, turn it back into the picture, reveal from the picture.
        val sound = File.createTempFile("sound", ".wav").apply { writeBytes(model.result!!.data) }
        act { model.selectTab(1) }
        act { model.openCover(Uri.fromFile(sound)) }
        act { model.hide("meet at noon", null, "") }
        val hidden = File.createTempFile("hidden", ".wav").apply { writeBytes(model.result!!.data) }
        act { model.selectTab(0) }
        act { model.openSource(Uri.fromFile(hidden)) }
        assertEquals(FileKind.DIRECT_SOUND, model.kind)
        compose.onNodeWithText("Rebuild picture").performScrollTo().performClick()
        compose.waitUntil(20_000) { model.preview != null }
        assertTrue(model.result!!.name.endsWith(".png"))
        compose.onNodeWithContentDescription("Preview").performScrollTo().assertIsDisplayed()
        screenshot("rebuilt")
        val expected = decodePicture(resource("picture_jpeg.jpg"))!!.data
        val actual = decodePicture(model.result!!.data)!!.data
        assertTrue(expected.indices.all { abs((expected[it].toInt() and 0xFF) - (actual[it].toInt() and 0xFF)) <= 1 })
        val picture = File.createTempFile("picture", ".png").apply { writeBytes(model.result!!.data) }
        act { model.selectTab(2) }
        act { model.openCarrier(Uri.fromFile(picture)) }
        act { model.reveal("") }
        assertEquals("meet at noon", model.revealedText)

        act { model.selectTab(0) }
        act { model.openSource(uri("photo_jpeg.dng")) }
        compose.onNodeWithText("From the sound itself").assertDoesNotExist() // not for DNG
        compose.onNodeWithText("From a copy inside the sound").assertIsSelected()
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
    fun startsEveryTabWithItsFile() {
        for ((index, title) in listOf("Choose a sound or photo", "Choose a sound or photo", "Choose a file").withIndex()) {
            act { model.selectTab(index) }
            compose.onNodeWithText(title).assertIsDisplayed().assertHasClickAction()
            screenshot("empty-$index")
        }
    }

    @Test
    @Config(qualifiers = "+night")
    fun hasDarkColors() {
        act { model.openSource(uri("flac_PCM_16_2.flac")) }
        compose.onNodeWithText("Make picture").performScrollTo().performClick()
        compose.waitUntil(20_000) { model.preview != null }
        screenshot("dark")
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
