package ds2p.app

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.text.format.Formatter
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import ds2p.core.DirectSound
import ds2p.core.Ds2pException
import ds2p.core.FileKind
import ds2p.core.PasswordException
import ds2p.core.PhotoSound
import ds2p.core.SoundPicture
import ds2p.core.Sounds
import ds2p.core.Steganography
import java.io.IOException
import java.text.NumberFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A finished file that waits to be saved or shared. If it is [exact], any change by another app destroys what is in it. */
class Result(val name: String, val data: ByteArray, val exact: Boolean = false)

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
    var space by mutableStateOf<Map<Int, Int>>(emptyMap())
        private set
    var secret by mutableStateOf<PickedFile?>(null)
        private set
    var secretSize by mutableStateOf<Int?>(null)
        private set

    // Reveal
    var carrier by mutableStateOf<PickedFile?>(null)
        private set
    var passwordNeeded by mutableStateOf(false)
        private set
    var revealedText by mutableStateOf<String?>(null)
        private set

    private fun text(@StringRes id: Int, vararg values: Any) = getApplication<Application>().getString(id, *values)

    fun size(bytes: Int): String = Formatter.formatShortFileSize(getApplication(), bytes.toLong())

    private fun clearOutcome() {
        message = null
        result = null
        revealedText = null
        (preview as? ResultPreview.Sound)?.player?.release()
        preview = null
    }

    override fun onCleared() = clearOutcome()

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
            } catch (e: PasswordException) {
                message = if (passwordNeeded) e.message else text(R.string.password_needed)
                passwordNeeded = true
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
        clearOutcome()
        source = null
        cover = null
        secret = null
        secretSize = null
        carrier = null
        passwordNeeded = false
        space = emptyMap()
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
        run({ read(uri).let { it to steganography.space(it.data) } }) { (file, found) ->
            cover = file
            space = found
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

    fun hide(text: String?, bits: Int?, password: String) {
        val into = cover ?: return
        val file = secret
        val data = text?.toByteArray() ?: file?.data ?: return
        val name = if (text != null) "" else file!!.name
        run({ steganography.hide(into.data, data, name, bits, password.ifEmpty { null }) }) {
            val share = NumberFormat.getPercentInstance().apply { maximumFractionDigits = 1 }
            message = text(R.string.hidden, size(it.used), it.bits, share.format(it.used.toDouble() / it.space))
            finish(Result("${into.stem}-hidden${it.suffix}", it.data, exact = true))
        }
    }

    fun openCarrier(uri: Uri) {
        carrier = null
        passwordNeeded = false
        run({ read(uri) }) { carrier = it }
    }

    fun reveal(password: String) {
        val file = carrier ?: return
        run({ steganography.reveal(file.data, password.ifEmpty { null }) }) {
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
