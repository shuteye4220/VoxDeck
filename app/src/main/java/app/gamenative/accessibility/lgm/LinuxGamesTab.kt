package app.gamenative.accessibility.lgm

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.gamenative.accessibility.speech.VoxDeckSpeechRouter
import kotlinx.coroutines.launch

private enum class LgmFilter(val label: String) {
    ALL("All"),
    WEB("Web Games"),
    ARM64("ARM64 AppImages"),
    NATIVE("Native & Python"),
    INSTALLED("Installed"),
}

/**
 * Screen-reader-first Stormux Linux Game Manager browser & runtime tab:
 *  - Instant-play browser audio games via VoxDeckWebGameDialog (with Web Speech polyfill)
 *  - One-tap routing for Steam/GOG modded games (Slay the Spire, Stardew Valley) to Accessibility Mods
 *  - Direct downloader, ELF/AppImage inspector, and Linux speech-dispatcher / spd-say runtime
 */
@Composable
fun LinuxGamesTab(
    onOpenAccessibilityMods: () -> Unit,
    onOpenAudiogameManager: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val catalog = remember(context) { LinuxGameCatalog.load(context) }
    var search by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf(LgmFilter.ALL) }
    var statusMessage by remember { mutableStateOf("") }
    var busyId by remember { mutableStateOf<String?>(null) }
    var refreshTick by remember { mutableIntStateOf(0) }

    var activeWebGame by remember { mutableStateOf<LinuxGameRecipe?>(null) }
    var pendingUninstall by remember { mutableStateOf<LinuxGameRecipe?>(null) }
    var activeSession by remember { mutableStateOf<LinuxNativeRuntime.RunningSession?>(null) }
    val consoleLines = remember { mutableStateListOf<String>() }
    var consoleInput by remember { mutableStateOf("") }

    fun openExternalUrl(url: String, label: String) {
        if (url.isBlank()) return
        runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            VoxDeckSpeechRouter.announce("Opened $label")
        }.onFailure {
            VoxDeckSpeechRouter.announce("Could not open link for $label")
        }
    }

    val filtered = remember(catalog, search, filter, refreshTick) {
        val q = search.trim()
        catalog.filter { game ->
            val matchesFilter = when (filter) {
                LgmFilter.ALL -> true
                LgmFilter.WEB -> game.isWebGame
                LgmFilter.ARM64 -> game.runtimeKind == LinuxRuntimeKind.LINUX_APPIMAGE_ARM64
                LgmFilter.NATIVE -> game.runtimeKind in setOf(
                    LinuxRuntimeKind.LINUX_NATIVE_ARCHIVE,
                    LinuxRuntimeKind.LINUX_PYTHON,
                    LinuxRuntimeKind.MUD_TINTIN,
                    LinuxRuntimeKind.ITCH_LINUX,
                    LinuxRuntimeKind.ACCESSIBILITY_MOD,
                )
                LgmFilter.INSTALLED -> LinuxGameInstaller.isInstalled(context, game)
            }
            val matchesSearch = q.isEmpty() ||
                game.name.contains(q, ignoreCase = true) ||
                game.description.contains(q, ignoreCase = true) ||
                game.runtimeKind.label.contains(q, ignoreCase = true)
            matchesFilter && matchesSearch
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        OutlinedTextField(
            value = search,
            onValueChange = { search = it },
            label = { Text("Search Linux Game Manager (${catalog.size} games)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        Spacer(modifier = Modifier.height(8.dp))

        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            items(LgmFilter.entries) { f ->
                FilterChip(
                    selected = f == filter,
                    onClick = { filter = f },
                    label = { Text(f.label) },
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            OutlinedButton(
                onClick = {
                    statusMessage = "Testing Linux speech bridge..."
                    scope.launch {
                        val res = LinuxNativeRuntime.runSpeechSelfTest(context)
                        res.onSuccess { msg ->
                            statusMessage = msg
                        }.onFailure { err ->
                            statusMessage = "Linux speech test failed: ${err.message}"
                            VoxDeckSpeechRouter.announce(statusMessage)
                        }
                    }
                },
                modifier = Modifier
                    .weight(1f)
                    .semantics { contentDescription = "Test Linux speech-dispatcher and spd-say bridge" },
            ) {
                Text("Test Linux Speech", modifier = Modifier.clearAndSetSemantics {})
            }
            OutlinedButton(
                onClick = onOpenAudiogameManager,
                modifier = Modifier
                    .weight(1f)
                    .semantics { contentDescription = "Open Windows Audiogame Manager tab" },
            ) {
                Text("Audiogames", modifier = Modifier.clearAndSetSemantics {})
            }
        }

        if (statusMessage.isNotBlank()) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = statusMessage,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        Text(
            text = "${filtered.size} Linux game(s)",
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.semantics { heading() },
        )

        Spacer(modifier = Modifier.height(8.dp))

        LazyColumn(
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            items(filtered, key = { it.id }) { recipe ->
                val installed = remember(recipe.id, refreshTick) {
                    LinuxGameInstaller.isInstalled(context, recipe)
                }
                LinuxGameCard(
                    recipe = recipe,
                    installed = installed,
                    isBusy = busyId == recipe.id,
                    anyBusy = busyId != null,
                    onPlayWeb = { activeWebGame = recipe },
                    onOpenExternal = { url -> openExternalUrl(url, recipe.name) },
                    onOpenMods = {
                        VoxDeckSpeechRouter.announce("Opening Accessibility Mods for ${recipe.name}")
                        onOpenAccessibilityMods()
                    },
                    onOpenAgm = {
                        VoxDeckSpeechRouter.announce("Opening Audiogame Manager for ${recipe.name}")
                        onOpenAudiogameManager()
                    },
                    onInstall = {
                        busyId = recipe.id
                        statusMessage = "Installing ${recipe.name}..."
                        VoxDeckSpeechRouter.announce(statusMessage)
                        scope.launch {
                            val result = LinuxGameInstaller.install(context, recipe) { progress ->
                                statusMessage = progress
                                VoxDeckSpeechRouter.announce(progress)
                            }
                            busyId = null
                            result.onSuccess {
                                refreshTick++
                                statusMessage = "Installed ${recipe.name}."
                                VoxDeckSpeechRouter.announce(statusMessage)
                            }.onFailure { err ->
                                statusMessage = "Install failed for ${recipe.name}: ${err.message}"
                                VoxDeckSpeechRouter.announce(statusMessage)
                            }
                        }
                    },
                    onRunNative = {
                        consoleLines.clear()
                        statusMessage = "Launching ${recipe.name}..."
                        VoxDeckSpeechRouter.announce(statusMessage)
                        scope.launch {
                            val result = LinuxNativeRuntime.launch(
                                context = context,
                                recipe = recipe,
                                onOutputLine = { line ->
                                    consoleLines.add(line)
                                    if (consoleLines.size > 200) consoleLines.removeAt(0)
                                    if (line.isNotBlank()) {
                                        VoxDeckSpeechRouter.speak(line, interrupt = false)
                                    }
                                },
                                onExit = { code ->
                                    consoleLines.add("[Process exited with code $code]")
                                    statusMessage = "${recipe.name} exited with code $code."
                                    VoxDeckSpeechRouter.announce(statusMessage)
                                },
                            )
                            result.onSuccess { session ->
                                activeSession = session
                                statusMessage = "Running ${recipe.name}."
                            }.onFailure { err ->
                                statusMessage = "${recipe.name}: ${err.message}"
                                VoxDeckSpeechRouter.announce(statusMessage)
                            }
                        }
                    },
                    onRequestUninstall = { pendingUninstall = recipe },
                )
            }
        }
    }

    activeWebGame?.let { webGame ->
        VoxDeckWebGameDialog(
            gameName = webGame.name,
            url = webGame.webUrl,
            onDismiss = { activeWebGame = null },
        )
    }

    activeSession?.let { session ->
        AlertDialog(
            onDismissRequest = {
                session.stop()
                activeSession = null
            },
            title = { Text("${session.recipe.name} Console") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val preview = if (consoleLines.isEmpty()) {
                        "Running... waiting for output."
                    } else {
                        consoleLines.takeLast(12).joinToString("\n")
                    }
                    Text(preview, style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(
                        value = consoleInput,
                        onValueChange = { consoleInput = it },
                        label = { Text("Send command") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val cmd = consoleInput
                        consoleInput = ""
                        session.sendLine(cmd)
                    },
                ) {
                    Text("Send")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        session.stop()
                        activeSession = null
                    },
                ) {
                    Text("Stop Game")
                }
            },
        )
    }

    pendingUninstall?.let { recipe ->
        AlertDialog(
            onDismissRequest = { pendingUninstall = null },
            title = { Text("Uninstall ${recipe.name}?") },
            text = { Text("This removes ${recipe.name} and its downloaded Linux files from EchoDeck.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingUninstall = null
                        busyId = recipe.id
                        scope.launch {
                            val res = LinuxGameInstaller.uninstall(context, recipe)
                            busyId = null
                            res.onSuccess { msg ->
                                refreshTick++
                                statusMessage = msg
                                VoxDeckSpeechRouter.announce(msg)
                            }.onFailure { err ->
                                statusMessage = "Could not uninstall ${recipe.name}: ${err.message}"
                                VoxDeckSpeechRouter.announce(statusMessage)
                            }
                        }
                    },
                ) {
                    Text("Uninstall", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingUninstall = null }) {
                    Text("Cancel")
                }
            },
        )
    }
}

@Composable
private fun LinuxGameCard(
    recipe: LinuxGameRecipe,
    installed: Boolean,
    isBusy: Boolean,
    anyBusy: Boolean,
    onPlayWeb: () -> Unit,
    onOpenExternal: (String) -> Unit,
    onOpenMods: () -> Unit,
    onOpenAgm: () -> Unit,
    onInstall: () -> Unit,
    onRunNative: () -> Unit,
    onRequestUninstall: () -> Unit,
) {
    val archText = recipe.arch.joinToString(", ")
    val subtitle = buildString {
        append(recipe.runtimeKind.label)
        if (!recipe.isWebGame && archText.isNotBlank() && archText != "any") {
            append(", ")
            append(archText)
        }
        if (installed) append(", Installed")
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text(
                text = recipe.name,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (recipe.description.isNotBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = recipe.description,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Spacer(modifier = Modifier.height(10.dp))

            when {
                recipe.isWebGame -> {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Button(
                            onClick = onPlayWeb,
                            modifier = Modifier
                                .weight(1f)
                                .semantics { contentDescription = "Play ${recipe.name} in EchoDeck Web View" },
                        ) {
                            Text("Play Now", modifier = Modifier.clearAndSetSemantics {})
                        }
                        OutlinedButton(
                            onClick = { onOpenExternal(recipe.webUrl) },
                            modifier = Modifier
                                .weight(1f)
                                .semantics { contentDescription = "Open ${recipe.name} in external browser" },
                        ) {
                            Text("Browser", modifier = Modifier.clearAndSetSemantics {})
                        }
                    }
                }

                recipe.isModRouted -> {
                    Button(
                        onClick = onOpenMods,
                        modifier = Modifier
                            .fillMaxWidth()
                            .semantics {
                                contentDescription = "Open Accessibility Mods tab to set up ${recipe.name}"
                            },
                    ) {
                        Text("Open in Accessibility Mods", modifier = Modifier.clearAndSetSemantics {})
                    }
                }

                recipe.isDirectDownloadable -> {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        if (installed) {
                            Button(
                                onClick = onRunNative,
                                enabled = !anyBusy,
                                modifier = Modifier
                                    .weight(1f)
                                    .semantics { contentDescription = "Run ${recipe.name}" },
                            ) {
                                Text("Run", modifier = Modifier.clearAndSetSemantics {})
                            }
                            OutlinedButton(
                                onClick = onRequestUninstall,
                                enabled = !anyBusy,
                                modifier = Modifier
                                    .weight(1f)
                                    .semantics { contentDescription = "Uninstall ${recipe.name}" },
                            ) {
                                Text("Uninstall", modifier = Modifier.clearAndSetSemantics {})
                            }
                        } else {
                            Button(
                                onClick = onInstall,
                                enabled = !anyBusy,
                                modifier = Modifier
                                    .weight(1f)
                                    .semantics { contentDescription = "Download and install ${recipe.name}" },
                            ) {
                                Text(
                                    if (isBusy) "Installing..." else "Install",
                                    modifier = Modifier.clearAndSetSemantics {},
                                )
                            }
                            if (recipe.agmEquivalentId.isNotBlank()) {
                                OutlinedButton(
                                    onClick = onOpenAgm,
                                    modifier = Modifier
                                        .weight(1f)
                                        .semantics {
                                            contentDescription = "Open Windows version of ${recipe.name} in Audiogame Manager"
                                        },
                                ) {
                                    Text("Windows Ver", modifier = Modifier.clearAndSetSemantics {})
                                }
                            }
                        }
                    }
                }

                else -> {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        if (recipe.storeUrl.isNotBlank()) {
                            OutlinedButton(
                                onClick = { onOpenExternal(recipe.storeUrl) },
                                modifier = Modifier
                                    .weight(1f)
                                    .semantics { contentDescription = "Open project or download page for ${recipe.name}" },
                            ) {
                                Text("Open Page", modifier = Modifier.clearAndSetSemantics {})
                            }
                        }
                        if (recipe.agmEquivalentId.isNotBlank()) {
                            Button(
                                onClick = onOpenAgm,
                                modifier = Modifier
                                    .weight(1f)
                                    .semantics {
                                        contentDescription = "Play Windows version of ${recipe.name} in Audiogame Manager"
                                    },
                            ) {
                                Text("Audiogames", modifier = Modifier.clearAndSetSemantics {})
                            }
                        }
                    }
                }
            }
        }
    }
}
