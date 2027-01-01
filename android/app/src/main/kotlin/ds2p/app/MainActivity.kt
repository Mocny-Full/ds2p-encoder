package ds2p.app

import android.Manifest
import android.os.Bundle
import android.text.format.DateUtils
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.activity.viewModels
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import ds2p.core.AirSender
import ds2p.core.FileKind
import ds2p.core.PhotoSound
import ds2p.core.Speed

class MainActivity : ComponentActivity() {
    // The default factory keeps the first application forever, which breaks tests, as each has its own.
    private val model: MainViewModel by viewModels { viewModelFactory { initializer { MainViewModel(application) } } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Secrets must not show up in the overview of recent apps.
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        enableEdgeToEdge()
        // Android repeats the intent when it recreates the screen.
        if (savedInstanceState == null) intent.sharedFile()?.let(model::receive)
        setContent {
            Ds2pTheme {
                Surface(Modifier.fillMaxSize()) { App(model) }
            }
        }
    }
}

@Composable
private fun App(model: MainViewModel) {
    Column(Modifier.safeDrawingPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
        val scroll = remember(model.tab) { ScrollState(0) }
        Column(
            Modifier.weight(1f).widthIn(max = 600.dp).fillMaxWidth().verticalScroll(scroll).padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            if (model.received != null) Received(model) else when (model.tab) {
                0 -> ConvertTab(model)
                1 -> HideTab(model)
                2 -> RevealTab(model)
                else -> LiveTab(model)
            }
            Outcome(model)
        }
        // The outcome is at the end, often below the edge of the screen.
        LaunchedEffect(model.result, model.preview != null, model.message, model.revealedText) {
            if (model.result == null && model.message == null && model.revealedText == null) return@LaunchedEffect
            repeat(2) { withFrameNanos {} } // until its height is known
            scroll.animateScrollTo(scroll.maxValue)
        }
        // The keyboard needs the room.
        if (model.received == null && WindowInsets.ime.getBottom(LocalDensity.current) == 0) Navigation(model)
    }
}

@Composable
private fun Navigation(model: MainViewModel) {
    HorizontalDivider()
    NavigationBar(containerColor = MaterialTheme.colorScheme.background, windowInsets = WindowInsets(0)) {
        listOf(
            R.string.tab_convert to R.drawable.ic_convert,
            R.string.tab_hide to R.drawable.ic_hide,
            R.string.tab_reveal to R.drawable.ic_reveal,
            R.string.tab_live to R.drawable.ic_live,
        ).forEachIndexed { index, (title, icon) ->
            NavigationBarItem(
                model.tab == index, { model.selectTab(index) }, { Icon(painterResource(icon), null) },
                enabled = model.tab == index || (!model.busy && !model.listening), label = { Text(stringResource(title)) },
            )
        }
    }
}

/** Asks what to do with a file that another app has shared. */
@Composable
private fun Received(model: MainViewModel) {
    Headline(R.string.received)
    Group {
        ActionRow(R.drawable.ic_convert, R.string.received_convert, !model.busy) { model.useReceived(0, model::openSource) }
        ActionRow(R.drawable.ic_hide, R.string.received_cover, !model.busy) { model.useReceived(1, model::openCover) }
        ActionRow(R.drawable.ic_file, R.string.received_secret, !model.busy) { model.useReceived(1, model::openSecret) }
        ActionRow(R.drawable.ic_reveal, R.string.received_reveal, !model.busy) { model.useReceived(2, model::openCarrier) }
        ActionRow(R.drawable.ic_sound, R.string.received_send, !model.busy) { model.useReceived(3, model::openOutgoing) }
    }
    TextButton(model::dropReceived, Modifier.fillMaxWidth()) { Text(stringResource(R.string.received_drop)) }
}

/** How a sound made from a photo can become a photo again. */
private enum class Way(val title: Int, val more: Int) {
    COPY(R.string.way_copy, R.string.way_copy_more),
    DIRECT(R.string.way_direct, R.string.way_direct_more), // only for JPEG and PNG
    NONE(R.string.way_none, R.string.way_none_more),
}

