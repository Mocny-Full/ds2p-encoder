package ds2p.app

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.text.format.Formatter
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import ds2p.core.AirReceiver
import ds2p.core.AirSender
import ds2p.core.DirectSound
import ds2p.core.Ds2pException
import ds2p.core.FileKind
import ds2p.core.PhotoSound
import ds2p.core.SoundPicture
import ds2p.core.SoundView
import ds2p.core.Sounds
import ds2p.core.Speed
import ds2p.core.Steganography
import java.io.IOException
import java.text.NumberFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A finished file that waits to be saved or shared. If it is [exact], any change by another app destroys what is in it. */
class Result(val name: String, val data: ByteArray, val exact: Boolean = false)

/** A secret that waits to be hidden together with others, on [bits] of its own. */
class Queued(val item: Steganography.Item, val bits: Set<Int>, val size: Int)

/** A file to be sent as sound; [packets] is how many that takes at least. */
class Outgoing(val file: PickedFile, val packets: Int)

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val steganography = Steganography(::decodePicture, ::decodeSound)

    var tab by mutableIntStateOf(0)
        private set
    var busy by mutableStateOf(false)
        private set
    var message by mutableStateOf<String?>(null)
        private set
    var result by mutableStateOf<Result?>(null)
        private set
    var preview by mutableStateOf<ResultPreview?>(null)
        private set

    /** The same recording as a picture and as a sound; one of them is the [result]. */
    var forms by mutableStateOf<List<Result>>(emptyList())
        private set

    /** A file from another app, until the user has chosen what to do with it. */
    var received by mutableStateOf<Uri?>(null)
        private set

    init {
        viewModelScope.launch(Dispatchers.IO) { application.deleteOldShared() }
    }

    // Convert
    var source by mutableStateOf<PickedFile?>(null)
        private set
    var kind by mutableStateOf(FileKind.OTHER)
        private set

    /** JPEG and PNG can become sound in two ways, DNG only in one. */
    val isPicture get() = source?.let { DirectSound.isPicture(it.data) } == true

    // Hide
    var cover by mutableStateOf<PickedFile?>(null)
        private set
    /** The space for each number of bits. */
    var space by mutableStateOf<Map<Int, Int>>(emptyMap())
        private set

    /** What the cover holds already. */
    var held by mutableStateOf<List<Steganography.Layer>>(emptyList())
        private set
    var queue by mutableStateOf<List<Queued>>(emptyList())
        private set
    val freeBits get() = (1..3).toSet() - held.flatMap { it.bits }.toSet() - queue.flatMap { it.bits }.toSet()
    var secret by mutableStateOf<PickedFile?>(null)
        private set
    var secretSize by mutableStateOf<Int?>(null)
        private set

    // Reveal
    var carrier by mutableStateOf<PickedFile?>(null)
        private set
    var layers by mutableStateOf<List<Steganography.Layer>>(emptyList())
        private set

    /** The one of the [layers] to reveal. */
    var layer by mutableStateOf<Steganography.Layer?>(null)
        private set
    val passwordNeeded get() = layer?.encrypted == true
    var revealedText by mutableStateOf<String?>(null)
        private set

    // Live
    private var live: Job? = null
    var listening by mutableStateOf(false)
        private set
    var loudness by mutableFloatStateOf(0f)
        private set

    /** Of the file that is being received, or null before its first packet. */
    var arriving by mutableStateOf<AirReceiver.Progress?>(null)
        private set
    /** The sound of the microphone as a picture. */
    var heard by mutableStateOf<Bitmap?>(null)
        private set

    /** The sound of the microphone since [listen], at most the last [LONGEST_RECORDING] samples. */
    private var recording = ArrayDeque<ShortArray>()

    /** The picture that is being received, as far as it has arrived. */
    var emerging by mutableStateOf<Bitmap?>(null)
        private set
    var outgoing by mutableStateOf<Outgoing?>(null)
        private set

    /** The same as a small JPEG, if it is a picture. */
    var smaller by mutableStateOf<Outgoing?>(null)
        private set

    /** The number of packets sent so far, or null if nothing is being sent. */
    var sent by mutableStateOf<Int?>(null)
        private set

    private fun text(@StringRes id: Int, vararg values: Any) = getApplication<Application>().getString(id, *values)

    fun size(bytes: Int): String = Formatter.formatShortFileSize(getApplication(), bytes.toLong())

    private fun clearOutcome() {
        message = null
        result = null
        forms = emptyList()
        revealedText = null
        clearPreview()
    }

    private fun clearPreview() {
        (preview as? ResultPreview.Sound)?.player?.release()
        preview = null
    }

    /** Shows another one of the [forms]. */
    fun showForm(form: Result) {
        if (busy || form === result) return
        clearPreview()
        finish(form)
    }

    override fun onCleared() = clearOutcome()

    /** Does one live job at a time; a new one waits until the last has let go of the sound hardware. */
    private fun startLive(work: suspend () -> Unit, @StringRes error: Int, end: () -> Unit) {
        val last = live
        clearOutcome()
        live = viewModelScope.launch {
            last?.cancelAndJoin()
            try {
                work()
            } catch (_: IOException) {
                message = text(error)
            } catch (_: OutOfMemoryError) {
                message = text(R.string.error_memory)
            } finally {
                end()
            }
        }
    }

    fun stopLive() {
        live?.cancel()
    }

    /** Receives one file through the microphone. */
    fun listen() {
        if (busy) return
        val receiver = AirReceiver()
        val view = SoundView()
        var seen = 0 // how much of a file was shown last
        var drawn = 0L
        val recorded = ArrayDeque<ShortArray>()
        var length = 0
        startLive({
            listening = true
            recording = recorded
            var file: AirReceiver.File? = null
            getApplication<Application>().listen { samples, count ->
                file = receiver.add(samples, count).firstOrNull()
                val level = loudness(samples, count)
                val progress = receiver.progress
                view.add(samples, count)
                recorded += samples.copyOf(count)
                length += count
                while (length > LONGEST_RECORDING) length -= recorded.removeFirst().size
                val now = System.nanoTime() / 1_000_000
                val bitmap = if (now - drawn >= 200) bitmap(view.picture()).also { drawn = now } else null
                var part: Bitmap? = null
                if (progress != null && file == null && progress.received != seen) {
                    seen = progress.received
                    part = receiver.beginning()?.let(::decodeBeginning)
                }
                withContext(Dispatchers.Main) {
                    loudness = level
                    arriving = progress
                    if (bitmap != null) heard = bitmap
                    if (part != null) emerging = part
                }
                file == null
            }
            file?.let {
                val name = Steganography.Secret(it.data, it.name).safeName ?: text(R.string.unnamed)
                message = text(R.string.arrived)
                finish(Result(name, it.data))
            }
        }, R.string.error_microphone) {
            listening = false
            loudness = 0f
            arriving = null
            heard = null
            emerging = null
        }
    }

    /** Stops to listen and makes a picture of the recording, which turns back into exactly the same sound. */
    fun stopListening() {
        val last = live
        val recorded = recording
        viewModelScope.launch {
            last?.cancelAndJoin() // it must not add anything any more
            recording = ArrayDeque()
            if (recorded.isEmpty() || result != null) return@launch // a file has just arrived
            run({
                val bytes = ByteArray(recorded.sumOf { it.size } * 2)
                var at = 0
                while (recorded.isNotEmpty()) for (sample in recorded.removeFirst()) {
                    bytes[at++] = sample.toByte()
                    bytes[at++] = (sample.toInt() shr 8).toByte()
                }
                val picture = SoundPicture.encode(Sounds.wav16(bytes, 1, AirSender.RATE))
                // The sound is taken from the picture, not from the recording.
                val name = text(R.string.recording)
                listOf(Result("$name.dng", picture, exact = true), Result("$name.wav", SoundPicture.decode(picture), exact = true))
            }) {
                forms = it
                message = text(R.string.recorded)
                finish(it[0])
            }
        }
    }

    private fun decodeBeginning(data: ByteArray): Bitmap? = try {
        if (Sounds.isSound(data)) null else decodeSmall(data, partial = true)
    } catch (_: Ds2pException) {
        null
    }

    fun denyMicrophone() {
        clearOutcome()
        message = text(R.string.microphone_denied)
    }

    fun openOutgoing(uri: Uri) {
        stopLive()
        outgoing = null
        smaller = null
        fun prepare(file: PickedFile) = Outgoing(file, AirSender(file.data, file.name, Speed.FAST).packets)
        run({ read(uri).let { prepare(it) to shrink(it)?.let(::prepare) } }) { (file, small) ->
            outgoing = file
            smaller = small
        }
    }

    /** Sends the file as sound until [stopLive]. */
    fun send(small: Boolean, speed: Speed) {
        if (busy) return
        val file = (if (small) smaller else outgoing)?.file ?: return
        startLive({
            sent = 0
            val sender = withContext(Dispatchers.Default) { AirSender(file.data, file.name, speed) }
            var count = 0
            getApplication<Application>().send {
                val done = count++
                withContext(Dispatchers.Main) { sent = done }
                sender.next()
            }
        }, R.string.error_loudspeaker) { sent = null }
    }

    /** Shows a new result at once, and its preview when that is ready. */
    private fun finish(file: Result) {
        result = file
        viewModelScope.launch {
            val found = withContext(Dispatchers.Default) { getApplication<Application>().previewOf(file.data) }
            if (result === file) preview = found else (found as? ResultPreview.Sound)?.player?.release()
        }
    }

    /** Runs [work] in the background, one job at a time, and shows what goes wrong. */
    private fun <T> run(work: () -> T, keepResult: Boolean = false, done: (T) -> Unit) {
        if (busy) return
        busy = true
        if (keepResult) message = null else clearOutcome()
        viewModelScope.launch {
            try {
                done(withContext(Dispatchers.Default) { work() })
            } catch (e: Ds2pException) {
                message = e.message
            } catch (_: OutOfMemoryError) {
                message = text(R.string.error_memory)
            } finally {
                busy = false
            }
        }
    }

    private fun read(uri: Uri): PickedFile = try {
        getApplication<Application>().readFile(uri)
    } catch (e: IOException) {
        throw Ds2pException(text(R.string.error_read), e)
    } catch (e: SecurityException) {
        throw Ds2pException(text(R.string.error_read), e)
    }

    /** Files are large, so only those of the current tab stay in memory. */
    fun selectTab(index: Int) {
        if (busy || index == tab) return
        tab = index
        stopLive()
        clearOutcome()
        outgoing = null
        smaller = null
        source = null
        cover = null
        secret = null
        secretSize = null
        queue = emptyList()
        carrier = null
        layers = emptyList()
        layer = null
        space = emptyMap()
        held = emptyList()
    }

    fun receive(uri: Uri) {
        received = uri
    }

    /** Opens the received file on a tab with [open], or drops it. */
    fun useReceived(index: Int, open: (Uri) -> Unit) {
        val uri = received ?: return
        if (busy) return
        received = null
        selectTab(index)
        open(uri)
    }

    fun dropReceived() {
        received = null
    }

    fun openSource(uri: Uri) {
        source = null
        run({ read(uri).let { it to FileKind.of(it.data) } }) { (file, found) ->
            source = file
            kind = found
        }
    }

    fun convert(rate: Int, mono: Boolean, keepPhoto: Boolean, flac: Boolean, direct: Boolean) {
        val file = source ?: return
        val action = kind
        run({
            when (action) {
                FileKind.SOUND -> Result("${file.stem}.dng", picture(file), exact = true)
                FileKind.SOUND_WITH_PHOTO -> PhotoSound.restore(file.data).let { Result(file.stem + PhotoSound.suffix(it), it) }
                FileKind.SOUND_PICTURE -> Sounds.restore(SoundPicture.decode(file.data)).let { Result(file.stem + it.suffix, it.data) }
                FileKind.DIRECT_SOUND -> Result("${file.stem}.png", DirectSound.toPicture(file.data), exact = true)
                FileKind.PHOTO -> if (direct && isPicture) Result(
                    file.stem + if (flac) ".flac" else ".wav",
                    DirectSound.fromPicture(file.data, rate, flac, mono, ::decodePicture),
                    exact = true,
                ) else Result(
                    file.stem + if (flac) ".flac" else ".wav",
                    PhotoSound.sonify(file.data, rate, keepPhoto, mono, flac, ::decodePicture),
                    exact = keepPhoto,
                )
                FileKind.OTHER -> throw Ds2pException(text(R.string.kind_other))
            }
        }, done = ::finish)
    }

    private fun picture(file: PickedFile) = SoundPicture.encode(Sounds.toWav(file.data, ::decodeSound))

    /** For sounds made from a photo, which can also become a picture like any other sound. */
    fun makePicture() {
        val file = source ?: return
        run({ Result("${file.stem}-sound.dng", picture(file), exact = true) }, done = ::finish)
    }

    fun openCover(uri: Uri) {
        cover = null
        space = emptyMap()
        held = emptyList()
        queue = emptyList() // the bits were chosen for the old cover
        run({ read(uri).let { it to steganography.inspect(it.data) } }) { (file, found) ->
            cover = file
            space = found.space
            held = found.layers
        }
    }

    fun openSecret(uri: Uri) {
        secret = null
        secretSize = null
        run({ read(uri).let { it to steganography.neededSpace(it.data, it.name, encrypted = false) } }) { (file, size) ->
            secret = file
            secretSize = size
        }
    }

    private fun item(text: String?, bits: Set<Int>?, password: String): Steganography.Item? {
        val data = text?.toByteArray() ?: secret?.data ?: return null
        return Steganography.Item(data, if (text != null) "" else secret!!.name, bits, password.ifEmpty { null })
    }

    /** Keeps the current secret, which takes up [size] bytes, to be hidden together with the next one. */
    fun enqueue(text: String?, bits: Set<Int>, password: String, size: Int) {
        if (busy) return
        queue += Queued(item(text, bits, password) ?: return, bits, size)
        secret = null
        secretSize = null
    }

    fun drop(queued: Queued) {
        if (!busy) queue -= queued
    }

    /** Hides the queue and the current secret, which is optional if there is a queue. */
    fun hide(text: String?, bits: Set<Int>?, password: String) {
        val into = cover ?: return
        val items = queue.map { it.item } + listOfNotNull(if (text == "") null else item(text, bits, password))
        if (items.isEmpty()) return
        run({ steganography.hide(into.data, items) }) { hidden ->
            val share = NumberFormat.getPercentInstance().apply { maximumFractionDigits = 1 }
            message = hidden.joinToString("\n") {
                text(R.string.hidden, size(it.used), it.bits.joinToString(), share.format(it.used.toDouble() / it.space))
            }
            finish(Result("${into.stem}-hidden${hidden[0].suffix}", hidden[0].data, exact = true))
        }
    }

    fun openCarrier(uri: Uri) {
        carrier = null
        layers = emptyList()
        layer = null
        run({ read(uri).let { it to steganography.find(it.data) } }) { (file, found) ->
            carrier = file
            layers = found
            layer = found.firstOrNull()
            if (found.isEmpty()) message = text(R.string.nothing_hidden)
        }
    }

    fun choose(found: Steganography.Layer) {
        if (busy || found == layer) return
        clearOutcome()
        layer = found
    }

    fun reveal(password: String) {
        val file = carrier ?: return
        val chosen = layer
        if (chosen?.encrypted == true && password.isEmpty()) {
            message = text(R.string.password_needed)
            return
        }
        run({ steganography.reveal(file.data, password.ifEmpty { null }, chosen?.bits) }) {
            if (it.name.isEmpty()) {
                revealedText = String(it.data)
            } else {
                val name = it.safeName ?: text(R.string.unnamed)
                message = text(R.string.revealed_file, name, size(it.data.size))
                finish(Result(name, it.data))
            }
        }
    }

    fun save(uri: Uri) {
        val file = result ?: return
        run({
            try {
                getApplication<Application>().writeFile(uri, file.data)
            } catch (e: IOException) {
                throw Ds2pException(text(R.string.error_write), e)
            } catch (e: SecurityException) {
                throw Ds2pException(text(R.string.error_write), e)
            }
        }, keepResult = true) { message = text(R.string.saved) }
    }

    /** Prepares the result for other apps; [open] gets the intent that lets the user choose one. */
    fun share(open: (Intent) -> Unit) {
        val file = result ?: return
        run({
            try {
                getApplication<Application>().shareIntent(file)
            } catch (e: IOException) {
                throw Ds2pException(text(R.string.error_share), e)
            }
        }, keepResult = true, done = open)
    }
}

/** Ten minutes, or less if this phone has too little memory to make the picture, which takes 16 bytes per sample. */
private val LONGEST_RECORDING = minOf(600L * AirSender.RATE, Runtime.getRuntime().maxMemory() / 20).toInt()
