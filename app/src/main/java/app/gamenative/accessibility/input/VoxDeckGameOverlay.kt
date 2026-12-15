package app.gamenative.accessibility.input

import android.content.Context
import android.view.accessibility.AccessibilityManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.gamenative.BuildConfig
import app.gamenative.accessibility.ocr.VoxDeckScreenText
import app.gamenative.accessibility.speech.VoxDeckSpeechBridgeServer
import app.gamenative.accessibility.speech.VoxDeckSpeechRouter
import com.winlator.xserver.XKeycode
import com.winlator.xserver.XServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Accessible overlay mounted on top of XServerScreen whenever a game is running.
 *
 * Layout:
 *  - Top bar (48dp): ALWAYS Explore by Touch (Pause Menu, Type Text, Repeat Speech).
 *  - Main area below top bar: Direct Touch Play Pad (R.id.dev_nvgt_direct_touch_region)
 *    when in Gesture or JRPG Tactile mode, or hidden in Physical Keyboard Only mode.
 */
@Composable
fun VoxDeckGameOverlay(
    xServerProvider: () -> XServer?,
    isGameNativeMenuOpen: Boolean,
    onOpenGameNativeMenu: () -> Unit,
    onExitGame: () -> Unit,
    showPauseDialog: Boolean = false,
    onShowPauseDialogChange: ((Boolean) -> Unit)? = null,
    lowLatencyAudioEnabled: Boolean = true,
    onToggleLowLatencyAudio: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val accessibilityEnabled = remember(context) {
        val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
        am?.isEnabled == true
    }

    // VoxDeck Sense is played from the BrailleSense keyboard, with nothing to touch.
    var overlayEnabled by remember { mutableStateOf(accessibilityEnabled && !BuildConfig.SENSE) }
    var padMode by remember { mutableStateOf(VoxDeckPlayPadView.PadMode.GESTURE) }
    var preferredBackend by remember { mutableStateOf(VoxDeckSpeechRouter.preferredBackend) }
    var internalShowPauseDialog by remember { mutableStateOf(false) }
    val pauseDialogVisible = if (onShowPauseDialogChange != null) showPauseDialog else internalShowPauseDialog
    val setPauseDialogVisible: (Boolean) -> Unit = { visible ->
        if (onShowPauseDialogChange != null) {
            onShowPauseDialogChange(visible)
        } else {
            internalShowPauseDialog = visible
        }
    }
    var showTextDialog by remember { mutableStateOf(false) }
    var showHistoryDialog by remember { mutableStateOf(false) }
    var showHelpDialog by remember { mutableStateOf(false) }
    var showScreenTextDialog by remember { mutableStateOf(false) }
    var screenTextBusy by remember { mutableStateOf(false) }
    // BrailleSense mode: keys go to these dialogs, not the game, while one is open.
    val brailleSenseAvailable = remember { BrailleSenseBridge.isAvailable() }
    var brailleSenseOn by remember { mutableStateOf(BrailleSenseBridge.isEnabled(context)) }
    var doubleHold by remember { mutableStateOf(BrailleSenseBridge.isDoubleHold(context)) }
    SideEffect {
        BrailleSenseBridge.overlayDialogOpen =
            showTextDialog || showHistoryDialog || showHelpDialog || showScreenTextDialog
    }
    DisposableEffect(Unit) {
        onDispose { BrailleSenseBridge.overlayDialogOpen = false }
    }
    var screenTextResult by remember { mutableStateOf<VoxDeckScreenText.Result?>(null) }
    val hostView = LocalView.current
    val scope = rememberCoroutineScope()
    // Captures the game surface (never VoxDeck's overlay) and recognises its text, then shows it.
    val readScreenText: () -> Unit = {
        if (!screenTextBusy) {
            screenTextBusy = true
            screenTextResult = null
            showScreenTextDialog = true
            scope.launch {
                screenTextResult = VoxDeckScreenText.read(hostView)
                screenTextBusy = false
            }
        }
    }


    val keySink = remember(xServerProvider) {
        VoxDeckXServerKeySink(
            xServerProvider = xServerProvider,
            onRepeatSpeechCallback = { VoxDeckSpeechRouter.repeatLast() },
            onOpenMenuCallback = {
                setPauseDialogVisible(true)
            },
            onOpenTextEntryCallback = {
                showTextDialog = true
                VoxDeckSpeechRouter.announce("Type text to game")
            },
        )
    }

    val shouldUseDirectTouch = overlayEnabled &&
        padMode != VoxDeckPlayPadView.PadMode.KEYBOARD_ONLY &&
        !isGameNativeMenuOpen &&
        !pauseDialogVisible &&
        !showTextDialog &&
        !showHistoryDialog &&
        !showHelpDialog &&
        !showScreenTextDialog

    DisposableEffect(context) {
        VoxDeckSpeechRouter.init(context)
        VoxDeckDirectTouchController.bind(context)
        onDispose {
            VoxDeckDirectTouchController.unbind(context)
        }
    }

    LaunchedEffect(shouldUseDirectTouch) {
        VoxDeckDirectTouchController.setPlayPadActive(shouldUseDirectTouch)
    }

    LaunchedEffect(pauseDialogVisible) {
        // VoxDeck Sense reads the menu itself.
        if (pauseDialogVisible && !BuildConfig.SENSE) {
            VoxDeckSpeechRouter.announce("EchoDeck Game Menu")
        }
    }

    if (overlayEnabled) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Non-direct-touch accessible top bar so blind users can always reach controls reliably.
            Surface(
                color = Color(0xCC10141A),
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .displayCutoutPadding(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(
                        onClick = { setPauseDialogVisible(true) },
                        modifier = Modifier.semantics {
                            contentDescription = "EchoDeck menu, ${padMode.label}"
                        },
                    ) {
                        Text(
                            text = "EchoDeck Menu",
                            color = Color.White,
                            modifier = Modifier.clearAndSetSemantics {},
                        )
                    }

                    TextButton(
                        onClick = { showTextDialog = true },
                        modifier = Modifier.semantics {
                            contentDescription = "Type text to game"
                        },
                    ) {
                        Text(
                            text = "Type Text",
                            color = Color.White,
                            modifier = Modifier.clearAndSetSemantics {},
                        )
                    }

                    TextButton(
                        onClick = readScreenText,
                        modifier = Modifier.semantics {
                            contentDescription = "Read screen text"
                        },
                    ) {
                        Text(
                            text = "Read Screen",
                            color = Color.White,
                            modifier = Modifier.clearAndSetSemantics {},
                        )
                    }

                    TextButton(
                        onClick = { VoxDeckSpeechRouter.repeatLast() },
                        modifier = Modifier.semantics {
                            contentDescription = "Repeat last speech"
                        },
                    ) {
                        Text(
                            text = "Repeat Speech",
                            color = Color.White,
                            modifier = Modifier.clearAndSetSemantics {},
                        )
                    }
                }
            }

            // Direct Touch Play Pad region (strictly below the accessible top bar)
            if (shouldUseDirectTouch) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                ) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            VoxDeckPlayPadView(ctx).apply {
                                this.mode = padMode
                                this.keySink = keySink
                            }
                        },
                        update = { view ->
                            view.mode = padMode
                            view.keySink = keySink
                        },
                    )
                }
            }
        }
    }

    if (pauseDialogVisible) {
        VoxDeckPauseDialog(
            currentMode = padMode,
            preferredBackend = preferredBackend,
            overlayEnabled = overlayEnabled,
            lowLatencyAudioEnabled = lowLatencyAudioEnabled,
            onToggleLowLatencyAudio = onToggleLowLatencyAudio,
            brailleSenseOn = if (brailleSenseAvailable) brailleSenseOn else null,
            onToggleBrailleSense = {
                val next = !brailleSenseOn
                brailleSenseOn = next
                BrailleSenseBridge.setEnabled(context, next)
                VoxDeckSpeechRouter.announce(
                    if (next) "BrailleSense keyboard on" else "BrailleSense keyboard off",
                )
            },
            doubleHold = doubleHold,
            onToggleDoubleHold = {
                doubleHold = !doubleHold
                BrailleSenseBridge.setDoubleHold(context, doubleHold)
            },
            onSelectMode = { nextMode ->
                padMode = nextMode
                VoxDeckSpeechRouter.announce("Input mode: ${nextMode.label}")
            },
            onToggleSpeechBackend = {
                val next = if (preferredBackend == VoxDeckSpeechRouter.PreferredBackend.SCREEN_READER) {
                    VoxDeckSpeechRouter.PreferredBackend.ANDROID_TTS
                } else {
                    VoxDeckSpeechRouter.PreferredBackend.SCREEN_READER
                }
                preferredBackend = next
                VoxDeckSpeechRouter.setPreferredBackend(context, next)
                VoxDeckSpeechRouter.announce("Speech output: ${next.label}")
            },
            onOpenTextEntry = {
                setPauseDialogVisible(false)
                showTextDialog = true
            },
            onRepeatSpeech = {
                VoxDeckSpeechRouter.repeatLast()
            },
            onOpenHistory = {
                setPauseDialogVisible(false)
                showHistoryDialog = true
            },
            onOpenHelp = {
                setPauseDialogVisible(false)
                showHelpDialog = true
            },
            onReadScreenText = {
                setPauseDialogVisible(false)
                readScreenText()
            },
            onTestSpeech = {
                val backend = VoxDeckSpeechRouter.activeBackend().name
                val port = VoxDeckSpeechBridgeServer.activePort
                VoxDeckSpeechRouter.announce("EchoDeck speech bridge active on port $port using $backend")
            },
            onOpenGameNativeMenu = {
                setPauseDialogVisible(false)
                onOpenGameNativeMenu()
            },
            onToggleOverlay = {
                val next = !overlayEnabled
                setPauseDialogVisible(false)
                overlayEnabled = next
                VoxDeckSpeechRouter.announce(
                    if (next) "EchoDeck touch overlay shown" else "EchoDeck touch overlay hidden. Press Shift plus Escape to open menu.",
                )
            },
            onExitGame = {
                setPauseDialogVisible(false)
                onExitGame()
            },
            onDismiss = { setPauseDialogVisible(false) },
        )
    }

    if (showTextDialog) {
        VoxDeckQuickTextDialog(
            onSend = { text, sendEnter ->
                showTextDialog = false
                keySink.sendText(text, sendEnter)
                VoxDeckSpeechRouter.announce("Sent text to game")
            },
            onSendBackspace = {
                keySink.tapKey(XKeycode.KEY_BKSP)
                VoxDeckSpeechRouter.announce("Sent backspace")
            },
            onDismiss = { showTextDialog = false },
        )
    }

    if (showHistoryDialog) {
        VoxDeckSpeechHistoryDialog(
            lines = VoxDeckSpeechRouter.recentHistory().asReversed(),
            onSpeakLine = { line -> VoxDeckSpeechRouter.announce(line) },
            onDismiss = { showHistoryDialog = false },
        )
    }

    if (showScreenTextDialog) {
        VoxDeckScreenTextDialog(
            busy = screenTextBusy,
            result = screenTextResult,
            onReadAgain = readScreenText,
            onDismiss = { showScreenTextDialog = false },
        )
    }

    if (showHelpDialog) {
        app.gamenative.accessibility.ui.VoxDeckHelpDialog(
            onDismiss = { showHelpDialog = false },
        )
    }
}

