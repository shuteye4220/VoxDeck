package app.gamenative.accessibility.sense

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SenseKeysTest {
    private fun press(chord: Int, keyCode: Int = 0) = SenseKeys.decode(SenseKey(keyCode, 0, chord))

    private fun command(command: SenseCommand) = SenseInput.Command(command)

    @Test
    fun `key events recorded on a BrailleSense 6 mini mean what they should`() {
        // From BS6 Probe's log: the text of each event.
        val recorded = mapOf(
            "20 0 24576" to command(SenseCommand.NEXT), // Space+4
            "19 0 12288" to command(SenseCommand.PREVIOUS), // Space+1
            "21 0 9216" to command(SenseCommand.LEFT), // Space+3
            "22 0 73728" to command(SenseCommand.RIGHT), // Space+6
            "66 0 131072" to SenseInput.Enter,
            "67 0 512" to SenseInput.Backspace,
            "61 0 57344" to command(SenseCommand.NEXT_CONTROL), // Space+4-5
            "111 0 45056" to command(SenseCommand.BACK), // Space+1-5
            "29 0 4096" to SenseInput.Typed('a'),
            "62 0 8192" to SenseInput.Space,
        )
        recorded.forEach { (text, meaning) -> assertEquals(text, meaning, SenseKeys.decode(SenseKeys.parse(text)!!)) }
    }

    @Test
    fun `computer braille types every kind of character`() {
        assertEquals(SenseInput.Typed('A'), press(SenseKeys.DOT1 or SenseKeys.DOT7))
        assertEquals(SenseInput.Typed('1'), press(SenseKeys.DOT2))
        assertEquals(SenseInput.Typed('0'), press(SenseKeys.DOT3 or SenseKeys.DOT5 or SenseKeys.DOT6))
        assertEquals(SenseInput.Typed('@'), press(SenseKeys.DOT4))
        assertEquals(SenseInput.Typed('.'), press(SenseKeys.DOT4 or SenseKeys.DOT6))
        assertEquals(SenseInput.Typed('_'), press(SenseKeys.DOT4 or SenseKeys.DOT5 or SenseKeys.DOT6))
        assertEquals(SenseInput.Typed('{'), press(SenseKeys.DOT2 or SenseKeys.DOT4 or SenseKeys.DOT6 or SenseKeys.DOT7))
    }

    @Test
    fun `the BrailleSense always keeps its ways out`() {
        for (chord in listOf(SenseKeys.F1, SenseKeys.F1 or SenseKeys.F4, SenseKeys.F2 or SenseKeys.F3, SenseKeys.CLOSE_APP)) {
            assertNull(press(chord, keyCode = 131))
            assertFalse(SenseKeys.isForGame(SenseKey(131, 0, chord)))
        }
    }

    @Test
    fun `a game gets its keys and the hold chords`() {
        assertTrue(SenseKeys.isForGame(SenseKey(19, 0, 12288)))
        assertTrue(SenseKeys.isForGame(SenseKey(0, 0, SenseKeys.SPACE or SenseKeys.DOT7)))
        assertTrue(SenseKeys.isForGame(SenseKey(0, 0, SenseKeys.F2)))
        assertFalse(SenseKeys.isForGame(SenseKey(0, 0, 0x400000)))
    }

    @Test
    fun `anything else isn't taken`() {
        assertNull(press(SenseKeys.DOT1 or SenseKeys.DOT8))
        assertNull(press(0x400000)) // a panning button
        assertNull(SenseKeys.parse("hello"))
        assertNull(SenseKeys.parse(null))
        assertNull(SenseKeys.parse("1 2 x"))
    }
}
