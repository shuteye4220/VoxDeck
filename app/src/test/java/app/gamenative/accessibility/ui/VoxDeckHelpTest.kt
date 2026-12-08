package app.gamenative.accessibility.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoxDeckHelpTest {

    @Test
    fun `help catalog covers all gesture pads, top bar, and keyboard command sections`() {
        val sections = VoxDeckHelpContent.touchSections
        assertEquals(6, sections.size)
        assertTrue(sections.all { it.title.isNotBlank() && it.summary.isNotBlank() && it.entries.isNotEmpty() })

        val allInputs = sections.flatMap { it.entries }.map { it.input }
        assertTrue(allInputs.any { it.contains("3-finger swipe Up", ignoreCase = true) })
        assertTrue(allInputs.any { it.contains("3-finger swipe Down", ignoreCase = true) })
        assertTrue(allInputs.any { it.contains("2-finger tap", ignoreCase = true) })
        assertTrue(allInputs.any { it.contains("Shift + Escape", ignoreCase = true) })
        assertTrue(allInputs.any { it.contains("Tab / Shift + Tab", ignoreCase = true) })
    }
}