@Composable
private fun VoxDeckPauseDialog(
    currentMode: VoxDeckPlayPadView.PadMode,
    preferredBackend: VoxDeckSpeechRouter.PreferredBackend,
    overlayEnabled: Boolean,
    lowLatencyAudioEnabled: Boolean,
    onToggleLowLatencyAudio: (() -> Unit)?,
    brailleSenseOn: Boolean?, // null when this isn't a BrailleSense
    onToggleBrailleSense: () -> Unit,
    doubleHold: Boolean,
    onToggleDoubleHold: () -> Unit,
    onSelectMode: (VoxDeckPlayPadView.PadMode) -> Unit,
    onToggleSpeechBackend: () -> Unit,
    onOpenTextEntry: () -> Unit,
    onRepeatSpeech: () -> Unit,
    onOpenHistory: () -> Unit,
    onOpenHelp: () -> Unit,
    onReadScreenText: () -> Unit,
    onTestSpeech: () -> Unit,
    onOpenGameNativeMenu: () -> Unit,
    onToggleOverlay: () -> Unit,
    onExitGame: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "EchoDeck Game Menu",
                modifier = Modifier.semantics { heading() },
            )
        },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.verticalScroll(rememberScrollState()),
            ) {
                if (!BuildConfig.SENSE) {
                    Text(
                        text = "Current input mode: ${currentMode.label}",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    VoxDeckPlayPadView.PadMode.entries.forEach { mode ->
                        OutlinedButton(
                            onClick = { onSelectMode(mode) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            val suffix = if (mode == currentMode) " (Selected)" else ""
                            Text("${mode.label}$suffix")
                        }
                    }
                }
                Button(onClick = onOpenTextEntry, modifier = Modifier.fillMaxWidth()) {
                    Text("Type Text to Game")
                }
                Button(onClick = onReadScreenText, modifier = Modifier.fillMaxWidth()) {
                    Text("Read Screen Text")
                }
                if (BuildConfig.SENSE) {
                    OutlinedButton(onClick = onToggleDoubleHold, modifier = Modifier.fillMaxWidth()) {
                        Text("Double-Press Arrows to Hold: ${if (doubleHold) "On" else "Off"}")
                    }
                } else {
                    OutlinedButton(onClick = onToggleSpeechBackend, modifier = Modifier.fillMaxWidth()) {
                        Text("Speech: ${preferredBackend.label}")
                    }
                }
                if (brailleSenseOn != null && !BuildConfig.SENSE) {
                    OutlinedButton(onClick = onToggleBrailleSense, modifier = Modifier.fillMaxWidth()) {
                        Text("BrailleSense Keyboard: ${if (brailleSenseOn) "On" else "Off"}")
                    }
                }
                if (onToggleLowLatencyAudio != null) {
                    OutlinedButton(onClick = onToggleLowLatencyAudio, modifier = Modifier.fillMaxWidth()) {
                        val stateLabel = if (lowLatencyAudioEnabled) "On" else "Off"
                        Text("Low-Latency Audio (Next Launch): $stateLabel")
                    }
                }
                OutlinedButton(onClick = onRepeatSpeech, modifier = Modifier.fillMaxWidth()) {
                    Text("Repeat Last Speech")
                }
                OutlinedButton(onClick = onOpenHistory, modifier = Modifier.fillMaxWidth()) {
                    Text("Speech History")
                }
                OutlinedButton(onClick = onOpenHelp, modifier = Modifier.fillMaxWidth()) {
                    Text(if (BuildConfig.SENSE) "Keys Help" else "Controls & Gestures Help")
                }
                OutlinedButton(onClick = onTestSpeech, modifier = Modifier.fillMaxWidth()) {
                    Text("Test Speech Bridge")
                }
                OutlinedButton(onClick = onOpenGameNativeMenu, modifier = Modifier.fillMaxWidth()) {
                    Text("Advanced Container Menu")
                }
                if (!BuildConfig.SENSE) {
                    OutlinedButton(onClick = onToggleOverlay, modifier = Modifier.fillMaxWidth()) {
                        Text(if (overlayEnabled) "Hide EchoDeck Overlay" else "Show EchoDeck Overlay")
                    }
                }
                Button(onClick = onExitGame, modifier = Modifier.fillMaxWidth()) {
                    Text("Exit Game")
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Resume Game")
            }
        },
    )
}

