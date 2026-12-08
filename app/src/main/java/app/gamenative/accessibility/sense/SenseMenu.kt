package app.gamenative.accessibility.sense

/** A menu that is only spoken, with nothing on the screen. */
internal class SenseMenu(val title: String, val entries: List<Entry>) {
    /** [run] is null for an entry that is only there to be read. */
    class Entry(
        val label: () -> String,
        /** Stays on this entry after running it, and says it again: for settings. */
        val staysOpen: Boolean = false,
        val run: (() -> Unit)? = null,
    )

    init {
        require(entries.isNotEmpty()) { "A menu needs entries" }
    }

    private var index = 0

    val current: Entry get() = entries[index]

    /** Moves, going round from either end. */
    fun move(by: Int) {
        index = Math.floorMod(index + by, entries.size)
    }

    fun first() {
        index = 0
    }

    fun last() {
        index = entries.lastIndex
    }

    /** Goes to the next entry starting with [char]; false if there is none. */
    fun jump(char: Char): Boolean {
        for (step in 1..entries.size) {
            val at = (index + step) % entries.size
            if (entries[at].label().startsWith(char, ignoreCase = true)) {
                index = at
                return true
            }
        }
        return false
    }

    fun spoken(): String = "${current.label()}, ${index + 1} of ${entries.size}"

    fun opening(): String = "$title. ${spoken()}"
}
