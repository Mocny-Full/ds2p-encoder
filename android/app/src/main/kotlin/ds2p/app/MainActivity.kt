package ds2p.app

import android.Manifest
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.text.format.DateUtils
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.activity.viewModels
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import ds2p.core.AirSender
import ds2p.core.FileKind
import ds2p.core.PhotoSound
import ds2p.core.Speed
import kotlinx.coroutines.delay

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
            MaterialTheme(if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) { App(model) }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class) // PrimaryTabRow
@Composable
private fun App(model: MainViewModel) {
    Column(Modifier.safeDrawingPadding().imePadding()) {
        PrimaryTabRow(model.tab) {
            listOf(R.string.tab_convert, R.string.tab_hide, R.string.tab_reveal, R.string.tab_live).forEachIndexed { index, title ->
                Tab(model.tab == index, { model.selectTab(index) }, enabled = !model.busy && !model.listening, text = { Text(stringResource(title)) })
            }
        }
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (model.received != null) Received(model) else when (model.tab) {
                0 -> ConvertTab(model)
                1 -> HideTab(model)
                2 -> RevealTab(model)
                else -> LiveTab(model)
            }
            Outcome(model)
        }
    }
}

/** Asks what to do with a file that another app has shared. */
@Composable
private fun Received(model: MainViewModel) {
    Text(stringResource(R.string.received))
    for ((title, index, open) in listOf<Triple<Int, Int, (Uri) -> Unit>>(
        Triple(R.string.received_convert, 0, model::openSource),
        Triple(R.string.received_cover, 1, model::openCover),
        Triple(R.string.received_secret, 1, model::openSecret),
        Triple(R.string.received_reveal, 2, model::openCarrier),
        Triple(R.string.received_send, 3, model::openOutgoing),
    )) {
        OutlinedButton({ model.useReceived(index, open) }, Modifier.fillMaxWidth(), enabled = !model.busy) { Text(stringResource(title)) }
    }
    TextButton(model::dropReceived) { Text(stringResource(R.string.received_drop)) }
}

