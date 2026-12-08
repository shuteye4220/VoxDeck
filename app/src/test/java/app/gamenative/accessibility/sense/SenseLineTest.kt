package app.gamenative.accessibility.sense

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SenseLineTest {
    @Test
    fun `typing and deleting say what changed`() {
        val line = SenseLine("ab")
        assertEquals("cap C", line.insert('C'))
        assertEquals("at sign", line.insert('@'))
        assertEquals("abC@", line.text)
        assertEquals("at sign", line.backspace())
        line.start()
        assertEquals("a", line.delete())
        assertNull(line.backspace())
        assertEquals("bC", line.text)
    }

    @Test
    fun `moving by character and word`() {
        val line = SenseLine("one two")
        assertEquals("two", line.wordLeft())
        assertEquals("space", line.left())
        assertEquals("one", line.wordLeft())
        assertNull(line.left())
        assertEquals("two", line.wordRight())
        assertEquals("End", line.end())
        assertNull(line.right())
    }

    @Test
    fun `a password is never spoken`() {
        val line = SenseLine("", 0, secret = true)
        val said = listOf(line.insert('x'), line.insert('Y'), line.left(), line.wordLeft(), line.delete())
        assertTrue(said.toString(), said.all { it == "star" })
        assertEquals("Y", line.text)
    }
}
