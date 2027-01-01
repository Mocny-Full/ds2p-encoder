package ds2p.app

import android.net.Uri
import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.delay

private const val DISABLED = 0.4f

@Composable
fun Headline(@StringRes text: Int) =
    Text(stringResource(text), Modifier.padding(top = 16.dp, bottom = 4.dp).semantics { heading() }, style = MaterialTheme.typography.headlineMedium)

/** Less important than other text. */
@Composable
fun Note(text: String, modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) =
    Text(text, modifier, color = color, style = MaterialTheme.typography.bodyMedium)

/** Things that belong together, closer to each other than to the rest. */
@Composable
fun Group(@StringRes title: Int? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
        if (title != null) {
            Text(stringResource(title), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
        }
        content()
    }
}

/** The one thing to do next on a screen. When it is [done], it can be repeated, but something else comes next. */
@Composable
fun MainButton(@StringRes title: Int, enabled: Boolean = true, done: Boolean = false, onClick: () -> Unit) {
    val size = Modifier.fillMaxWidth().heightIn(min = 52.dp)
    if (done) OutlinedButton(onClick, size, enabled, Rounded) { Text(stringResource(title)) }
    else Button(onClick, size, enabled, Rounded) { Text(stringResource(title)) }
}

/** A place for a file: asks for one while it is empty, then shows it and lets the user change it. */
@Composable
fun FileSlot(@StringRes prompt: Int, file: PickedFile?, model: MainViewModel, note: String? = null, onPick: (Uri) -> Unit) {
    val launcher = rememberLauncherForActivityResult(OpenDocument()) { it?.let(onPick) }
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().clip(Rounded).background(colors.surfaceContainerLowest).border(1.dp, colors.outlineVariant, Rounded)
            // Many apps do not know the type of DNG files, so offer all files.
            .clickable(!model.busy, role = Role.Button) { launcher.launch(arrayOf("*/*")) }
            .heightIn(min = if (file == null) 88.dp else 72.dp).padding(16.dp),
        Arrangement.spacedBy(16.dp), Alignment.CenterVertically,
    ) {
        Symbol(if (file == null) R.drawable.ic_add else symbolOf(file.name))
        Column(Modifier.weight(1f)) {
            Text(file?.name ?: stringResource(prompt), maxLines = 1, overflow = TextOverflow.MiddleEllipsis, style = MaterialTheme.typography.titleMedium)
            val more = listOfNotNull(file?.let { model.size(it.data.size) }, note).joinToString(" · ")
            if (more.isNotEmpty()) Note(more)
        }
        if (file != null) Text(stringResource(R.string.change_file), color = colors.secondary, style = MaterialTheme.typography.labelLarge)
    }
}

@DrawableRes
private fun symbolOf(name: String) = when (name.substringAfterLast('.').lowercase()) {
    "wav", "flac", "aif", "aiff", "aifc", "mp3", "m4a", "aac" -> R.drawable.ic_sound
    "dng", "jpg", "jpeg", "png" -> R.drawable.ic_photo
    else -> R.drawable.ic_file
}

@Composable
private fun Symbol(@DrawableRes icon: Int) = Icon(
    painterResource(icon), null,
    Modifier.size(28.dp), tint = MaterialTheme.colorScheme.secondary,
)

/** One of a list of actions. */
@Composable
fun ActionRow(@DrawableRes icon: Int, @StringRes title: Int, enabled: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(Rounded).clickable(enabled, role = Role.Button, onClick = onClick).padding(vertical = 14.dp),
        Arrangement.spacedBy(16.dp), Alignment.CenterVertically,
    ) {
        Symbol(icon)
        Text(stringResource(title))
    }
}

/** A choice between a few short words. */
@Composable
fun Segments(titles: List<Int>, selected: Int, modifier: Modifier = Modifier, enabled: Boolean = true, onSelect: (Int) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(modifier.fillMaxWidth().clip(Rounded).background(colors.surfaceContainerHigh).padding(4.dp).selectableGroup()) {
        titles.forEachIndexed { index, title ->
            val chosen = index == selected
            Text(
                stringResource(title),
                Modifier.weight(1f).clip(MaterialTheme.shapes.small)
                    .background(if (chosen) colors.surfaceContainerLowest else Color.Transparent)
                    .selectable(chosen, enabled, Role.RadioButton) { onSelect(index) }
                    .alpha(if (enabled || chosen) 1f else DISABLED)
                    .padding(horizontal = 8.dp, vertical = 12.dp),
                color = if (chosen) colors.onSurface else colors.onSurfaceVariant,
                textAlign = TextAlign.Center, style = MaterialTheme.typography.labelLarge,
            )
        }
    }
}

/** One of several answers that need explaining. */
@Composable
fun Choice(title: String, more: String?, selected: Boolean, onSelect: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(Rounded).selectable(selected, role = Role.RadioButton, onClick = onSelect).padding(vertical = 8.dp),
        Arrangement.spacedBy(12.dp),
    ) {
        RadioButton(selected, null)
        Column(Modifier.weight(1f)) {
            Text(title)
            if (more != null) Note(more)
        }
    }
}

@Composable
fun SwitchRow(@StringRes title: Int, @StringRes more: Int, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleable(checked, role = Role.Switch, onValueChange = onChange),
        Arrangement.spacedBy(16.dp), Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(title))
            Note(stringResource(more))
        }
        Switch(checked, null)
    }
}

/** One of the three lowest bits. */
@Composable
fun BitCell(bit: Int, chosen: Boolean, free: Boolean, modifier: Modifier, onChange: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier.clip(Rounded).background(if (chosen) colors.secondaryContainer else Color.Transparent)
            .border(1.dp, if (chosen) colors.secondary else colors.outlineVariant, Rounded)
            .toggleable(chosen, free, Role.Checkbox, onValueChange = onChange).alpha(if (free) 1f else DISABLED).padding(12.dp),
    ) {
        val color = if (chosen) colors.onSecondaryContainer else colors.onSurface
        Text(stringResource(R.string.bit, bit), color = color, style = MaterialTheme.typography.titleMedium)
        val more = if (!free) R.string.bit_used else listOf(R.string.bit_1, R.string.bit_2, R.string.bit_3)[bit - 1]
        Text(stringResource(more), color = if (chosen) color else colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
fun PasswordField(@StringRes title: Int, value: String, error: Boolean = false, onChange: (String) -> Unit) {
    OutlinedTextField(
        value, onChange, Modifier.fillMaxWidth(), label = { Text(stringResource(title)) }, singleLine = true, isError = error, shape = Rounded,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
    )
}

@Composable
fun Player(player: SoundPlayer) {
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
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        FilledIconButton({ if (player.playing) player.pause() else player.play() }, Modifier.size(48.dp)) {
            val (icon, title) = if (player.playing) R.drawable.ic_pause to R.string.pause else R.drawable.ic_play to R.string.play
            Icon(painterResource(icon), stringResource(title))
        }
        val description = stringResource(R.string.position)
        Slider(
            position.toFloat(), { dragging = true; position = it.toInt() },
            Modifier.weight(1f).semantics { contentDescription = description },
            valueRange = 0f..maxOf(player.duration, 1).toFloat(),
            onValueChangeFinished = { dragging = false; player.seek(position) },
        )
        Note("${time(position)} / ${time(player.duration)}")
    }
}

private fun time(milliseconds: Int) = DateUtils.formatElapsedTime(milliseconds / 1000L)
