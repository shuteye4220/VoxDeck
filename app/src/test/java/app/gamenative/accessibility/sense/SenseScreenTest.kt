package app.gamenative.accessibility.sense

import android.app.Application
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, sdk = [31])
class SenseScreenTest {
    @get:Rule val compose = createComposeRule()

    private fun show(content: @Composable () -> Unit) = compose.setContent(content)

    private fun read(): SenseScreen {
        compose.waitForIdle()
        val root = compose.onRoot().fetchSemanticsNode().root as ViewRootForTest
        return compose.runOnIdle { SenseScreen.read(root.view.rootView) }
    }

    private fun spoken() = read().items.map { it.spoken() }

    @Test
    fun `reads headings, buttons and labelled things in order`() {
        var pressed = 0
        show {
            Column {
                Text("Game Stores", Modifier.semantics { heading() })
                Row {
                    Button(onClick = { pressed++ }) { Text("Add Local Game") }
                    Button(onClick = {}, enabled = false) { Text("Refresh") }
                }
                Button(onClick = {}, modifier = Modifier.semantics { contentDescription = "Close help" }) {
                    Text("Close", Modifier.clearAndSetSemantics {})
                }
                Text("3 games shown")
            }
        }
        val screen = read()
        assertEquals("Game Stores", screen.title)
        assertEquals(
            listOf("Game Stores, heading", "Add Local Game, button", "Refresh, button, unavailable", "Close help, button", "3 games shown"),
            screen.items.map { it.spoken() },
        )
        compose.runOnIdle { screen.items[1].activate!!() }
        assertEquals(1, pressed)
    }

    @Test
    fun `a library game is one item with its actions`() {
        var did = ""
        show {
            Card(
                Modifier.clearAndSetSemantics {
                    contentDescription = "Swamp, Local game, Installed"
                    heading()
                    onClick(label = "Play") { did = "play"; true }
                    customActions = listOf(CustomAccessibilityAction("Uninstall") { did = "uninstall"; true })
                },
            ) {
                Text("Swamp")
                Button(onClick = {}) { Text("Play") }
            }
        }
        val item = read().items.single()
        assertEquals("Swamp, Local game, Installed, actions available", item.spoken())
        assertEquals("Play", item.activateLabel)
        compose.runOnIdle { item.actions.single().run() }
        assertEquals("uninstall", did)
    }

    @Test
    fun `a check box takes the label beside it and says its state`() {
        val on = mutableStateOf(true)
        show {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = on.value, onCheckedChange = { on.value = it })
                Text("Press Enter after typing")
            }
        }
        val item = read().items.single()
        assertEquals("Press Enter after typing, check box, checked", item.spoken())
        compose.runOnIdle { item.activate!!() }
        assertEquals(listOf("Press Enter after typing, check box, not checked"), spoken())
    }

    @Test
    fun `an edit box can be typed in`() {
        val text = mutableStateOf("swa")
        show { OutlinedTextField(value = text.value, onValueChange = { text.value = it }, label = { Text("Search games") }) }
        val item = read().items.single()
        assertEquals("Search games, edit box, swa", item.spoken())
        val line = SenseLine(item.edit!!.text)
        line.insert('m')
        compose.runOnIdle { assertTrue(item.edit!!.apply(line, SenseEdit.Change.Insert('m'))) }
        compose.waitForIdle()
        assertEquals("swam", text.value)
    }

    @Test
    fun `a password's characters aren't spoken`() {
        val text = mutableStateOf("hunter")
        show {
            OutlinedTextField(
                value = text.value,
                onValueChange = { text.value = it },
                label = { Text("Password") },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    keyboardType = androidx.compose.ui.text.input.KeyboardType.Password,
                ),
            )
        }
        val item = read().items.single()
        assertTrue(item.edit!!.secret)
        assertEquals("Password, edit box, 6 characters", item.spoken())
    }

    @Test
    fun `what's behind something isn't read`() {
        show {
            Box(Modifier.fillMaxSize()) {
                Button(onClick = {}) { Text("Behind") }
                Box(Modifier.fillMaxSize().clickable {}) { Text("In front") }
            }
        }
        val all = spoken()
        assertTrue(all.toString(), all.any { it.startsWith("In front") })
        assertFalse(all.toString(), all.any { it.startsWith("Behind") })
    }

    @Test
    fun `a scrolled column is read to its end`() {
        show {
            Column(Modifier.height(100.dp).verticalScroll(rememberScrollState())) {
                repeat(30) { Text("Line $it") }
            }
        }
        assertEquals((0 until 30).map { "Line $it" }, spoken())
    }

    @Test
    fun `a long list can be scrolled for more`() {
        show {
            LazyColumn(Modifier.height(200.dp)) {
                items((0 until 100).toList()) { Text("Game $it", Modifier.height(40.dp)) }
            }
        }
        val first = read().items
        assertTrue("${first.size}", first.size in 4..20)
        val list = first.last().scrollers.single()
        assertTrue(list.canGoForward)
        assertFalse(list.canGoBack)
        compose.runOnIdle { assertTrue(list.scroll(1)) }
        val after = spoken()
        assertTrue(after.toString(), after.none { it == "Game 0" } && after.contains("Game ${first.size + 1}"))
        assertNotNull(read().items.first().scrollers.single().takeIf { it.canGoBack })
    }
}