@Composable
private fun ConvertTab(model: MainViewModel) {
    val source = model.source
    val kind = model.kind
    val (description, action) = when (kind) {
        FileKind.SOUND -> R.string.kind_sound to R.string.make_picture
        FileKind.SOUND_WITH_PHOTO -> R.string.kind_sound_with_photo to R.string.restore_photo
        FileKind.DIRECT_SOUND -> R.string.kind_direct_sound to R.string.rebuild_picture
        FileKind.SOUND_PICTURE -> R.string.kind_sound_picture to R.string.restore_sound
        FileKind.PHOTO -> R.string.kind_photo to R.string.make_sound
        FileKind.OTHER -> R.string.kind_other to null
    }
    if (source == null) Headline(R.string.convert_title)
    FileSlot(R.string.choose_source, source, model, stringResource(if (source == null) R.string.convert_formats else description), model::openSource)
    if (source == null) return

    var chosen by rememberSaveable { mutableStateOf(Way.COPY) }
    var mono by rememberSaveable { mutableStateOf(false) }
    var flac by rememberSaveable { mutableStateOf(false) }
    var rateText by rememberSaveable { mutableStateOf(PhotoSound.DEFAULT_RATE.toString()) }
    val rate = rateText.toIntOrNull()
    val ways = if (model.isPicture) Way.entries else Way.entries - Way.DIRECT
    val way = if (chosen in ways) chosen else Way.COPY
    if (kind == FileKind.PHOTO) {
        Group(R.string.turn_back) {
            for (one in ways) Choice(stringResource(one.title), stringResource(one.more), one == way) { chosen = one }
        }
        val summary = listOf(
            stringResource(if (mono) R.string.mono else R.string.stereo),
            stringResource(if (flac) R.string.flac else R.string.wav),
            stringResource(R.string.rate_line, rateText),
        ).joinToString(" · ")
        Options(summary, forced = rate == null) {
            Segments(listOf(R.string.stereo, R.string.mono), if (mono) 1 else 0) { mono = it == 1 }
            Note(stringResource(R.string.stereo_hint))
            Segments(listOf(R.string.wav, R.string.flac), if (flac) 1 else 0) { flac = it == 1 }
            OutlinedTextField(
                rateText, { rateText = it.filter(Char::isDigit).take(6) }, Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.rate)) }, isError = rate == null, singleLine = true, shape = Rounded,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
        }
    }
    Group {
        if (action != null) {
            MainButton(action, !model.busy && rate != null, model.result != null) {
                model.convert(rate ?: PhotoSound.DEFAULT_RATE, mono, way == Way.COPY, flac, way == Way.DIRECT)
            }
        }
        if (kind == FileKind.SOUND_WITH_PHOTO || kind == FileKind.DIRECT_SOUND) {
            TextButton(model::makePicture, Modifier.fillMaxWidth(), !model.busy) { Text(stringResource(R.string.store_sound)) }
        }
    }
}

/** Settings that are rarely needed: only a [summary] until the user opens them. */
@Composable
private fun Options(summary: String, forced: Boolean, content: @Composable () -> Unit) {
    var opened by rememberSaveable { mutableStateOf(false) }
    val open = opened || forced
    Group {
        Row(
            Modifier.fillMaxWidth().clip(Rounded).clickable(role = Role.Button) { opened = !open }.padding(vertical = 8.dp),
            Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.options), style = MaterialTheme.typography.titleSmall)
                Note(summary)
            }
            Icon(painterResource(R.drawable.ic_more), null, Modifier.rotate(if (open) 180f else 0f))
        }
        if (open) content()
    }
}

