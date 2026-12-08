package app.gamenative.accessibility.sense

/** A line of text being edited, and what to say for each edit. */
internal class SenseLine(text: String, cursor: Int = text.length, private val secret: Boolean = false) {
    var text: String = text
        private set

    var cursor: Int = cursor.coerceIn(0, text.length)
        private set

    fun insert(char: Char): String {
        text = text.substring(0, cursor) + char + text.substring(cursor)
        cursor++
        return say(char)
    }

    /** Removes the character before the cursor; null at the start. */
    fun backspace(): String? {
        if (cursor == 0) return null
        val gone = text[cursor - 1]
        text = text.removeRange(cursor - 1, cursor)
        cursor--
        return say(gone)
    }

    /** Removes the character at the cursor; null at the end. */
    fun delete(): String? {
        if (cursor == text.length) return null
        val gone = text[cursor]
        text = text.removeRange(cursor, cursor + 1)
        return say(gone)
    }

    fun left(): String? {
        if (cursor == 0) return null
        cursor--
        return here()
    }

    fun right(): String? {
        if (cursor == text.length) return null
        cursor++
        return here()
    }

    fun wordLeft(): String? {
        if (cursor == 0) return null
        var at = cursor
        while (at > 0 && text[at - 1].isWhitespace()) at--
        while (at > 0 && !text[at - 1].isWhitespace()) at--
        cursor = at
        return word()
    }

    fun wordRight(): String? {
        if (cursor == text.length) return null
        var at = cursor
        while (at < text.length && !text[at].isWhitespace()) at++
        while (at < text.length && text[at].isWhitespace()) at++
        cursor = at
        return word()
    }

    fun start(): String {
        cursor = 0
        return here()
    }

    fun end(): String {
        cursor = text.length
        return here()
    }

    private fun here(): String = text.getOrNull(cursor)?.let { say(it) } ?: "End"

    private fun word(): String {
        if (secret) return here()
        return text.substring(cursor).takeWhile { !it.isWhitespace() }.ifEmpty { "End" }
    }

    private fun say(char: Char): String = if (secret) "star" else spoken(char)

    companion object {
        private val NAMES = mapOf(
            ' ' to "space",
            '\n' to "new line",
            '!' to "exclamation",
            '"' to "quote",
            '#' to "number sign",
            '$' to "dollar",
            '%' to "percent",
            '&' to "and sign",
            '\'' to "apostrophe",
            '(' to "left paren",
            ')' to "right paren",
            '*' to "asterisk",
            '+' to "plus",
            ',' to "comma",
            '-' to "dash",
            '.' to "dot",
            '/' to "slash",
            ':' to "colon",
            ';' to "semicolon",
            '<' to "less than",
            '=' to "equals",
            '>' to "greater than",
            '?' to "question mark",
            '@' to "at sign",
            '[' to "left bracket",
            '\\' to "backslash",
            ']' to "right bracket",
            '^' to "caret",
            '_' to "underscore",
            '`' to "backquote",
            '{' to "left brace",
            '|' to "vertical bar",
            '}' to "right brace",
            '~' to "tilde",
        )

        fun spoken(char: Char): String = NAMES[char] ?: if (char.isUpperCase()) "cap $char" else char.toString()
    }
}
