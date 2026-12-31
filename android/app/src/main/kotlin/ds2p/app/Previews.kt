package ds2p.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import ds2p.core.Ds2pException
import ds2p.core.Picture
import ds2p.core.Preview
import ds2p.core.Sounds
import java.io.IOException
import java.nio.ByteBuffer

/** What a result looks or sounds like. */
sealed interface ResultPreview {
    class Image(val bitmap: Bitmap) : ResultPreview
    class Sound(val player: SoundPlayer) : ResultPreview
}

/** Returns null for files that are neither a sound nor a picture, or that this phone cannot show. */
fun Context.previewOf(file: ByteArray): ResultPreview? = try {
    if (Sounds.isSound(file)) SoundPlayer.open(this, file)?.let(ResultPreview::Sound) else decodeSmall(file)?.let(ResultPreview::Image)
} catch (_: Ds2pException) {
    null
} catch (_: OutOfMemoryError) { // the result itself is fine and can still be saved
    null
}

/** If [partial] is set, the end of the file may be missing. */
fun decodeSmall(file: ByteArray, side: Int = PREVIEW_SIDE, partial: Boolean = false): Bitmap? {
    // Android does not know the previews that ds2p writes, and not every raw format.
    Preview.embedded(file, side)?.let { return bitmap(it) }
    return try {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(file))) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            if (partial) decoder.setOnPartialImageListener { true }
            decoder.setTargetSampleSize(maxOf(1, maxOf(info.size.width, info.size.height) / side))
        }
    } catch (_: IOException) {
        Preview.raw(file, side)?.let(::bitmap)
    }
}

fun bitmap(picture: Picture): Bitmap {
    val step = picture.channels
    val colours = IntArray(picture.width * picture.height) {
        fun part(c: Int) = picture.data[it * step + minOf(c, step - 1)].toInt() and 0xFF
        0xFF shl 24 or (part(0) shl 16) or (part(1) shl 8) or part(2)
    }
    return Bitmap.createBitmap(colours, picture.width, picture.height, Bitmap.Config.ARGB_8888)
}

/** Plays a sound from memory. To be used on the main thread, apart from [open]. */
class SoundPlayer private constructor(context: Context, private val player: MediaPlayer) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(MUSIC)
        .setOnAudioFocusChangeListener { if (it < 0) pause() } // e.g. a call
        .build()
    private var released = false
    val duration = player.duration.coerceAtLeast(0)
    var playing by mutableStateOf(false)
        private set
    val position get() = if (released) 0 else player.currentPosition.coerceIn(0, duration)

    init {
        player.setOnCompletionListener { stopped() }
        player.setOnErrorListener { _, _, _ -> stopped(); true }
    }

    fun play() {
        if (released || audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return
        player.start()
        playing = true
    }

    fun pause() {
        if (!playing) return
        player.pause()
        stopped()
    }

    fun seek(position: Int) {
        if (!released) player.seekTo(position)
    }

    fun release() {
        if (released) return
        stopped()
        released = true
        player.release()
    }

    private fun stopped() {
        playing = false
        audio.abandonAudioFocusRequest(focus)
    }

    companion object {
        private val MUSIC = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()

        fun open(context: Context, file: ByteArray): SoundPlayer? {
            // Android has no reader for AIFF, and not for every kind of FLAC.
            return tryOpen(context, file) ?: try {
                tryOpen(context, Sounds.toWav(file, null))
            } catch (_: Ds2pException) { // compressed
                null
            }
        }

        private fun tryOpen(context: Context, file: ByteArray): SoundPlayer? {
            val player = MediaPlayer()
            try {
                player.setAudioAttributes(MUSIC)
                player.setDataSource(BytesSource(file))
                player.prepare()
                return SoundPlayer(context, player)
            } catch (_: IOException) {
            } catch (_: IllegalStateException) {
            } catch (_: IllegalArgumentException) {
            }
            player.release()
            return null
        }
    }
}

private const val PREVIEW_SIDE = 1024