@Composable
private fun HideTab(model: MainViewModel) {
    var useText by rememberSaveable { mutableStateOf(true) }
    var secretText by remember { mutableStateOf("") }
    // Empty means as few as possible.
    var chosenBits by remember(model.cover) { mutableStateOf(emptySet<Int>()) }
    // Not saveable: a password must not be written to disk.
    var password by remember { mutableStateOf("") }
    var repeated by remember { mutableStateOf("") }

    if (model.cover == null) Headline(R.string.hide_title)
    Group(R.string.cover.takeIf { model.cover != null }) { FileSlot(R.string.choose_cover, model.cover, model, onPick = model::openCover) }
    if (model.cover == null && model.secret == null) return

    if (model.queue.isNotEmpty()) {
        Group(R.string.queue) {
            for (queued in model.queue) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    val name = queued.item.name.ifEmpty { stringResource(R.string.secret_text) }
                    Text(stringResource(R.string.queued, name, queued.bits.sorted().joinToString(), model.size(queued.size)), Modifier.weight(1f))
                    IconButton({ model.drop(queued) }, enabled = !model.busy) {
                        Icon(painterResource(R.drawable.ic_close), stringResource(R.string.remove))
                    }
                }
            }
        }
    }

    Group {
        Segments(listOf(R.string.secret_text, R.string.secret_file), if (useText) 0 else 1) { useText = it == 0 }
        if (useText) {
            OutlinedTextField(
                secretText, { secretText = it }, Modifier.fillMaxWidth(), minLines = 3, shape = Rounded,
                label = { Text(stringResource(R.string.message)) },
            )
        } else {
            FileSlot(R.string.choose_secret, model.secret, model, onPick = model::openSecret)
        }
    }
    // The file can also come from another app.
    LaunchedEffect(model.secret) { if (model.secret != null) useText = false }

    // Text is short, so its compression does not matter for this estimate.
    val needed = if (useText) secretText.toByteArray().size + 2 else model.secretSize
    val ready = if (useText) secretText.isNotEmpty() else model.secret != null
    val total = needed?.let { if (password.isEmpty()) it else it + PASSWORD_BYTES }
    val free = model.freeBits.sorted()
    val room = { count: Int -> model.space[count] ?: 0 }
    val bits = (chosenBits intersect free.toSet()).ifEmpty {
        free.take(free.indices.map { it + 1 }.firstOrNull { total == null || room(it) >= total } ?: free.size).toSet()
    }
    val fits = bits.isNotEmpty() && total != null && total <= room(bits.size)
    if (model.cover != null) {
        Group {
            Row(Modifier.height(IntrinsicSize.Min), Arrangement.spacedBy(8.dp)) {
                for (bit in 1..3) {
                    BitCell(bit, bit in bits, bit in free, Modifier.weight(1f).fillMaxHeight()) { chosenBits = if (it) bits + bit else bits - bit }
                }
            }
            val space = model.size(room(bits.size))
            if (free.isEmpty()) {
                Note(stringResource(R.string.no_free_bits))
            } else if (!ready || total == null) {
                Note(stringResource(R.string.space_free, space))
            } else {
                val color = if (fits) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.error
                LinearProgressIndicator({ minOf(1f, total.toFloat() / maxOf(1, room(bits.size))) }, Modifier.fillMaxWidth(), color, drawStopIndicator = {})
                if (fits) Note(stringResource(R.string.space_line, model.size(total), space))
                else Note(stringResource(R.string.too_small, model.size(total), space), color = color)
            }
        }
    }

    val same = password == repeated
    Group {
        PasswordField(R.string.password_optional, password) { password = it }
        if (password.isNotEmpty()) {
            val wrong = !same && repeated.isNotEmpty()
            PasswordField(R.string.password_repeat, repeated, wrong) { repeated = it }
            if (wrong) Note(stringResource(R.string.password_different), color = MaterialTheme.colorScheme.error)
            else Note(stringResource(R.string.password_warning))
        }
    }
    val complete = !model.busy && model.cover != null && ready && fits && (password.isEmpty() || same)
    Group {
        MainButton(R.string.hide, complete || (!model.busy && !ready && model.queue.isNotEmpty()), model.result != null) {
            model.hide(if (ready) secretText.takeIf { useText } else "", bits, password)
        }
        if (complete && free.size > bits.size) {
            TextButton({
                model.enqueue(secretText.takeIf { useText }, bits, password, total ?: 0)
                secretText = ""
                password = ""
                repeated = ""
                chosenBits = emptySet()
            }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.add_secret)) }
        }
    }
}