@Composable
private fun ConvertTab(model: MainViewModel) {
    Text(stringResource(R.string.convert_intro))
    FileButton(R.string.choose_file, model.source, model, model::openSource)
    if (model.source == null) return

    var mono by rememberSaveable { mutableStateOf(false) }
    var keepPhoto by rememberSaveable { mutableStateOf(true) }
    var direct by rememberSaveable { mutableStateOf(false) }
    var flac by rememberSaveable { mutableStateOf(false) }
    var rateText by rememberSaveable { mutableStateOf(PhotoSound.DEFAULT_RATE.toString()) }
    val kind = model.kind
    val (description, action) = when (kind) {
        FileKind.SOUND -> R.string.kind_sound to R.string.make_picture
        FileKind.SOUND_WITH_PHOTO -> R.string.kind_sound_with_photo to R.string.restore_photo
        FileKind.DIRECT_SOUND -> R.string.kind_direct_sound to R.string.rebuild_picture
        FileKind.SOUND_PICTURE -> R.string.kind_sound_picture to R.string.restore_sound
        FileKind.PHOTO -> R.string.kind_photo to R.string.make_sound
        FileKind.OTHER -> R.string.kind_other to null
    }
    Text(stringResource(description))
    val rate = rateText.toIntOrNull()
    if (kind == FileKind.PHOTO) {
        if (model.isPicture) {
            Column {
                Choice(stringResource(R.string.way_copy), !direct) { direct = false }
                Choice(stringResource(R.string.way_direct), direct) { direct = true }
            }
        }
        SwitchRow(R.string.mono, mono) { mono = it }
        SwitchRow(R.string.flac, flac) { flac = it }
        if (!direct || !model.isPicture) SwitchRow(R.string.keep_photo, keepPhoto) { keepPhoto = it }
        OutlinedTextField(
            rateText, { rateText = it.filter(Char::isDigit).take(6) }, Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.rate)) }, isError = rate == null, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        )
    }
    if (action != null) {
        Button({ model.convert(rate ?: PhotoSound.DEFAULT_RATE, mono, keepPhoto, flac, direct) }, enabled = !model.busy && rate != null) {
            Text(stringResource(action))
        }
    }
    if (kind == FileKind.SOUND_WITH_PHOTO || kind == FileKind.DIRECT_SOUND) {
        OutlinedButton(model::makePicture, enabled = !model.busy) { Text(stringResource(R.string.store_sound)) }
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

    Text(stringResource(R.string.hide_intro))
    Heading(R.string.cover)
    FileButton(R.string.choose_file, model.cover, model, model::openCover)

    Heading(R.string.secret)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Choice(stringResource(R.string.secret_text), useText) { useText = true }
        Choice(stringResource(R.string.secret_file), !useText) { useText = false }
    }
    if (useText) {
        OutlinedTextField(
            secretText, { secretText = it }, Modifier.fillMaxWidth(), minLines = 3,
            label = { Text(stringResource(R.string.secret_text)) },
        )
    } else {
        FileButton(R.string.choose_file, model.secret, model, model::openSecret)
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
        Heading(R.string.space)
        for (bit in 1..3) {
            val label = stringResource(if (bit in free) R.string.bit else R.string.bit_used, bit)
            CheckRow(label, bit in bits, bit in free) { chosenBits = if (it) bits + bit else bits - bit }
        }
        if (bits.isNotEmpty()) Text(stringResource(R.string.space_chosen, model.size(room(bits.size))))
        if (ready && total != null) Text(stringResource(R.string.space_needed, model.size(total)))
        Text(stringResource(if (free.isEmpty()) R.string.no_free_bits else if (ready && !fits) R.string.too_small else R.string.mode_hint))
    }

    PasswordField(R.string.password_optional, password) { password = it }
    if (password.isNotEmpty()) {
        PasswordField(R.string.password_repeat, repeated) { repeated = it }
        val same = password == repeated
        Text(stringResource(if (same || repeated.isEmpty()) R.string.password_warning else R.string.password_different))
    }
    val complete = !model.busy && model.cover != null && ready && fits && (password.isEmpty() || password == repeated)
    OutlinedButton(
        {
            model.enqueue(secretText.takeIf { useText }, bits, password, total ?: 0)
            secretText = ""
            password = ""
            repeated = ""
            chosenBits = emptySet()
        },
        enabled = complete && free.size > bits.size,
    ) { Text(stringResource(R.string.add_secret)) }
    if (model.queue.isNotEmpty()) {
        Heading(R.string.queue)
        for (queued in model.queue) {
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(16.dp), Alignment.CenterVertically) {
                val name = queued.item.name.ifEmpty { stringResource(R.string.secret_text) }
                val line = stringResource(R.string.queued, name, queued.bits.sorted().joinToString(), model.size(queued.size))
                Text(line, Modifier.weight(1f))
                OutlinedButton({ model.drop(queued) }, enabled = !model.busy) { Text(stringResource(R.string.remove)) }
            }
        }
    }
    Button(
        { model.hide(if (ready) secretText.takeIf { useText } else "", bits, password) },
        enabled = complete || (!model.busy && !ready && model.queue.isNotEmpty()),
    ) { Text(stringResource(R.string.hide)) }
}

@Composable
private fun RevealTab(model: MainViewModel) {
    var password by remember(model.carrier, model.layer) { mutableStateOf("") }
    Text(stringResource(R.string.reveal_intro))
    FileButton(R.string.choose_file, model.carrier, model, model::openCarrier)
    if (model.layers.size > 1) {
        Heading(R.string.choose_layer)
        for (layer in model.layers) {
            val line = if (layer.encrypted) R.string.layer_encrypted else R.string.layer
            Choice(stringResource(line, layer.bits.joinToString(), model.size(layer.size)), layer == model.layer) { model.choose(layer) }
        }
    }
    if (model.passwordNeeded) PasswordField(R.string.password, password) { password = it }
    Button(
        { model.reveal(password) },
        enabled = !model.busy && model.layer != null && (!model.passwordNeeded || password.isNotEmpty()),
    ) { Text(stringResource(R.string.reveal)) }
}

