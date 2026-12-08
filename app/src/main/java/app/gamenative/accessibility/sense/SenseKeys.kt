package app.gamenative.accessibility.sense

/** One press of the BrailleSense keyboard, as HIMS's input service reports it. */
internal data class SenseKey(val keyCode: Int, val meta: Int, val chord: Int)

/** What a press means in VoxDeck Sense's menus. */
internal sealed interface SenseInput {
    data class Command(val command: SenseCommand) : SenseInput

    data class Typed(val char: Char) : SenseInput

    data object Space : SenseInput

    data object Enter : SenseInput

    data object Backspace : SenseInput
}

internal enum class SenseCommand {
    PREVIOUS,
    NEXT,
    LEFT,
    RIGHT,
    PREVIOUS_HEADING,
    NEXT_HEADING,
    LINE_START,
    LINE_END,
    FIRST,
    LAST,
    PAGE_UP,
    PAGE_DOWN,
    PREVIOUS_CONTROL,
    NEXT_CONTROL,
    BACK,
    MENU,
    REPEAT,
    READ_ON,
    WHERE,
    HELP,
    SILENCE,
    DELETE,
}

/**
 * Reads the BrailleSense keyboard. Each event carries the chord as a bitmask, one bit per key, laid
 * out like the keyboard: 7 3 2 1 Space 4 5 6 8, then F1 to F4 (confirmed on a BrailleSense 6 mini;
 * see shuteye4220/BS6Firmware).
 *
 * Pure logic with no Android in it, so the input service's thread can ask it things too.
 */
internal object SenseKeys {
    const val DOT7 = 0x200
    const val DOT3 = 0x400
    const val DOT2 = 0x800
    const val DOT1 = 0x1000
    const val SPACE = 0x2000
    const val DOT4 = 0x4000
    const val DOT5 = 0x8000
    const val DOT6 = 0x10000
    const val DOT8 = 0x20000
    const val F1 = 0x40000
    const val F2 = 0x80000
    const val F3 = 0x100000
    const val F4 = 0x200000

    /** HIMS's close-app chord, Space+1-3-5-6. Always left to the BrailleSense, as a way out. */
    const val CLOSE_APP = SPACE or DOT1 or DOT3 or DOT5 or DOT6

    private const val PERKINS = 0x3FE00 // every dot, and Space
    private const val SIX_DOTS = DOT1 or DOT2 or DOT3 or DOT4 or DOT5 or DOT6
    private const val FUNCTION_KEYS = F1 or F2 or F3 or F4

    private const val KEYCODE_UP = 19
    private const val KEYCODE_DOWN = 20
    private const val KEYCODE_LEFT = 21
    private const val KEYCODE_RIGHT = 22

    private fun dots(vararg dot: Int): Int = dot.fold(0) { bits, d -> bits or (1 shl (d - 1)) }

    private val SPACED: Map<Int, SenseCommand> = mapOf(
        dots(1) to SenseCommand.PREVIOUS,
        dots(4) to SenseCommand.NEXT,
        dots(3) to SenseCommand.LEFT,
        dots(6) to SenseCommand.RIGHT,
        dots(2) to SenseCommand.PREVIOUS_HEADING,
        dots(5) to SenseCommand.NEXT_HEADING,
        dots(1, 3) to SenseCommand.LINE_START,
        dots(4, 6) to SenseCommand.LINE_END,
        dots(1, 2, 3) to SenseCommand.FIRST,
        dots(4, 5, 6) to SenseCommand.LAST,
        dots(1, 2, 6) to SenseCommand.PAGE_UP,
        dots(3, 4, 5) to SenseCommand.PAGE_DOWN,
        dots(1, 2) to SenseCommand.PREVIOUS_CONTROL,
        dots(4, 5) to SenseCommand.NEXT_CONTROL,
        dots(1, 5) to SenseCommand.BACK, // e
        dots(1, 3, 4) to SenseCommand.MENU, // m
        dots(1, 2, 3, 5) to SenseCommand.REPEAT, // r
        dots(1, 4) to SenseCommand.REPEAT, // c
        dots(1, 2, 4, 5) to SenseCommand.READ_ON, // g
        dots(2, 4, 5, 6) to SenseCommand.WHERE, // w
        dots(1, 2, 5) to SenseCommand.HELP, // h
        dots(1, 4, 5) to SenseCommand.DELETE, // d
    )