@Composable
private fun RevealTab(model: MainViewModel) {
    var password by remember(model.carrier, model.layer) { mutableStateOf("") }
    if (model.carrier == null) Headline(R.string.reveal_title)
    FileSlot(R.string.choose_carrier, model.carrier, model, onPick = model::openCarrier)
    if (model.carrier == null) return
    if (model.layers.size > 1) {
        Group(R.string.choose_layer) {
            for (layer in model.layers) {
                val size = model.size(layer.size)
                val more = if (layer.encrypted) stringResource(R.string.layer_encrypted, size) else size
                Choice(stringResource(R.string.layer, layer.bits.joinToString()), more, layer == model.layer) { model.choose(layer) }
            }
        }
    }
    if (model.passwordNeeded) PasswordField(R.string.password, password) { password = it }
    if (model.layer != null) {
        MainButton(R.string.reveal, !model.busy && (!model.passwordNeeded || password.isNotEmpty()), model.result != null) { model.reveal(password) }
    }
}

/** Sends and receives files as sound. */
@Composable
private fun LiveTab(model: MainViewModel) {
    // Android gives no sound from the microphone to apps in the background.
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { if (model.listening) model.stopListening() else model.stopLive() }
    val view = LocalView.current
    val active = model.listening || model.sent != null
    DisposableEffect(active) {
        view.keepScreenOn = active
        onDispose { view.keepScreenOn = false }
    }
    var mode by rememberSaveable { mutableIntStateOf(0) }
    // The file can also come from another app.
    LaunchedEffect(model.outgoing) { if (model.outgoing != null) mode = 1 }
    Segments(listOf(R.string.mode_listen, R.string.mode_send), mode, enabled = !active && !model.busy) { mode = it }
    if (mode == 0) Listening(model) else Sending(model)
}

