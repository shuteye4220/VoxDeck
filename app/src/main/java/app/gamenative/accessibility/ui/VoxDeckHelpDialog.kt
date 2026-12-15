package app.gamenative.accessibility.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.gamenative.BuildConfig
import app.gamenative.accessibility.sense.SenseHelp
import app.gamenative.accessibility.speech.VoxDeckSpeechRouter

data class VoxDeckHelpEntry(
    val input: String,
    val action: String,
)

data class VoxDeckHelpSection(
    val title: String,
    val summary: String,
    val entries: List<VoxDeckHelpEntry>,
)

/**
 * Authoritative catalog of VoxDeck's in-game Direct Touch gestures,
 * JRPG Tactile Pad zones, in-game toolbar actions, and keyboard commands.
 */
object VoxDeckHelpContent {

    val sections: List<VoxDeckHelpSection> get() = if (BuildConfig.SENSE) senseSections else touchSections

    private val senseSections: List<VoxDeckHelpSection> = listOf(
        VoxDeckHelpSection(
            title = "In EchoDeck Sense's Menus",
            summary = "EchoDeck Sense speaks for itself, and these keys work everywhere in it.",
            entries = SenseHelp.MENU_KEYS.map { (input, action) -> VoxDeckHelpEntry(input, action) },
        ),
        VoxDeckHelpSection(
            title = "In a Game",
            summary = "Letters, numbers and Space go to the game as themselves.",
            entries = SenseHelp.GAME_KEYS.map { (input, action) -> VoxDeckHelpEntry(input, action) },
        ),
    )

