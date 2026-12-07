package app.gamenative.ui.component.dialog

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.gamenative.R

import app.gamenative.ui.component.RingTextButton
import app.gamenative.ui.component.focusOnOpen
import app.gamenative.ui.component.ringToggleable
import app.gamenative.ui.theme.DialogDefaultFocus
import app.gamenative.ui.theme.PluviaTheme
import app.gamenative.ui.theme.ThemedAlertDialog

/**
 * Ready-made channel sets for common problems, so nobody has to hunt through ~500 checkboxes.
 * Each adds its channels to the current selection; only names present in the list are used.
 */
private val CHANNEL_PRESETS: List<Pair<String, List<String>>> = listOf(
    "Audio" to listOf("err", "warn", "loaddll", "dsound", "mmdevapi", "pulse", "alsa", "winmm", "xaudio2", "dmusic"),
    "Display" to listOf("err", "warn", "loaddll", "x11drv", "d3d", "opengl"),
    "Crashes" to listOf("err", "warn", "loaddll", "seh", "module"),
    "Speech" to listOf("err", "warn", "loaddll", "sapi", "ole", "debugstr"),
    "Defaults" to listOf("warn", "err", "fixme", "loaddll"),
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WineDebugChannelsDialog(
    openDialog: Boolean,
    allChannels: List<String>,
    currentSelection: List<String>,
    onSave: (List<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    if (!openDialog) return

    // Use a snapshot state list to track selections so Compose recomposes on changes
    val selectedChannels = remember {
        mutableStateListOf<String>().apply { addAll(currentSelection.filter { it.isNotBlank() }) }
    }
    var filter by remember { mutableStateOf("") }
    // Read out by the screen reader after a preset or Clear all, which change many boxes at once.
    var summary by remember { mutableStateOf("") }

    val knownChannels = remember(allChannels) { allChannels.toSet() }
    val visibleChannels = remember(allChannels, filter) {
        val query = filter.trim()
        if (query.isEmpty()) allChannels else allChannels.filter { it.contains(query, ignoreCase = true) }
    }

    fun describeSelection(prefix: String) {
        summary = if (selectedChannels.isEmpty()) {
            "$prefix No channels selected."
        } else {
            "$prefix ${selectedChannels.size} selected: ${selectedChannels.sorted().joinToString(", ")}."
        }
    }

    ThemedAlertDialog(
        defaultFocus = DialogDefaultFocus.None,
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(R.string.select_wine_debug_channels)) },
        text = {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(vertical = 8.dp)
            ) {
                Text(text = "Presets add channels for a common problem:")
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    CHANNEL_PRESETS.forEachIndexed { index, (name, channels) ->
                        RingTextButton(
                            onClick = {
                                channels.filter { it in knownChannels && it !in selectedChannels }
                                    .forEach { selectedChannels.add(it) }
                                describeSelection("Added $name channels.")
                            },
                            modifier = if (index == 0) Modifier.focusOnOpen() else Modifier,
                        ) {
                            Text(text = name)
                        }
                    }
                    RingTextButton(
                        onClick = {
                            selectedChannels.clear()
                            describeSelection("Cleared.")
                        },
                    ) {
                        Text(text = "Clear all")
                    }
                }
                if (summary.isNotEmpty()) {
                    Text(
                        text = summary,
                        modifier = Modifier
                            .padding(vertical = 4.dp)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }

                OutlinedTextField(
                    value = filter,
                    onValueChange = { filter = it },
                    singleLine = true,
                    label = { Text(text = "Search channels") },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                )

                visibleChannels.forEach { channel ->
                    val checked = selectedChannels.contains(channel)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .ringToggleable(
                                value = checked,
                                onValueChange = { isChecked ->
                                    if (isChecked) selectedChannels.add(channel)
                                    else selectedChannels.remove(channel)
                                },
                                role = Role.Checkbox,
                            )
                            // Name the row explicitly, so every box reads as its channel name.
                            .semantics { contentDescription = channel }
                            .padding(horizontal = 16.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = checked,
                            onCheckedChange = null,
                            modifier = Modifier.clearAndSetSemantics {},
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(text = channel, modifier = Modifier.clearAndSetSemantics {})
                    }
                }
            }
        },
        confirmButton = {
            RingTextButton(onClick = { onSave(selectedChannels.filter { it.isNotBlank() }) }) {
                Text(text = stringResource(R.string.save))
            }
        },
        dismissButton = {
            RingTextButton(onClick = onDismiss) {
                Text(text = stringResource(R.string.cancel))
            }
        },
        containerColor = PluviaTheme.dialogContainerColor,
        titleContentColor = PluviaTheme.dialogTitleColor,
        textContentColor = PluviaTheme.dialogTextColor
    )
}