/** Sends and receives files as sound. */
@Composable
private fun LiveTab(model: MainViewModel) {
    val context = LocalContext.current
    val permission = rememberLauncherForActivityResult(RequestPermission()) { if (it) model.listen() else model.denyMicrophone() }
    // Android gives no sound from the microphone to apps in the background.
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { if (model.listening) model.stopListening() else model.stopLive() }
    val view = LocalView.current
    val active = model.listening || model.sent != null
    DisposableEffect(active) {
        view.keepScreenOn = active
        onDispose { view.keepScreenOn = false }
    }
    Text(stringResource(R.string.live_intro))

    Heading(R.string.receive)
    if (model.listening) {
        LinearProgressIndicator({ model.loudness }, Modifier.fillMaxWidth())
        val progress = model.arriving
        if (progress == null) {
            Text(stringResource(R.string.waiting))
        } else {
            LinearProgressIndicator({ progress.received.toFloat() / progress.needed }, Modifier.fillMaxWidth())
            Text(stringResource(R.string.arriving, progress.received, progress.needed))
        }
        model.emerging?.let { LivePicture(it, R.string.emerging, Modifier.height(240.dp)) }
        Button(model::stopListening) { Text(stringResource(R.string.stop)) }
        model.heard?.let {
            Text(stringResource(R.string.heard))
            LivePicture(it, R.string.heard, Modifier.aspectRatio(it.width.toFloat() / it.height))
        }
    } else {
        Button(
            { if (context.mayRecord) model.listen() else permission.launch(Manifest.permission.RECORD_AUDIO) }, enabled = !model.busy,
        ) { Text(stringResource(R.string.listen)) }
    }

    Heading(R.string.send)
    var small by rememberSaveable { mutableStateOf(false) }
    var speed by rememberSaveable { mutableStateOf(Speed.FAST) }
    val sent = model.sent
    if (sent == null) FileButton(R.string.choose_file, model.outgoing?.file, model, model::openOutgoing)
    val whole = model.outgoing ?: return
    val file = model.smaller?.takeIf { small } ?: whole
    if (sent == null) {
        model.smaller?.let { SwitchRow(R.string.shrink, small) { on -> small = on } }
        for ((choice, title) in listOf(Speed.FAST to R.string.speed_fast, Speed.ROBUST to R.string.speed_robust)) {
            val time = DateUtils.formatElapsedTime(AirSender.seconds(file.packets, choice))
            Choice(stringResource(title, time), speed == choice) { speed = choice }
        }
        if (AirSender.seconds(file.packets, speed) > 600) Text(stringResource(R.string.long_time))
        Text(stringResource(R.string.send_hint))
        Button({ model.send(small, speed) }, enabled = !model.busy) { Text(stringResource(R.string.send)) }
    } else {
        LinearProgressIndicator({ minOf(1f, sent.toFloat() / file.packets) }, Modifier.fillMaxWidth())
        Text(
            if (sent < file.packets) stringResource(R.string.sending, sent, file.packets) else stringResource(R.string.sending_recovery)
        )
        Button(model::stopLive) { Text(stringResource(R.string.stop)) }
    }
}

@Composable
private fun LivePicture(bitmap: Bitmap, @StringRes description: Int, size: Modifier) = Image(
    bitmap.asImageBitmap(), stringResource(description), size.fillMaxWidth(), filterQuality = FilterQuality.Low,
)

