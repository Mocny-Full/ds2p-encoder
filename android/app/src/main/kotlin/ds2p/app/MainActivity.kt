package ds2p.app

import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.annotation.StringRes
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import ds2p.core.FileKind
import ds2p.core.PhotoSound

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Secrets must not show up in the overview of recent apps.
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) { App(viewModel()) }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class) // PrimaryTabRow
@Composable
private fun App(model: MainViewModel) {
    Column(Modifier.safeDrawingPadding().imePadding()) {
        PrimaryTabRow(model.tab) {
            listOf(R.string.tab_convert, R.string.tab_hide, R.string.tab_reveal).forEachIndexed { index, title ->
                Tab(model.tab == index, { model.selectTab(index) }, enabled = !model.busy, text = { Text(stringResource(title)) })
            }
        }
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            when (model.tab) {
                0 -> ConvertTab(model)
                1 -> HideTab(model)
                else -> RevealTab(model)
            }
            Outcome(model)
        }
    }
}

@Composable
private fun ConvertTab(model: MainViewModel) {
    Text(stringResource(R.string.convert_intro))
    FileButton(R.string.choose_file, model.source, model, model::openSource)
    if (model.source == null) return

    var mono by rememberSaveable { mutableStateOf(false) }
    var keepPhoto by rememberSaveable { mutableStateOf(true) }
    var flac by rememberSaveable { mutableStateOf(false) }
    var rateText by rememberSaveable { mutableStateOf(PhotoSound.DEFAULT_RATE.toString()) }
    val kind = model.kind
    val (description, action) = when (kind) {
        FileKind.SOUND -> R.string.kind_sound to R.string.make_picture
        FileKind.SOUND_WITH_PHOTO -> R.string.kind_sound_with_photo to R.string.restore_photo
        FileKind.SOUND_PICTURE -> R.string.kind_sound_picture to R.string.restore_sound
        FileKind.PHOTO -> R.string.kind_photo to R.string.make_sound
        FileKind.OTHER -> R.string.kind_other to null
    }
    Text(stringResource(description))
    val rate = rateText.toIntOrNull()
    if (kind == FileKind.PHOTO) {
        SwitchRow(R.string.mono, mono) { mono = it }
        SwitchRow(R.string.flac, flac) { flac = it }
        SwitchRow(R.string.keep_photo, keepPhoto) { keepPhoto = it }
        OutlinedTextField(
            rateText, { rateText = it.filter(Char::isDigit).take(6) }, Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.rate)) }, isError = rate == null, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        )
    }
    if (action != null) {
        Button({ model.convert(rate ?: PhotoSound.DEFAULT_RATE, mono, keepPhoto, flac) }, enabled = !model.busy && rate != null) {
            Text(stringResource(action))
        }
    }
    if (kind == FileKind.SOUND_WITH_PHOTO) {
        OutlinedButton(model::makePicture, enabled = !model.busy) { Text(stringResource(R.string.make_picture)) }
    }
}

@Composable
private fun HideTab(model: MainViewModel) {
    var useText by rememberSaveable { mutableStateOf(true) }
    var secretText by remember { mutableStateOf("") }
    var chosenBits by rememberSaveable { mutableStateOf<Int?>(null) }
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

    // Text is short, so its compression does not matter for this estimate.
    val needed = if (useText) secretText.toByteArray().size + 2 else model.secretSize
    val ready = if (useText) secretText.isNotEmpty() else model.secret != null
    val total = needed?.let { if (password.isEmpty()) it else it + PASSWORD_BYTES }
    val fitting = model.space.keys.filter { total == null || model.space.getValue(it) >= total }
    val bits = chosenBits?.takeIf { it in fitting } ?: fitting.minOrNull()
    if (model.cover != null) {
        Heading(R.string.space)
        for ((mode, size) in model.space) {
            Choice(stringResource(R.string.space_mode, mode, model.size(size)), bits == mode, mode in fitting) { chosenBits = mode }
        }
        if (ready && total != null) Text(stringResource(R.string.space_needed, model.size(total)))
        Text(stringResource(if (fitting.isEmpty()) R.string.too_small else R.string.mode_hint))
    }

    PasswordField(R.string.password_optional, password) { password = it }
    if (password.isNotEmpty()) {
        PasswordField(R.string.password_repeat, repeated) { repeated = it }
        val same = password == repeated
        Text(stringResource(if (same || repeated.isEmpty()) R.string.password_warning else R.string.password_different))
    }
    Button(
        { model.hide(secretText.takeIf { useText }, bits, password) },
        enabled = !model.busy && model.cover != null && ready && bits != null && (password.isEmpty() || password == repeated),
    ) { Text(stringResource(R.string.hide)) }
}

@Composable
private fun RevealTab(model: MainViewModel) {
    var password by remember(model.carrier) { mutableStateOf("") }
    Text(stringResource(R.string.reveal_intro))
    FileButton(R.string.choose_file, model.carrier, model, model::openCarrier)
    if (model.passwordNeeded) PasswordField(R.string.password, password) { password = it }
    Button(
        { model.reveal(password) },
        enabled = !model.busy && model.carrier != null && (!model.passwordNeeded || password.isNotEmpty()),
    ) { Text(stringResource(R.string.reveal)) }
}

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
    val launcher = rememberLauncherForActivityResult(CreateDocument("application/octet-stream")) { it?.let(model::save) }
    model.result?.let { result ->
        Button({ launcher.launch(result.name) }, enabled = !model.busy) {
            Text(stringResource(R.string.save, "${result.name} (${model.size(result.data.size)})"))
        }
    }
}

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