    // US computer braille: the character for each pattern of dots 1 to 6, dot 1 being bit 0.
    private const val COMPUTER_BRAILLE =
        " a1b'k2l@cif/msp\"e3h9o6r^djg>ntq,*5<-u8v.%[\$+x!&;:4\\0z7(_?w]#y)="

    /** Parses the text of a key event, "keycode meta chord"; null if it isn't one. */
    fun parse(text: String?): SenseKey? {
        val parts = text?.trim()?.split(' ') ?: return null
        if (parts.size < 3) return null
        return SenseKey(
            keyCode = parts[0].toIntOrNull() ?: return null,
            meta = parts[1].toIntOrNull() ?: return null,
            chord = parts[2].toIntOrNull() ?: return null,
        )
    }

    /** What a press means in the menus; null for one that isn't ours, which the BrailleSense keeps. */
    fun decode(key: SenseKey): SenseInput? {
        val chord = key.chord
        if (isReserved(chord)) return null
        when (chord) {
            F2 -> return SenseInput.Command(SenseCommand.MENU)
            F3 -> return SenseInput.Command(SenseCommand.NEXT_CONTROL)
            F3 or SPACE -> return SenseInput.Command(SenseCommand.PREVIOUS_CONTROL)
            F4 -> return SenseInput.Command(SenseCommand.BACK)
        }
        if (chord != 0 && chord and PERKINS.inv() == 0) return perkins(chord)
        // The keys beside the space bar, which HIMS makes arrows.
        return when (key.keyCode) {
            KEYCODE_UP -> SenseInput.Command(SenseCommand.PREVIOUS)
            KEYCODE_DOWN -> SenseInput.Command(SenseCommand.NEXT)
            KEYCODE_LEFT -> SenseInput.Command(SenseCommand.LEFT)
            KEYCODE_RIGHT -> SenseInput.Command(SenseCommand.RIGHT)
            else -> null
        }
    }

    /** Whether a game should get this press. */
    fun isForGame(key: SenseKey): Boolean =
        !isReserved(key.chord) &&
            (key.keyCode > 0 || key.chord == F2 || key.chord == SPACE or DOT7 || key.chord == SPACE or DOT8)

    /** F1, function keys pressed together and the close-app chord stay with the BrailleSense. */
    private fun isReserved(chord: Int): Boolean =
        chord and F1 != 0 || chord == CLOSE_APP || Integer.bitCount(chord and FUNCTION_KEYS) > 1

    private fun perkins(chord: Int): SenseInput? {
        val six = sixDots(chord)
        val seven = chord and DOT7 != 0
        val eight = chord and DOT8 != 0
        if (chord and SPACE != 0) {
            return when {
                seven && eight -> if (six == 0) SenseInput.Command(SenseCommand.SILENCE) else null
                seven || eight -> null
                six == 0 -> SenseInput.Space
                else -> SPACED[six]?.let { SenseInput.Command(it) }
            }
        }
        if (six == 0) {
            return when {
                seven && eight -> SenseInput.Command(SenseCommand.SILENCE)
                seven -> SenseInput.Backspace
                else -> SenseInput.Enter
            }
        }
        return if (eight) null else SenseInput.Typed(computerBraille(six, seven))
    }

    private fun sixDots(chord: Int): Int {
        if (chord and SIX_DOTS == 0) return 0
        var bits = 0
        if (chord and DOT1 != 0) bits = bits or 0x01
        if (chord and DOT2 != 0) bits = bits or 0x02
        if (chord and DOT3 != 0) bits = bits or 0x04
        if (chord and DOT4 != 0) bits = bits or 0x08
        if (chord and DOT5 != 0) bits = bits or 0x10
        if (chord and DOT6 != 0) bits = bits or 0x20
        return bits
    }

    /** The character for dots 1 to 6; with dot 7 as well, its shifted form. */
    private fun computerBraille(six: Int, seven: Boolean): Char {
        val char = COMPUTER_BRAILLE[six]
        if (!seven) return char
        return when (char) {
            '@' -> '`'
            '[' -> '{'
            '\\' -> '|'
            ']' -> '}'
            '^' -> '~'
            else -> char.uppercaseChar()
        }
    }
}
