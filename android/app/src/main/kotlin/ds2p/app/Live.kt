package ds2p.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import ds2p.core.AirSender
import java.io.IOException
import kotlin.math.log10
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

val Context.mayRecord get() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

/** Gives the sound of the microphone to [onSound] in small pieces until this is cancelled or it returns false. */
@SuppressLint("MissingPermission") // checked here, but lint does not see it
suspend fun Context.listen(onSound: suspend (samples: ShortArray, count: Int) -> Boolean) = withContext(Dispatchers.IO) {
    if (!mayRecord) throw IOException("no permission")
    val audio = getSystemService(AudioManager::class.java)
    // Other sources remove noise and echo in a way that suits voices and destroys data.
    val source = if (audio.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true") {
        MediaRecorder.AudioSource.UNPROCESSED
    } else {
        MediaRecorder.AudioSource.VOICE_RECOGNITION
    }
    val mono = AudioFormat.CHANNEL_IN_MONO
    val smallest = AudioRecord.getMinBufferSize(AirSender.RATE, mono, AudioFormat.ENCODING_PCM_16BIT)
    val record = try {
        // Two seconds, so that nothing is lost while the phone is busy.
        AudioRecord(source, AirSender.RATE, mono, AudioFormat.ENCODING_PCM_16BIT, maxOf(smallest, 4 * AirSender.RATE))
    } catch (e: IllegalArgumentException) {
        throw IOException(e)
    }
    try {
        if (record.state != AudioRecord.STATE_INITIALIZED) throw IOException("no microphone")
        try {
            record.startRecording()
        } catch (e: IllegalStateException) {
            throw IOException(e)
        }
        val samples = ShortArray(4096)
        do {
            ensureActive()
            val count = record.read(samples, 0, samples.size)
            if (count < 0) throw IOException("microphone error $count")
        } while (onSound(samples, count))
    } finally {
        record.release()
    }
}

/** Plays what [next] returns, one piece after another, until this is cancelled or another app needs the loudspeaker. */
suspend fun Context.send(next: suspend () -> ShortArray) = withContext(Dispatchers.IO) {
    val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
    val audio = getSystemService(AudioManager::class.java)
    var interrupted = false
    val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE).setAudioAttributes(attributes)
        .setOnAudioFocusChangeListener { if (it < 0) interrupted = true }.build()
    if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) throw IOException("loudspeaker in use")
    try {
        val format = AudioFormat.Builder().setSampleRate(AirSender.RATE)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()
        val smallest = AudioTrack.getMinBufferSize(AirSender.RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val track = try {
            AudioTrack.Builder().setAudioAttributes(attributes).setAudioFormat(format)
                .setBufferSizeInBytes(maxOf(smallest, AirSender.RATE)).build()
        } catch (e: UnsupportedOperationException) {
            throw IOException(e)
        }
        try {
            track.play()
            while (!interrupted) {
                val samples = next()
                val bytes = ByteArray(samples.size * 2) { (samples[it / 2].toInt() shr 8 * (it % 2)).toByte() }
                var at = 0
                while (at < bytes.size && !interrupted) {
                    ensureActive()
                    val count = track.write(bytes, at, minOf(8192, bytes.size - at))
                    if (count < 0) throw IOException("loudspeaker error $count")
                    at += count
                }
            }
        } finally {
            track.release()
        }
    } finally {
        audio.abandonAudioFocusRequest(focus)
    }
}

/** How loud a sound is, from 0 (below -60 dB) to 1. */
fun loudness(samples: ShortArray, count: Int): Float {
    if (count == 0) return 0f
    var sum = 0.0
    for (i in 0 until count) sum += samples[i].toDouble() * samples[i]
    return (1 + log10(sqrt(sum / count) / 32768 + 1e-9) / 3).coerceIn(0.0, 1.0).toFloat()
}
