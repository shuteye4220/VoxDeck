package app.gamenative.accessibility.sense

/** VoxDeck Sense's keys, for spoken help and the help screen. */
internal object SenseHelp {
    /** In the menus: what to press, and what it does. */
    val MENU_KEYS: List<Pair<String, String>> = listOf(
        "Space with 1 or Space with 4" to "Previous or next item. The keys beside the space bar work too.",
        "Enter, dot 8, or Space" to "Press the item you're on.",
        "Space with 3 or Space with 6" to "Choose one of the item's actions, like Uninstall, then press Enter to do it. On a slider, change it. In an edit box, move by character.",
        "F2 or Space with m" to "Menu of everything you can do with the item, and EchoDeck Sense's speech settings.",
        "Space with e, F4 or Backspace" to "Go back, or close a dialog or menu.",
        "F3 or Space with 4 5; Space with 1 2" to "Next or previous button, edit box or other control.",
        "Space with 2 or Space with 5" to "Previous or next heading. In an edit box, move by word.",
        "Space with l, or Space with 4 5 6" to "First or last item.",
        "Space with 1 2 6 or Space with 3 4 5" to "Back or forward eight items.",
        "A letter" to "Go to the next item starting with it. In an edit box, type it.",
        "Space with r" to "Repeat the item.",
        "Space with g" to "Read on from here. Any key stops.",
        "Space with w" to "Where am I.",
        "Dots 7 and 8" to "Stop speech.",
        "Typing" to "Use computer braille, with dot 7 for capitals. Space with d deletes the character at the cursor, and Space with 1 3 and Space with 4 6 go to the start and end.",
        "F1, or Space with z" to "These always belong to the BrailleSense. Space with z closes EchoDeck Sense.",
    )

    /** While playing a game. */
    val GAME_KEYS: List<Pair<String, String>> = listOf(
        "F2" to "Open the EchoDeck Game Menu.",
        "Space with 1, 4, 3 or 6, or the keys beside the space bar" to "Up, Down, Left and Right Arrow.",
        "Dot 8, dot 7" to "Enter, Backspace.",
        "Space with e, or F4" to "Escape.",
        "Space with 4 5, or F3; Space with 1 2" to "Tab; Shift plus Tab.",
        "Space with 7, then a key" to "Hold that key down until your next press.",
        "Space with 8" to "Let go of a held key.",
    )
}