    internal val touchSections: List<VoxDeckHelpSection> = listOf(
        VoxDeckHelpSection(
            title = "In-Game Touch Gestures (Audio Game Gesture Pad)",
            summary = "Default mode on the Direct Touch Play Pad below the top bar. Works with SandFly and BackTalk Direct Touch Regions.",
            entries = listOf(
                VoxDeckHelpEntry(
                    input = "1-finger swipe Up, Down, Left, or Right",
                    action = "Presses the matching Arrow key. Swipe and hold to keep holding the arrow until you lift your finger; quick flicks tap the arrow.",
                ),
                VoxDeckHelpEntry(
                    input = "1-finger single tap",
                    action = "Presses Enter.",
                ),
                VoxDeckHelpEntry(
                    input = "1-finger double tap",
                    action = "Presses Space.",
                ),
                VoxDeckHelpEntry(
                    input = "2-finger tap",
                    action = "Presses Escape.",
                ),
                VoxDeckHelpEntry(
                    input = "2-finger swipe Right",
                    action = "Presses Tab.",
                ),
                VoxDeckHelpEntry(
                    input = "2-finger swipe Left",
                    action = "Presses Shift plus Tab.",
                ),
                VoxDeckHelpEntry(
                    input = "2-finger swipe Up",
                    action = "Presses Page Up.",
                ),
                VoxDeckHelpEntry(
                    input = "2-finger swipe Down",
                    action = "Presses Page Down.",
                ),
                VoxDeckHelpEntry(
                    input = "3-finger tap",
                    action = "Repeats the last line spoken by the game.",
                ),
                VoxDeckHelpEntry(
                    input = "3-finger swipe Down",
                    action = "Opens the EchoDeck Game Menu.",
                ),
                VoxDeckHelpEntry(
                    input = "3-finger swipe Up",
                    action = "Opens Type Text to Game so you can enter usernames, chat, or commands with your keyboard or Braille input.",
                ),
            ),
        ),
        VoxDeckHelpSection(
            title = "In-Game Touch Gestures (JRPG Tactile Pad)",
            summary = "Switch to JRPG Tactile Pad inside EchoDeck Game Menu for split-screen multi-touch controls.",
            entries = listOf(
                VoxDeckHelpEntry(
                    input = "Left half: touch and slide",
                    action = "Virtual directional pad (Up, Down, Left, and Right Arrow keys; hold to keep moving).",
                ),
                VoxDeckHelpEntry(
                    input = "Right half, bottom-left",
                    action = "Confirm (Enter).",
                ),
                VoxDeckHelpEntry(
                    input = "Right half, bottom-right",
                    action = "Cancel or Back (Escape).",
                ),
                VoxDeckHelpEntry(
                    input = "Right half, top-left",
                    action = "Menu or next field (Tab).",
                ),
                VoxDeckHelpEntry(
                    input = "Right half, top-right",
                    action = "Action or mod hotkey (Space).",
                ),
            ),
        ),
        VoxDeckHelpSection(
            title = "HIMS BrailleSense Keyboard (BrailleSense Mode)",
            summary = "On a BrailleSense, its own Perkins keyboard plays the game: every chord reaches the game as the key HIMS gives it, including the arrows, Enter, Tab and Escape. Turn it on or off with BrailleSense Keyboard in the EchoDeck Game Menu.",
            entries = listOf(
                VoxDeckHelpEntry(
                    input = "Space with dots 1, 4, 3, 6 (or the keys either side of the space bar)",
                    action = "Up, Down, Left and Right Arrow.",
                ),
                VoxDeckHelpEntry(
                    input = "Dot 8 / Dot 7",
                    action = "Enter / Backspace.",
                ),
                VoxDeckHelpEntry(
                    input = "Space with dots 1 and 5 (e), or F4",
                    action = "Escape.",
                ),
                VoxDeckHelpEntry(
                    input = "Space with dots 4 and 5, or F3 / Space with dots 1 and 2",
                    action = "Tab / Shift plus Tab.",
                ),
                VoxDeckHelpEntry(
                    input = "Space with dot 7, then a key",
                    action = "Holds that key down until your next press, for games where you hold a key to keep moving. The BrailleSense sends each chord only when you let go, so keys can't be held the usual way.",
                ),
                VoxDeckHelpEntry(
                    input = "Space with dot 8",
                    action = "Lets go of a held key.",
                ),
                VoxDeckHelpEntry(
                    input = "F2",
                    action = "Opens the EchoDeck Game Menu.",
                ),
            ),
        ),
        VoxDeckHelpSection(
            title = "In-Game Top Bar (Always Explore by Touch)",
            summary = "The top bar stays in normal Explore by Touch so you can always reach EchoDeck controls.",
            entries = listOf(
                VoxDeckHelpEntry(
                    input = "EchoDeck Menu",
                    action = "Switch input mode (Gesture Pad, JRPG Tactile Pad, or Physical Keyboard Only), switch Game Speech Output between SandFly/BackTalk and Direct Android TTS, view Speech History, open Help, or Exit Game.",
                ),
                VoxDeckHelpEntry(
                    input = "Type Text",
                    action = "Opens the on-screen text input dialog with auto-focused keyboard, Send, Send Backspace, and a Press Enter after sending option.",
                ),
                VoxDeckHelpEntry(
                    input = "Repeat Speech",
                    action = "Re-reads the most recent line spoken by the game.",
                ),
            ),
        ),
        VoxDeckHelpSection(
            title = "In-Game Physical Keyboard Commands",
            summary = "Connect a Bluetooth or USB keyboard (or switch to Physical Keyboard Only mode in EchoDeck Game Menu).",
            entries = listOf(
                VoxDeckHelpEntry(
                    input = "Standard keys (letters, numbers, arrows, Enter, Space, Tab, F1 to F12, Ctrl/Alt/Shift combos)",
                    action = "Passed directly to the running Windows or Web game.",
                ),
                VoxDeckHelpEntry(
                    input = "Short Escape press",
                    action = "Sent directly to the game as Escape.",
                ),
                VoxDeckHelpEntry(
                    input = "Shift + Escape (or hold Escape for 2 seconds)",
                    action = "Opens the EchoDeck Game Menu (Resume Game, Input Mode, Speech Output, Low-Latency Audio, Help, Advanced Container Menu, and Exit Game).",
                ),
                VoxDeckHelpEntry(
                    input = "Escape (while a menu is open or paused)",
                    action = "Closes the open menu and returns to the game, or opens the EchoDeck Game Menu if paused.",
                ),
                VoxDeckHelpEntry(
                    input = "Enter / Send inside Type Text dialog",
                    action = "Sends your typed text into the game immediately.",
                ),
            ),
        ),
        VoxDeckHelpSection(
            title = "EchoDeck App Keyboard & Navigation Commands",
            summary = "Works across My Library, Audiogame Manager, Accessibility Mods, Linux Games, and Stores & Settings.",
            entries = listOf(
                VoxDeckHelpEntry(
                    input = "Tab / Shift + Tab",
                    action = "Move keyboard focus forward or backward through tabs, search fields, filter chips, and action buttons.",
                ),
                VoxDeckHelpEntry(
                    input = "Arrow keys",
                    action = "Move between tabs, filter chips, and list controls.",
                ),
                VoxDeckHelpEntry(
                    input = "Enter or Space",
                    action = "Activate the currently focused tab, filter chip, or button.",
                ),
                VoxDeckHelpEntry(
                    input = "Back key or Escape",
                    action = "Close the current dialog, return from Classic Visual View to EchoDeck Accessible Home, or go back from Downloads and App Settings.",
                ),
                VoxDeckHelpEntry(
                    input = "Classic View / Accessible Home button",
                    action = "Switch between EchoDeck's screen-reader-first shell and GameNative's classic visual view at any time.",
                ),
            ),
        ),
    )
}

