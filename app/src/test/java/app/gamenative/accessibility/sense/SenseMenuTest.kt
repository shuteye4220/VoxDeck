package app.gamenative.accessibility.sense

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SenseMenuTest {
    private val menu = SenseMenu("Menu for Swamp", listOf("Play", "Open container", "Uninstall", "Play again").map { SenseMenu.Entry({ it }) })

    @Test
    fun `opens on the first entry and goes round`() {
        assertEquals("Menu for Swamp. Play, 1 of 4", menu.opening())
        menu.move(-1)
        assertEquals("Play again, 4 of 4", menu.spoken())
        menu.move(1)
        assertEquals("Play, 1 of 4", menu.spoken())
    }

    @Test
    fun `letters go to the next entry starting with them`() {
        assertTrue(menu.jump('u'))
        assertEquals("Uninstall, 3 of 4", menu.spoken())
        assertTrue(menu.jump('P'))
        assertEquals("Play again, 4 of 4", menu.spoken())
        assertFalse(menu.jump('z'))
        assertEquals("Play again, 4 of 4", menu.spoken())
    }
}
