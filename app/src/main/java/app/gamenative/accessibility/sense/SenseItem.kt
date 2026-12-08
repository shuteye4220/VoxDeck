package app.gamenative.accessibility.sense

/** One thing on the screen that can be read, as a screen reader would stop on it. */
internal class SenseItem(
    /** The same from one look at the screen to the next. */
    val key: Any,
    val label: String,
    val role: String = "",
    /** What can change about it: "checked", "40 percent", what is in an edit box. */
    val state: String = "",
    val enabled: Boolean = true,
    val heading: Boolean = false,
    val live: Live = Live.NO,
    /** What pressing it does, if the app says. */
    val activateLabel: String? = null,
    val activate: (() -> Boolean)? = null,
    val actions: List<SenseAction> = emptyList(),
    /** Changes a slider or list by one step, up or down. */
    val adjust: ((Int) -> Boolean)? = null,
    val edit: SenseEdit? = null,
    /** The long lists it is in, innermost first. */
    val scrollers: List<SenseScroller> = emptyList(),
    val top: Float = 0f,
    val bottom: Float = 0f,
) {
    enum class Live { NO, POLITE, ASSERTIVE }

    val isControl: Boolean get() = activate != null || adjust != null || edit != null

    fun spoken(): String = buildList {
        add(label.ifBlank { if (isControl) "Unlabelled" else "" })
        add(role)
        if (heading && !isControl) add("heading")
        add(state)
        if (!enabled) add("unavailable")
        if (actions.isNotEmpty() && enabled && edit == null) add("actions available")
    }.filter { it.isNotBlank() }.joinToString(", ")

    fun withLabel(label: String) = SenseItem(
        key, label, role, state, enabled, heading, live, activateLabel, activate, actions, adjust, edit, scrollers, top, bottom,
    )
}

/** One of an item's extra actions, like "Uninstall". */
internal class SenseAction(val name: String, val run: () -> Boolean)

/** An edit box. */
internal interface SenseEdit {
    val text: String
    val cursor: Int

    /** [text] is masked, so what is in the box isn't known. */
    val secret: Boolean

    /** Puts [line] in the box; [change] is how it differs from what was there. */
    fun apply(line: SenseLine, change: Change): Boolean

    /** Enter was pressed. True if that did something of its own, like searching or sending. */
    fun submit(): Boolean

    sealed interface Change {
        data class Insert(val char: Char) : Change

        data object Backspace : Change

        data object Delete : Change

        data object Clear : Change

        data object Cursor : Change
    }
}

/** A list that only holds what's on the screen, and so has to be scrolled to read on. */
internal class SenseScroller(
    val key: Any,
    val canGoForward: Boolean,
    val canGoBack: Boolean,
    /** How many entries it has, if known. */
    val count: Int,
    val scroll: (Int) -> Boolean,
    val goTo: (Int) -> Boolean,
) {
    fun canGo(by: Int): Boolean = if (by > 0) canGoForward else canGoBack
}