/**
 * Full-screen, screen-reader-first Help page listing all VoxDeck in-game gestures
 * and keyboard commands with clear headings and single-swipe readable cards.
 */
@Composable
fun VoxDeckHelpDialog(
    onDismiss: () -> Unit,
) {
    DisposableEffect(Unit) {
        if (!BuildConfig.SENSE) VoxDeckSpeechRouter.announce("EchoDeck Controls and Gestures Help")
        onDispose {}
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnClickOutside = false,
        ),
    ) {
        Scaffold(
            topBar = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "EchoDeck Controls & Help",
                            style = MaterialTheme.typography.titleLarge,
                            modifier = Modifier
                                .weight(1f)
                                .semantics { heading() },
                        )
                        TextButton(
                            onClick = onDismiss,
                            modifier = Modifier.semantics {
                                contentDescription = "Close help"
                            },
                        ) {
                            Text(
                                text = "Close",
                                modifier = Modifier.clearAndSetSemantics {},
                            )
                        }
                    }
                    HorizontalDivider()
                }
            },
        ) { paddingValues ->
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier
                    .fillMaxSize()
                    .padding(paddingValues)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            ) {
                VoxDeckHelpContent.sections.forEach { section ->
                    item(key = "header_${section.title}") {
                        Column(modifier = Modifier.padding(top = 6.dp, bottom = 2.dp)) {
                            Text(
                                text = section.title,
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.semantics { heading() },
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = section.summary,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    items(
                        items = section.entries,
                        key = { "${section.title}_${it.input}" },
                    ) { entry ->
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .semantics(mergeDescendants = true) {},
                        ) {
                            Column(modifier = Modifier.padding(14.dp)) {
                                Text(
                                    text = entry.input,
                                    style = MaterialTheme.typography.titleSmall,
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = entry.action,
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                        }
                    }
                }
                item(key = "bottom_close") {
                    Spacer(modifier = Modifier.height(8.dp))
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier
                            .fillMaxWidth()
                            .semantics { contentDescription = "Close help" },
                    ) {
                        Text(
                            text = "Close Help",
                            modifier = Modifier.clearAndSetSemantics {},
                        )
                    }
                }
            }
        }
    }
}