@Composable
private fun VoxDeckQuickTextDialog(
    onSend: (text: String, sendEnter: Boolean) -> Unit,
    onSendBackspace: () -> Unit,
    onDismiss: () -> Unit,
) {
    var inputText by remember { mutableStateOf("") }
    var sendEnter by remember { mutableStateOf(true) }
    val focusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current

    LaunchedEffect(Unit) {
        // VoxDeck Sense types into the box itself, without the Android keyboard.
        if (BuildConfig.SENSE) return@LaunchedEffect
        delay(150)
        runCatching { focusRequester.requestFocus() }
        keyboardController?.show()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "Send Text to Game",
                modifier = Modifier.semantics { heading() },
            )
        },
        text = {
            Column {
                OutlinedTextField(
                    value = inputText,
                    onValueChange = { inputText = it },
                    label = { Text("Text to type") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(
                        onSend = { onSend(inputText, sendEnter) },
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focusRequester),
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Checkbox(checked = sendEnter, onCheckedChange = { sendEnter = it })
                    Text("Press Enter after typing")
                }
                Spacer(modifier = Modifier.height(6.dp))
                OutlinedButton(
                    onClick = onSendBackspace,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Send Backspace to Game")
                }
            }
        },
        confirmButton = {
            Button(onClick = { onSend(inputText, sendEnter) }) {
                Text("Send")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}

@Composable
private fun VoxDeckSpeechHistoryDialog(
    lines: List<String>,
    onSpeakLine: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "Recent Game Speech",
                modifier = Modifier.semantics { heading() },
            )
        },
        text = {
            if (lines.isEmpty()) {
                Text("No game speech recorded yet.")
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(300.dp)
                        .background(MaterialTheme.colorScheme.surface),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(lines) { line ->
                        OutlinedButton(
                            onClick = { onSpeakLine(line) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(line)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Close")
            }
        },
    )
}

@Composable
private fun VoxDeckScreenTextDialog(
    busy: Boolean,
    result: VoxDeckScreenText.Result?,
    onReadAgain: () -> Unit,
    onDismiss: () -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    val lines = (result as? VoxDeckScreenText.Result.Text)?.lines.orEmpty()
    val status = when {
        busy || result == null -> "Reading screen…"
        result is VoxDeckScreenText.Result.Failed -> result.reason
        lines.isEmpty() -> "No text found on the screen."
        lines.size == 1 -> "Found 1 line."
        else -> "Found ${lines.size} lines."
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "Screen Text",
                modifier = Modifier.semantics { heading() },
            )
        },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.verticalScroll(rememberScrollState()),
            ) {
                // Read by the screen reader as soon as it changes, so the result is announced.
                Text(
                    text = status,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
                // One item per line, so the screen reader can move through the text line by line.
                lines.forEach { line ->
                    Text(text = line, style = MaterialTheme.typography.bodyLarge)
                }
                if (lines.isNotEmpty()) {
                    OutlinedButton(
                        onClick = {
                            clipboard.setText(AnnotatedString(lines.joinToString("\n")))
                            VoxDeckSpeechRouter.announce("Copied screen text")
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Copy All Text")
                    }
                }
                OutlinedButton(
                    onClick = onReadAgain,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Read Again")
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Back to Game")
            }
        },
    )
}
