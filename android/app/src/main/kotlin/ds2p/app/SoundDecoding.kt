package ds2p.app

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import ds2p.core.Ds2pException
import ds2p.core.Sounds
import java.io.ByteArrayOutputStream
import java.io.IOException

/** Decodes MP3, M4A and similar files with the decoders of the phone. */
fun decodeSound(file: ByteArray): ByteArray? {
    val extractor = MediaExtractor()
    try {
        extractor.setDataSource(BytesSource(file))
        val track = (0 until extractor.trackCount).firstOrNull {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
        } ?: return null
        extractor.selectTrack(track)
        val format = extractor.getTrackFormat(track)
        val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        try {
            codec.configure(format, null, null, 0)
            codec.start()
            return decode(extractor, codec)
        } finally {
            codec.release()
        }
    } catch (_: IOException) { // not a file that Android knows, or no decoder for it
        return null
    } catch (_: IllegalArgumentException) {
        return null
    } catch (_: IllegalStateException) { // includes errors of the decoder
        return null
    } finally {
        extractor.release()
    }
}

private fun decode(extractor: MediaExtractor, codec: MediaCodec): ByteArray? {
    val out = ByteArrayOutputStream()
    val info = MediaCodec.BufferInfo()
    var inputDone = false
    var idle = 0
    var format = codec.outputFormat
    while (true) {
        if (!inputDone) {
            val index = codec.dequeueInputBuffer(TIMEOUT_US)
            if (index >= 0) {
                val size = extractor.readSampleData(codec.getInputBuffer(index)!!, 0)
                if (size < 0) {
                    codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    inputDone = true
                } else {
                    codec.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
                    extractor.advance()
                }
            }
        }
        val index = codec.dequeueOutputBuffer(info, TIMEOUT_US)
        if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            // The real rate and channels are only known now, e.g. for HE-AAC.
            if (out.size() > 0) throw Ds2pException("sounds that change their format in the middle are not supported")
            format = codec.outputFormat
        } else if (index >= 0) {
            idle = 0
            val buffer = codec.getOutputBuffer(index)!!
            val part = ByteArray(info.size)
            buffer.position(info.offset)
            buffer.get(part)
            // Two bytes per sample and growing by doubling: stop before arrays overflow.
            if (out.size().toLong() + part.size > Int.MAX_VALUE / 2) throw Ds2pException("this sound is too long")
            out.write(part)
            codec.releaseOutputBuffer(index, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
        } else if (inputDone && ++idle > MAX_IDLE) {
            return null // the decoder does not finish
        }
    }
    val encoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
        format.getInteger(MediaFormat.KEY_PCM_ENCODING)
    } else {
        AudioFormat.ENCODING_PCM_16BIT
    }
    if (encoding != AudioFormat.ENCODING_PCM_16BIT) return null
    if (out.size() == 0) return null
    return Sounds.wav16(
        out.toByteArray(), format.getInteger(MediaFormat.KEY_CHANNEL_COUNT), format.getInteger(MediaFormat.KEY_SAMPLE_RATE),
    )
}

internal class BytesSource(private val data: ByteArray) : MediaDataSource() {
    override fun getSize() = data.size.toLong()

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (position >= data.size) return -1
        val count = minOf(size, data.size - position.toInt())
        data.copyInto(buffer, offset, position.toInt(), position.toInt() + count)
        return count
    }

    override fun close() = Unit
}

private const val TIMEOUT_US = 10_000L
private const val MAX_IDLE = 1000