/** Progress, messages and results, the same on every tab. */
@Composable
private fun Outcome(model: MainViewModel) {
    if (model.busy) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        Text(stringResource(R.string.working))
    }
    model.message?.let { Text(it) }
    model.revealedText?.let {
        Text(stringResource(R.string.revealed_text), style = MaterialTheme.typography.titleMedium)
        SelectionContainer { Text(it) }
    }
    if (model.forms.isNotEmpty()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            for ((form, title) in model.forms.zip(listOf(R.string.form_picture, R.string.form_sound))) {
                Choice(stringResource(title), form === model.result) { model.showForm(form) }
            }
        }
    }
    val launcher = rememberLauncherForActivityResult(SaveDocument()) { it?.let(model::save) }
    model.result?.let { result ->
        Text(stringResource(R.string.file_line, result.name, model.size(result.data.size)), style = MaterialTheme.typography.titleMedium)
        when (val preview = model.preview) {
            is ResultPreview.Image -> Image(
                preview.bitmap.asImageBitmap(), stringResource(R.string.preview), Modifier.fillMaxWidth().heightIn(max = 320.dp),
                filterQuality = FilterQuality.Low,
            )
            is ResultPreview.Sound -> Player(preview.player)
            null -> Unit
        }
        val context = LocalContext.current
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Button({ launcher.launch(result.name) }, enabled = !model.busy) { Text(stringResource(R.string.save)) }
            OutlinedButton({ model.share(context::startActivity) }, enabled = !model.busy) { Text(stringResource(R.string.share)) }
        }
        if (result.exact) Text(stringResource(R.string.share_hint))
    }
}

@Composable
private fun Player(player: SoundPlayer) {
    var position by remember(player) { mutableIntStateOf(player.position) }
    var dragging by remember(player) { mutableStateOf(false) }
    LaunchedEffect(player, player.playing) {
        while (player.playing) {
            if (!dragging) position = player.position
            delay(100)
        }
        if (!dragging) position = player.position
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { player.pause() }
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(16.dp), Alignment.CenterVertically) {
        OutlinedButton({ if (player.playing) player.pause() else player.play() }) {
            Text(stringResource(if (player.playing) R.string.pause else R.string.play))
        }
        val description = stringResource(R.string.position)
        Slider(
            position.toFloat(), { dragging = true; position = it.toInt() },
            Modifier.weight(1f).semantics { contentDescription = description },
            valueRange = 0f..maxOf(player.duration, 1).toFloat(),
            onValueChangeFinished = { dragging = false; player.seek(position) },
        )
        Text("${time(position)} / ${time(player.duration)}")
    }
}

private fun time(milliseconds: Int) = DateUtils.formatElapsedTime(milliseconds / 1000L)

@Composable
private fun Heading(@StringRes title: Int) = Text(stringResource(title), style = MaterialTheme.typography.titleMedium)

@Composable
private fun FileButton(@StringRes title: Int, file: PickedFile?, model: MainViewModel, onPick: (Uri) -> Unit) {
    val launcher = rememberLauncherForActivityResult(OpenDocument()) { it?.let(onPick) }
    // Many apps do not know the type of DNG files, so offer all files.
    OutlinedButton({ launcher.launch(arrayOf("*/*")) }, enabled = !model.busy) { Text(stringResource(title)) }
    if (file != null) Text(stringResource(R.string.file_line, file.name, model.size(file.data.size)))
}

@Composable
private fun CheckRow(title: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleable(checked, enabled, Role.Checkbox, onValueChange = onChange).padding(vertical = 8.dp),
        Arrangement.spacedBy(16.dp), Alignment.CenterVertically,
    ) {
        Checkbox(checked, null, enabled = enabled)
        Text(title)
    }
}

@Composable
private fun SwitchRow(@StringRes title: Int, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleable(checked, role = Role.Switch, onValueChange = onChange),
        Arrangement.spacedBy(16.dp), Alignment.CenterVertically,
    ) {
        Text(stringResource(title), Modifier.weight(1f))
        Switch(checked, null)
    }
}

@Composable
private fun Choice(title: String, selected: Boolean, enabled: Boolean = true, onSelect: () -> Unit) {
    Row(
        Modifier.selectable(selected, enabled, Role.RadioButton, onClick = onSelect).padding(vertical = 8.dp).padding(end = 24.dp),
        Arrangement.spacedBy(8.dp), Alignment.CenterVertically,
    ) {
        RadioButton(selected, null, enabled = enabled)
        Text(title)
    }
}

@Composable
private fun PasswordField(@StringRes title: Int, value: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value, onChange, Modifier.fillMaxWidth(), label = { Text(stringResource(title)) }, singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
    )
}

private const val PASSWORD_BYTES = 45
