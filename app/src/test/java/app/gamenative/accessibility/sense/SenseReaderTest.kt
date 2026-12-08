package app.gamenative.accessibility.sense

import android.app.Application
import android.os.Looper
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Works the whole reader with BrailleSense keys, and checks what it says and does. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, sdk = [31])
class SenseReaderTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val said = ArrayList<String>()

    @Before
    fun setUp() {
        SenseReader.speaker = { text, _ -> said += text }
        SenseReader.voiceReady = { true }
        SenseReader.findFront = { WindowInspector.getGlobalWindowViews().lastOrNull() }
    }

    @After
    fun tearDown() {
        compose.runOnUiThread { SenseReader.paused(compose.activity) }
    }

    private fun start(content: @Composable () -> Unit) {
        compose.setContent(content)
        compose.waitForIdle()
        compose.runOnUiThread { SenseReader.resumed(compose.activity) }
        settle()
    }

    private fun settle() {
        repeat(3) {
            compose.waitForIdle()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
        }
        compose.waitForIdle()
    }

    /** Presses a key given as the BrailleSense reports it, and returns what was said. */
    private fun press(event: String): String {
        said.clear()
        compose.runOnUiThread { SenseReader.onKey(SenseKeys.parse(event)!!) }
        settle()
        return said.joinToString(" | ")
    }

    private fun down() = press("20 0 24576")

    private fun up() = press("19 0 12288")

    private fun right() = press("22 0 73728")

    private fun enter() = press("66 0 131072")

    private fun escape() = press("111 0 45056")

    private fun f2() = press("0 0 ${SenseKeys.F2}")

    @Test
    fun `moves through a screen and presses things`() {
        val on = mutableStateOf(false)
        start {
            Column {
                Text("Settings", Modifier.semantics { heading() })
                Switch(checked = on.value, onCheckedChange = { on.value = it }, modifier = Modifier.semantics { contentDescription = "Low latency" })
                Text("The end")
            }
        }
        assertTrue(said.toString(), said.joinToString().contains("Settings, heading"))
        assertEquals("Low latency, switch, off", down())
        assertEquals("on", enter())
        assertTrue(on.value)
        assertEquals("The end", down())
        assertEquals("Bottom. The end", down())
        assertEquals("Low latency, switch, on", up())
        assertEquals("The end", press("48 0 ${0x800 or 0x400 or 0x4000 or 0x8000}")) // t
    }

    @Test
    fun `an item's actions are chosen sideways or from the menu`() {
        var did = ""
        start {
            Card(
                Modifier.clearAndSetSemantics {
                    contentDescription = "Swamp"
                    onClick(label = "Play") { did = "play"; true }
                    customActions = listOf(
                        CustomAccessibilityAction("Open container") { did = "open"; true },
                        CustomAccessibilityAction("Uninstall") { did = "uninstall"; true },
                    )
                },
            ) { Text("Swamp") }
        }
        assertEquals("Open container", right())
        assertEquals("Uninstall", right())
        enter()
        assertEquals("uninstall", did)
        // Having done it, Enter is back to playing.
        enter()
        assertEquals("play", did)

        assertTrue(f2().startsWith("Menu for Swamp. Play, 1 of"))
        assertTrue(down().startsWith("Open container, 2 of"))
        enter()
        assertEquals("open", did)
        f2()
        assertEquals("Swamp, actions available", escape())
        assertEquals("open", did)
    }

    @Test
    fun `a dialog is read, typed in and closed, and the place kept`() {
        val open = mutableStateOf(false)
        val text = mutableStateOf("")
        start {
            Column {
                Text("Home", Modifier.semantics { heading() })
                Button(onClick = { open.value = true }) { Text("Type text") }
            }
            if (open.value) {
                AlertDialog(
                    onDismissRequest = { open.value = false },
                    title = { Text("Send Text to Game", Modifier.semantics { heading() }) },
                    text = { OutlinedTextField(value = text.value, onValueChange = { text.value = it }, label = { Text("Text to type") }) },
                    confirmButton = { TextButton(onClick = { open.value = false }) { Text("Send") } },
                )
            }
        }
        assertEquals("Type text, button", down())
        val opened = enter()
        assertTrue(opened, opened.contains("Send Text to Game") && opened.contains("Text to type, edit box, blank"))

        assertEquals("h", press("36 0 ${0x1000 or 0x800 or 0x8000}"))
        assertEquals("i", press("37 0 ${0x800 or 0x4000}"))
        assertEquals("hi", text.value)
        assertEquals("i", press("67 0 512"))
        assertEquals("h", text.value)
        assertEquals("Send, button", down())

        val closed = escape()
        assertFalse(open.value)
        assertTrue(closed, closed.contains("Type text, button"))
    }

    @Test
    fun `says what a screen announces`() {
        val status = mutableStateOf("Downloading")
        start {
            Column {
                Button(onClick = { status.value = "Download finished" }) { Text("Go") }
                Text(status.value, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
        }
        assertEquals("Download finished", enter())
    }

    @Test
    fun `goes to the end of a long list one at a time, then past it`() {
        start {
            Column {
                LazyColumn(Modifier.height(200.dp)) {
                    items((0 until 40).toList()) { Text("Game $it", Modifier.height(50.dp)) }
                }
                Text("After the list")
            }
        }
        for (i in 1 until 40) assertEquals("Game $i", down())
        assertEquals("After the list", down())
    }

    @Test
    fun `a new screen in the same window is announced`() {
        val page = mutableStateOf(1)
        start {
            if (page.value == 1) {
                Column {
                    Text("Library", Modifier.semantics { heading() })
                    Button(onClick = { page.value = 2 }) { Text("Downloads") }
                }
            } else {
                Column {
                    Text("Your downloads", Modifier.semantics { heading() })
                    Text("Nothing is downloading")
                }
            }
        }
        down()
        val next = enter()
        assertTrue(next, next.contains("Your downloads"))
        assertEquals("Nothing is downloading", down())
    }
}