@Composable
private fun Listening(model: MainViewModel) {
    val context = LocalContext.current
    val permission = rememberLauncherForActivityResult(RequestPermission()) { if (it) model.listen() else model.denyMicrophone() }
    // The result has a picture of its own.
    if (model.listening || model.result == null) {
        Box(
            Modifier.fillMaxWidth().aspectRatio(VIEW_RATIO).clip(Rounded).background(MaterialTheme.colorScheme.surfaceContainerHigh),
            Alignment.Center,
        ) {
            // The picture of a file that is arriving says more than its sound.
            val picture = model.emerging ?: model.heard
            if (picture == null) {
                Icon(painterResource(R.drawable.ic_live), null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.outline)
            } else {
                val description = if (model.emerging != null) R.string.emerging else R.string.heard
                Image(picture.asImageBitmap(), stringResource(description), Modifier.fillMaxSize(), filterQuality = FilterQuality.Low)
            }
        }
    }
    if (model.listening) {
        Group {
            LinearProgressIndicator({ model.loudness }, Modifier.fillMaxWidth(), MaterialTheme.colorScheme.secondary, drawStopIndicator = {})
            val progress = model.arriving
            if (progress == null) {
                Note(stringResource(R.string.waiting))
            } else {
                LinearProgressIndicator({ progress.received.toFloat() / progress.needed }, Modifier.fillMaxWidth(), drawStopIndicator = {})
                Note(stringResource(R.string.arriving, progress.received, progress.needed))
            }
        }
        MainButton(R.string.stop, onClick = model::stopListening)
    } else {
        if (model.result == null) Note(stringResource(R.string.live_listen_hint))
        MainButton(R.string.listen, !model.busy, model.result != null) {
            if (context.mayRecord) model.listen() else permission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
}

@Composable
private fun Sending(model: MainViewModel) {
    var small by rememberSaveable { mutableStateOf(false) }
    var speed by rememberSaveable { mutableStateOf(Speed.FAST) }
    val sent = model.sent
    if (sent == null) FileSlot(R.string.choose_outgoing, model.outgoing?.file, model, onPick = model::openOutgoing)
    val whole = model.outgoing ?: return
    val file = model.smaller?.takeIf { small } ?: whole
    if (sent == null) {
        model.smaller?.let { SwitchRow(R.string.shrink, R.string.shrink_more, small) { on -> small = on } }
        Group {
            for ((choice, title, more) in listOf(
                Triple(Speed.FAST, R.string.speed_fast, R.string.speed_time),
                Triple(Speed.ROBUST, R.string.speed_robust, R.string.speed_time_robust),
            )) {
                val time = DateUtils.formatElapsedTime(AirSender.seconds(file.packets, choice))
                Choice(stringResource(title), stringResource(more, time), speed == choice) { speed = choice }
            }
        }
        if (AirSender.seconds(file.packets, speed) > 600) Note(stringResource(R.string.long_time))
        Note(stringResource(R.string.send_hint))
        MainButton(R.string.send, !model.busy) { model.send(small, speed) }
    } else {
        Text(file.file.name, style = MaterialTheme.typography.titleMedium)
        Group {
            LinearProgressIndicator({ minOf(1f, sent.toFloat() / file.packets) }, Modifier.fillMaxWidth(), drawStopIndicator = {})
            Note(if (sent < file.packets) stringResource(R.string.sending, sent, file.packets) else stringResource(R.string.sending_recovery))
        }
        MainButton(R.string.stop, onClick = model::stopLive)
    }
}

/** Progress, messages and results, the same on every tab. */
@Composable
private fun Outcome(model: MainViewModel) {
    if (model.busy) {
        Group {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Note(stringResource(R.string.working))
        }
    }
    if (model.message == null && model.result == null && model.revealedText == null) return
    Column(
        Modifier.fillMaxWidth().clip(Rounded).background(MaterialTheme.colorScheme.surfaceContainer).padding(16.dp),
        Arrangement.spacedBy(16.dp),
    ) {
        if (model.forms.isNotEmpty()) {
            Segments(listOf(R.string.form_picture, R.string.form_sound), model.forms.indexOf(model.result)) { model.showForm(model.forms[it]) }
        }
        model.revealedText?.let {
            Group {
                Note(stringResource(R.string.revealed_text))
                SelectionContainer { Text(it) }
            }
        }
        model.result?.let { ResultView(model, it) }
        if (model.result == null) model.message?.let { Text(it) }
    }
}

@Composable
private fun ResultView(model: MainViewModel, result: Result) {
    val launcher = rememberLauncherForActivityResult(SaveDocument()) { it?.let(model::save) }
    val context = LocalContext.current
    when (val preview = model.preview) {
        is ResultPreview.Image -> Image(
            preview.bitmap.asImageBitmap(), stringResource(R.string.preview),
            Modifier.fillMaxWidth().aspectRatio(maxOf(1f, preview.bitmap.width.toFloat() / preview.bitmap.height)),
            filterQuality = FilterQuality.Low,
        )
        is ResultPreview.Sound -> Player(preview.player)
        null -> Unit
    }
    Column {
        Text(result.name, style = MaterialTheme.typography.titleMedium)
        Note(model.size(result.data.size))
    }
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.weight(1f)) { MainButton(R.string.save, !model.busy) { launcher.launch(result.name) } }
        OutlinedButton({ model.share(context::startActivity) }, Modifier.weight(1f).heightIn(min = 52.dp), !model.busy, Rounded) {
            Text(stringResource(R.string.share))
        }
    }
    model.message?.let { Note(it) }
    if (result.exact) Note(stringResource(R.string.share_hint))
}

private const val PASSWORD_BYTES = 45

/** Of the pictures of SoundView. */
private const val VIEW_RATIO = 512f / 320
