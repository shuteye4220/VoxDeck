package app.gamenative.accessibility.sense

import android.app.Activity
import android.app.Application
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.inspector.WindowInspector
import android.webkit.WebView
import app.gamenative.PluviaApp
import app.gamenative.accessibility.input.BrailleSenseBridge
import app.gamenative.accessibility.speech.VoxDeckSpeechRouter
import java.util.Locale
import java.util.WeakHashMap
import timber.log.Timber

/**
 * VoxDeck Sense's own screen reader, for the BrailleSense.
 *
 * HIMS's screen reader leaves an app named com.extra.han.* alone, which is what lets games have the
 * keyboard, but it also leaves the app's menus silent. So this reads them: it looks at whatever
 * VoxDeck window is in front ([SenseScreen]), moves through it with the BrailleSense's usual keys
 * ([SenseKeys]) and speaks with the Android voice. While a game has the keyboard it stays out of
 * the way and passes the keys to [BrailleSenseBridge].
 *
 * Everything here runs on the main thread.
 */
object SenseReader {
    private const val TICK_MS = 120L
    private const val REFRESH_MS = 250L
    private const val IDLE_REFRESH_MS = 1500L
    private const val UNFOCUSED_TICKS = 3 // windows changing over have no focus for a moment
    private const val SETTLE_MS = 450L
    private const val SCROLL_POLL_MS = 60L
    private const val SCROLL_WAIT_MS = 900L
    private const val MAX_SCROLLS = 30
    private const val PAGE = 8
    private const val RECENT_MS = 2500L
    private const val PROGRESS_MS = 4000L
    private const val EDIT_MS = 1500L

    // Replaced in tests.
    internal var speaker: (String, Boolean) -> Unit = { text, interrupt ->
        VoxDeckSpeechRouter.speak(text, interrupt = interrupt, recordHistory = false)
    }
    internal var voiceReady: () -> Boolean = { VoxDeckSpeechRouter.isVoiceReady }
    internal var findFront: () -> View? = ::frontWindow

    private val main = Handler(Looper.getMainLooper())
    private var activity: Activity? = null
    private var unfocused = 0
    private var welcomed = false

    // The window being read, and where in it.
    private var top: View? = null
    private var title = ""
    private var items: List<SenseItem> = emptyList()
    private var index = 0
    private val placeIn = WeakHashMap<View, Any>()
    private var lostAt = 0L // when the item being read went away; 0 if it's there
    private var lostKeys: Set<Any> = emptySet()
    private var announcePending = false
    private var isReturning = false // to a window read before

    // Looking again only when something has been drawn.
    private val watched = WeakHashMap<View, Boolean>()
    private var dirty = true
    private var refreshedAt = 0L

    private var menu: SenseMenu? = null
    private var action = 0 // 0 is pressing the item; the rest are its actions
    private var actedAt = 0L
    private var changeSaidAt = 0L
    private val liveText = HashMap<Any, String>()
    private var lastLive = ""
    private var lastLiveAt = 0L
    private var reading = 0 // counts up to cancel reading on
    private var isReadingOn = false
    private var scrolling: Runnable? = null

    // The edit box being typed in. A password's characters are kept only while its screen is.
    private var line: SenseLine? = null
    private var lineKey: Any? = null
    private var lineAt = 0L
    private val secrets = HashMap<Any, SenseLine>()

    private val webs = HashMap<WebView, SenseWeb>()
    private var playingWeb: SenseWeb? = null
    private var screenWebs: List<WebView> = emptyList()

    fun install(app: Application) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        SenseKeyHub.onKey = ::onKey
        VoxDeckSpeechRouter.onVoiceReady = { main.post { if (activity != null) announceScreen(full = true) } }
        app.registerActivityLifecycleCallbacks(
            object : Application.ActivityLifecycleCallbacks {
                override fun onActivityResumed(activity: Activity) = resumed(activity)

                override fun onActivityPaused(activity: Activity) = paused(activity)

                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

                override fun onActivityStarted(activity: Activity) = Unit

                override fun onActivityStopped(activity: Activity) = Unit

                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

                override fun onActivityDestroyed(activity: Activity) = Unit
            },
        )
    }

    internal fun resumed(next: Activity) {
        activity = next
        unfocused = 0
        dirty = true
        main.removeCallbacks(tick)
        main.post(tick)
    }

    internal fun paused(old: Activity) {
        if (activity !== old) return
        // The keys first: whatever comes next needs them.
        SenseKeyHub.release()
        main.removeCallbacks(tick)
        activity = null
        menu = null
        stopReadingOn()
        stopScrolling()
        forgetScreen()
    }

    /** Lets go of the screen, so one that has closed isn't kept in memory. */
    private fun forgetScreen() {
        forgetEdits()
        top = null
        items = emptyList()
        screenWebs = emptyList()
        webs.clear()
        playingWeb = null
        liveText.clear()
    }

    private val tick: Runnable = object : Runnable {
        override fun run() {
            if (activity == null) return
            safely { look() }
            main.postDelayed(this, TICK_MS)
        }
    }

    /** A screen caught halfway through changing must never bring VoxDeck down. */
    private inline fun safely(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            Timber.e(e, "[Sense] Reading the screen failed")
        }
    }

    // ---- Looking at the screen ----

    private fun look() {
        val front = findFront()
        if (front == null) {
            // Something of the BrailleSense's is over VoxDeck, and needs the keys.
            if (++unfocused >= UNFOCUSED_TICKS) SenseKeyHub.release()
            return
        }
        unfocused = 0
        SenseKeyHub.hold()

        val inGame = front === activity?.window?.decorView && BrailleSenseBridge.wantsKeys()
        if (inGame) {
            SenseKeyHub.forGame = true
            if (top != null) {
                stopReadingOn()
                stopScrolling()
                menu = null
                forgetScreen()
            }
            return
        }
        playingWeb = if (menu == null) screenWebs.firstNotNullOfOrNull { webs[it]?.takeIf(::isPlaying) } else null
        SenseKeyHub.forGame = playingWeb != null

        watch(front)
        val now = SystemClock.uptimeMillis()
        val due = now - refreshedAt >= (if (dirty) REFRESH_MS else IDLE_REFRESH_MS)
        if (front !== top || (due && scrolling == null)) refresh(front)
        screenWebs.forEach { webs[it]?.refresh() }
    }

    /** The VoxDeck window the user is in: the main one, or a dialog or menu over it. */
    private fun frontWindow(): View? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return WindowInspector.getGlobalWindowViews().lastOrNull { it.hasWindowFocus() && it.isAttachedToWindow }
    }

    private fun watch(window: View) {
        if (watched.put(window, true) != null) return
        dirty = true
        window.viewTreeObserver.addOnDrawListener(ViewTreeObserver.OnDrawListener { dirty = true })
    }

    private fun readWeb(view: WebView): List<SenseItem> = webFor(view).items

    private fun webFor(view: WebView): SenseWeb = webs.getOrPut(view) { SenseWeb(view) { dirty = true } }

    /** Whether keys go to the page: from the start for a whole game that runs as one. */
    private fun isPlaying(web: SenseWeb): Boolean = web.wantsPlay ?: (web.view === PluviaApp.activeWebView)

    private fun refresh(window: View) {
        dirty = false
        refreshedAt = SystemClock.uptimeMillis()
        val screen = SenseScreen.read(window, ::readWeb)
        screenWebs = screen.webViews
        webs.keys.retainAll { it.isAttachedToWindow }
        val before = items.getOrNull(index)
        val beforeKeys = items.map { it.key }
        val isNewWindow = top !== window
        items = screen.items
        title = screen.title
        top = window
        sayLive(isNewWindow)

        if (isNewWindow) {
            menu = null
            action = 0
            lostAt = 0
            stopReadingOn()
            stopScrolling()
            forgetEdits()
            val place = placeIn[window]?.let { key -> items.indexOfFirst { it.key == key } } ?: -1
            index = place.coerceAtLeast(0)
            isReturning = place >= 0
            announcePending = true
        }
        if (announcePending) {
            // Screens can open empty and fill in a moment later.
            if (items.isNotEmpty()) {
                announcePending = false
                // A dialog asking for text opens ready to type.
                val box = items.indexOfFirst { it.edit != null && it.enabled }
                if (!isReturning && isDialog() && box >= 0) index = box
                announceScreen(full = !isReturning)
                isReturning = false
            }
            return
        }
        if (items.isEmpty()) {
            index = 0
            announcePending = true
            return
        }
        follow(before, beforeKeys)
    }

    /** Keeps to the item being read as the screen changes around it. */
    private fun follow(before: SenseItem?, beforeKeys: List<Any>) {
        if (before == null) {
            index = 0
            announceScreen(full = true)
            return
        }
        val now = SystemClock.uptimeMillis()
        if (lostAt == 0L) {
            val at = find(before)
            if (at >= 0) {
                index = at
                sayChange(before, items[at])
                return
            }
            // Gone. Give the new screen a moment to finish appearing.
            lostAt = now
            lostKeys = beforeKeys.toSet()
            action = 0
        }
        index = index.coerceIn(0, items.lastIndex)
        dirty = true
        if (now - lostAt < SETTLE_MS) return
        lostAt = 0
        val kept = items.count { it.key in lostKeys }
        if (kept * 5 < items.size * 2) {
            index = 0
            forgetEdits()
            announceScreen(full = true)
        } else {
            remember()
            say(items[index].spoken(), interrupt = false)
        }
        lostKeys = emptySet()
    }

    /** Where an item seen before is now; the same thing redrawn counts. */
    private fun find(item: SenseItem): Int {
        val same = items.indexOfFirst { it.key == item.key }
        if (same >= 0 || item.label.isBlank()) return same
        return items.indices
            .filter { items[it].label == item.label && items[it].role == item.role }
            .minByOrNull { kotlin.math.abs(it - index) } ?: -1
    }

    private fun sayChange(before: SenseItem, after: SenseItem) {
        if (after.edit != null || after.live != SenseItem.Live.NO) return
        val now = SystemClock.uptimeMillis()
        val recent = now - actedAt < RECENT_MS
        if (!recent && now - changeSaidAt < PROGRESS_MS) return
        val said = when {
            after.state != before.state && after.state.isNotBlank() -> after.state
            after.label != before.label && recent -> after.label
            else -> return
        }
        changeSaidAt = now
        say(said, interrupt = false)
    }

    /** Says what a screen announces by itself, such as how a download is going. */
    private fun sayLive(isNewWindow: Boolean) {
        val now = SystemClock.uptimeMillis()
        for (item in items) {
            if (item.live == SenseItem.Live.NO) continue
            val text = listOf(item.label, item.state).filter { it.isNotBlank() }.joinToString(", ")
            if (text.isBlank() || liveText.put(item.key, text) == text || isNewWindow) continue
            if (text == lastLive && now - lastLiveAt < PROGRESS_MS) continue
            lastLive = text
            lastLiveAt = now
            say(text, interrupt = item.live == SenseItem.Live.ASSERTIVE)
        }
        if (liveText.size > 200) liveText.clear()
        for (view in screenWebs) {
            val web = webs[view] ?: continue
            while (true) say(web.announcements.removeFirstOrNull() ?: break, interrupt = false)
        }
    }

    private fun isDialog(): Boolean = top !== activity?.window?.decorView

    /** Says what screen this is and the first thing to know about it. */
    private fun announceScreen(full: Boolean) {
        if (!voiceReady()) return // said once it is
        val item = items.getOrNull(index)
        val parts = ArrayList<String>()
        if (!welcomed) {
            welcomed = true
            parts += "EchoDeck Sense. Press Space with h for help."
        }
        if (full) {
            // What a dialog says before the box to type in. Its own title is often only "dialog".
            val before = if (isDialog()) items.take(index).filter { !it.isControl }.take(4).map { it.spoken() } else emptyList()
            if (before.isEmpty() && title.isNotBlank() && title != item?.label) parts += title
            parts += before
            item?.let { parts += it.spoken() }
            // In a dialog, go on and read the question it's asking.
            if (isDialog()) {
                items.drop(index + 1).takeWhile { !it.isControl }.take(4).forEach { parts += it.spoken() }
            }
        } else {
            item?.let { parts += it.spoken() }
        }
        remember()
        say(parts.joinToString(". ").take(800), interrupt = false)
    }

    // ---- Keys ----

    internal fun onKey(key: SenseKey) {
        val web = playingWeb
        if (SenseKeyHub.forGame && web == null) {
            BrailleSenseBridge.onKey(key.keyCode, key.meta, key.chord)
            return
        }
        if (web != null) {
            if (key.chord == SenseKeys.F2) openMenu() else web.press(key.keyCode, key.meta)
            return
        }
        val input = SenseKeys.decode(key) ?: return
        val wasReadingOn = isReadingOn
        stopReadingOn()
        menu?.let {
            menuKey(it, input)
            return
        }
        stopScrolling()
        val window = findFront() ?: return
        lostAt = 0
        refresh(window)
        lostAt = 0 // if the item has just gone, carry on from where it was
        val item = items.getOrNull(index)
        val edit = item?.edit?.takeIf { item.enabled }
        when (input) {
            is SenseInput.Typed -> if (edit != null) type(item, edit, input.char) else jump(input.char)
            SenseInput.Space -> if (edit != null) type(item, edit, ' ') else press()
            SenseInput.Enter -> if (edit != null) submit(edit) else press()
            SenseInput.Backspace -> if (edit != null) change(item, edit, SenseEdit.Change.Backspace) { it.backspace() } else goBack()
            is SenseInput.Command -> {
                if (wasReadingOn && input.command == SenseCommand.SILENCE) return
                command(input.command, item, edit)
            }
        }
    }

    private fun command(command: SenseCommand, item: SenseItem?, edit: SenseEdit?) {
        when (command) {
            SenseCommand.PREVIOUS -> move(-1)
            SenseCommand.NEXT -> move(1)
            SenseCommand.LEFT -> if (edit != null) cursor(item!!, edit) { it.left() } else sideways(-1, item)
            SenseCommand.RIGHT -> if (edit != null) cursor(item!!, edit) { it.right() } else sideways(1, item)
            SenseCommand.PREVIOUS_HEADING -> if (edit != null) cursor(item!!, edit) { it.wordLeft() } else move(-1, "heading") { it.heading }
            SenseCommand.NEXT_HEADING -> if (edit != null) cursor(item!!, edit) { it.wordRight() } else move(1, "heading") { it.heading }
            SenseCommand.LINE_START -> if (edit != null) cursor(item!!, edit) { it.start() } else goToEnd(first = true)
            SenseCommand.LINE_END -> if (edit != null) cursor(item!!, edit) { it.end() } else goToEnd(first = false)
            SenseCommand.FIRST -> goToEnd(first = true)
            SenseCommand.LAST -> goToEnd(first = false)
            SenseCommand.PAGE_UP -> page(-1)
            SenseCommand.PAGE_DOWN -> page(1)
            SenseCommand.PREVIOUS_CONTROL -> move(-1, "control") { it.isControl }
            SenseCommand.NEXT_CONTROL -> move(1, "control") { it.isControl }
            SenseCommand.BACK -> goBack()
            SenseCommand.MENU -> openMenu()
            SenseCommand.REPEAT -> sayItem()
            SenseCommand.READ_ON -> readOn()
            SenseCommand.WHERE -> {
                val place = if (items.isEmpty()) "Nothing to read here" else "Item ${index + 1} of ${items.size}"
                say(listOf(title, place, item?.spoken().orEmpty()).filter { it.isNotBlank() }.joinToString(". "))
            }
            SenseCommand.HELP -> openHelp()
            SenseCommand.SILENCE -> VoxDeckSpeechRouter.stop()
            SenseCommand.DELETE -> if (edit != null) change(item!!, edit, SenseEdit.Change.Delete) { it.delete() }
        }
    }

    // ---- Moving ----

    private fun goTo(at: Int) {
        index = at
        action = 0
        remember()
        sayItem()
    }

    private fun remember() {
        val window = top ?: return
        items.getOrNull(index)?.let { placeIn[window] = it.key }
    }

    private fun sayItem() {
        say(items.getOrNull(index)?.spoken() ?: "Nothing to read here")
    }

    private fun move(by: Int, kind: String = "", scrolls: Int = 0, match: (SenseItem) -> Boolean = { true }) {
        val here = items.getOrNull(index)
        var at = index + by
        while (at in items.indices && !match(items[at])) at += by
        val target = items.getOrNull(at)
        // Before leaving a long list, bring up more of it.
        val list = here?.scrollers?.firstOrNull { list ->
            list.canGo(by) && (target == null || target.scrollers.none { it.key == list.key })
        }
        if (here != null && list != null && scrolls < MAX_SCROLLS && list.scroll(by)) {
            awaitScroll(list, here, by, kind, scrolls, match)
            return
        }
        when {
            target != null -> goTo(at)
            kind.isNotEmpty() -> say(if (by > 0) "No more ${kind}s" else "No earlier $kind")
            else -> say((if (by > 0) "Bottom. " else "Top. ") + here?.spoken().orEmpty())
        }
    }

    /** Waits for a list that was told to scroll to bring up something new, then goes to it. */
    private fun awaitScroll(list: SenseScroller, here: SenseItem, by: Int, kind: String, scrolls: Int, match: (SenseItem) -> Boolean) {
        stopScrolling()
        val window = top ?: return
        val had = items.filter { item -> item.scrollers.any { it.key == list.key } }.map { it.key }.toSet()
        val deadline = SystemClock.uptimeMillis() + SCROLL_WAIT_MS
        val poll = object : Runnable {
            override fun run() = safely { look() }

            private fun look() {
                if (scrolling !== this || top !== window) return
                val screen = SenseScreen.read(window, ::readWeb)
                val inList = screen.items.indices.filter { i -> screen.items[i].scrollers.any { it.key == list.key } }
                val fresh = inList.filter { screen.items[it].key !in had }
                val late = SystemClock.uptimeMillis() >= deadline
                if (fresh.isEmpty() && !late) {
                    main.postDelayed(this, SCROLL_POLL_MS)
                    return
                }
                scrolling = null
                items = screen.items
                val at = items.indexOfFirst { it.key == here.key }
                if (fresh.isEmpty()) {
                    // It didn't scroll after all: carry on past it.
                    if (at >= 0) index = at
                    move(by, kind, MAX_SCROLLS, match)
                    return
                }
                val next = if (by > 0) fresh.first() else fresh.last()
                if (match(items[next])) {
                    goTo(next)
                } else {
                    index = next
                    move(by, kind, scrolls + 1, match)
                }
            }
        }
        scrolling = poll
        main.postDelayed(poll, SCROLL_POLL_MS)
    }

    private fun stopScrolling() {
        scrolling?.let { main.removeCallbacks(it) }
        scrolling = null
    }

    private fun page(by: Int) {
        val at = (index + by * PAGE).coerceIn(0, items.lastIndex.coerceAtLeast(0))
        if (at == index || items.isEmpty()) move(by) else goTo(at)
    }

    private fun goToEnd(first: Boolean) {
        if (items.isEmpty()) return sayItem()
        val at = if (first) 0 else items.lastIndex
        val list = items[at].scrollers.firstOrNull { it.canGo(if (first) -1 else 1) }
        val to = if (first) 0 else (list?.count ?: 0) - 1
        if (list != null && to >= 0 && runCatching { list.goTo(to) }.getOrDefault(false)) {
            main.postDelayed(
                {
                    val window = top
                    if (window != null && menu == null) {
                        safely {
                            items = SenseScreen.read(window, ::readWeb).items
                            if (items.isNotEmpty()) goTo(if (first) 0 else items.lastIndex)
                        }
                    }
                },
                SETTLE_MS,
            )
        } else {
            goTo(at)
        }
    }

    /** Goes to the next item starting with a letter. */
    private fun jump(char: Char) {
        for (step in 1..items.size) {
            val at = (index + step) % items.size
            if (items[at].label.startsWith(char, ignoreCase = true)) return goTo(at)
        }
        say("Nothing starting with ${SenseLine.spoken(char)}")
    }

    private fun readOn() {
        if (items.isEmpty()) return sayItem()
        isReadingOn = true
        val mine = ++reading
        fun next() {
            if (mine != reading || menu != null || items.isEmpty()) return
            val spoken = items[index].spoken()
            VoxDeckSpeechRouter.speakThen(spoken) {
                if (mine == reading) {
                    if (index < items.lastIndex) {
                        index++
                        action = 0
                        remember()
                        next()
                    } else {
                        isReadingOn = false
                    }
                }
            }
        }
        next()
    }

    private fun stopReadingOn() {
        reading++
        if (isReadingOn) {
            isReadingOn = false
            VoxDeckSpeechRouter.stop()
        }
    }

    // ---- Doing things ----

    private fun press() {
        val item = items.getOrNull(index) ?: return sayItem()
        if (!item.enabled) return say("Unavailable")
        val chosen = item.actions.getOrNull(action - 1)
        val run = chosen?.run ?: item.activate ?: return say(item.spoken())
        action = 0
        perform(run)
    }

    private fun perform(run: () -> Boolean) {
        VoxDeckSpeechRouter.stop()
        actedAt = SystemClock.uptimeMillis()
        dirty = true
        try {
            run()
        } catch (e: Exception) {
            Timber.e(e, "[Sense] Action failed")
            say("That didn't work")
        }
    }

    /** Space with 3 and 6: change a slider, or choose one of the item's actions. */
    private fun sideways(by: Int, item: SenseItem?) {
        if (item == null) return sayItem()
        val adjust = item.adjust
        if (adjust != null && item.enabled) {
            actedAt = SystemClock.uptimeMillis()
            dirty = true
            adjust(by)
            return
        }
        if (item.actions.isEmpty() || !item.enabled) return say("No actions")
        val names = listOf(item.activateLabel ?: "Press") + item.actions.map { it.name }
        action = Math.floorMod(action + by, names.size)
        say(names[action])
    }

    private fun goBack() {
        val window = findFront() ?: return
        VoxDeckSpeechRouter.stop()
        actedAt = SystemClock.uptimeMillis()
        dirty = true
        val now = SystemClock.uptimeMillis()
        window.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0))
        window.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK, 0))
    }

    // ---- Editing ----

    private fun type(item: SenseItem, edit: SenseEdit, char: Char) =
        change(item, edit, SenseEdit.Change.Insert(char)) { it.insert(char) }

    private fun cursor(item: SenseItem, edit: SenseEdit, act: (SenseLine) -> String?) =
        change(item, edit, SenseEdit.Change.Cursor, act)

    private fun change(item: SenseItem, edit: SenseEdit, change: SenseEdit.Change, act: (SenseLine) -> String?) {
        val text = lineFor(item, edit)
        val said = act(text)
        if (said == null) {
            say(if (text.text.isEmpty()) "Blank" else if (text.cursor == 0) "Start" else "End")
            // A password box filled in some other way: Backspace empties it.
            if (edit.secret && edit.text.isNotEmpty() && text.text.isEmpty()) edit.apply(text, SenseEdit.Change.Clear)
            return
        }
        lineAt = SystemClock.uptimeMillis()
        dirty = true
        if (!edit.apply(text, change)) return say("Can't change this")
        say(said)
    }

    /**
     * The text being edited. Between quick presses the box may not have caught up with the last
     * one, so what was typed is kept rather than read back. A password can't be read back at all.
     */
    private fun lineFor(item: SenseItem, edit: SenseEdit): SenseLine {
        if (edit.secret) return secrets.getOrPut(item.key) { SenseLine("", 0, secret = true) }
        val kept = line
        if (kept != null && lineKey == item.key && SystemClock.uptimeMillis() - lineAt < EDIT_MS) return kept
        return SenseLine(edit.text, edit.cursor).also {
            line = it
            lineKey = item.key
        }
    }

    private fun submit(edit: SenseEdit) {
        VoxDeckSpeechRouter.stop()
        actedAt = SystemClock.uptimeMillis()
        dirty = true
        if (!edit.submit()) move(1, "control") { it.isControl }
    }

    private fun forgetEdits() {
        line = null
        lineKey = null
        secrets.clear()
    }

    // ---- Spoken menus ----

    private fun open(next: SenseMenu) {
        stopScrolling()
        SenseKeyHub.forGame = false
        playingWeb = null
        menu = next
        say(next.opening())
    }

    private fun menuKey(open: SenseMenu, input: SenseInput) {
        when (input) {
            SenseInput.Enter, SenseInput.Space -> {
                val entry = open.current
                val run = entry.run ?: return say(open.spoken())
                if (entry.staysOpen) {
                    run()
                    say(open.spoken())
                } else {
                    menu = null
                    perform {
                        run()
                        true
                    }
                }
                return
            }
            SenseInput.Backspace -> return closeMenu()
            is SenseInput.Typed -> if (!open.jump(input.char)) return say("Nothing starting with ${SenseLine.spoken(input.char)}")
            is SenseInput.Command -> when (input.command) {
                SenseCommand.PREVIOUS, SenseCommand.LEFT, SenseCommand.PREVIOUS_CONTROL -> open.move(-1)
                SenseCommand.NEXT, SenseCommand.RIGHT, SenseCommand.NEXT_CONTROL -> open.move(1)
                SenseCommand.FIRST, SenseCommand.LINE_START -> open.first()
                SenseCommand.LAST, SenseCommand.LINE_END -> open.last()
                SenseCommand.BACK, SenseCommand.MENU -> return closeMenu()
                SenseCommand.SILENCE -> return VoxDeckSpeechRouter.stop()
                else -> Unit
            }
        }
        say(open.spoken())
    }

    private fun closeMenu() {
        menu = null
        sayItem()
    }

    /** Everything to do with the item, then VoxDeck Sense's own settings. */
    private fun openMenu() {
        val item = items.getOrNull(index)
        val entries = ArrayList<SenseMenu.Entry>()
        if (item != null && item.enabled) {
            item.activate?.let { run -> entries += SenseMenu.Entry({ item.activateLabel ?: "Press" }) { run() } }
            item.actions.forEach { act -> entries += SenseMenu.Entry({ act.name }) { act.run() } }
            item.edit?.let { box -> entries += SenseMenu.Entry({ "Clear text" }) { clear(item, box) } }
        }
        if (items.isNotEmpty()) entries += SenseMenu.Entry({ "Read on from here" }) { readOn() }
        screenWebs.firstOrNull()?.let { view ->
            val web = webFor(view)
            entries += SenseMenu.Entry({ if (isPlaying(web)) "Read the page instead of playing" else "Play: send keys to the page" }) {
                val play = !isPlaying(web)
                web.wantsPlay = play
                say(if (play) "Keys go to the page. F2 opens this menu." else "Reading the page")
            }
        }
        entries += SenseMenu.Entry({ "Speak faster, now ${rate()}" }, staysOpen = true) { changeRate(0.1f) }
        entries += SenseMenu.Entry({ "Speak slower, now ${rate()}" }, staysOpen = true) { changeRate(-0.1f) }
        entries += SenseMenu.Entry({ "Go back" }) { goBack() }
        entries += SenseMenu.Entry({ "Help" }) { openHelp() }
        val name = item?.label?.take(60).orEmpty()
        open(SenseMenu(if (name.isBlank()) "Menu" else "Menu for $name", entries))
    }

    private fun clear(item: SenseItem, box: SenseEdit) {
        secrets.remove(item.key)
        line = null
        dirty = true
        box.apply(SenseLine("", 0, box.secret), SenseEdit.Change.Clear)
        say("Cleared")
    }

    private fun rate(): String = String.format(Locale.US, "%.1f", VoxDeckSpeechRouter.speechRate)

    private fun changeRate(by: Float) {
        val context = activity ?: return
        VoxDeckSpeechRouter.setSavedSpeechRate(context, VoxDeckSpeechRouter.speechRate + by)
    }

    private fun openHelp() {
        val keys = SenseHelp.MENU_KEYS + SenseHelp.GAME_KEYS.map { (key, what) -> "In a game, $key" to what }
        open(SenseMenu("Help", keys.map { (key, what) -> SenseMenu.Entry({ "$key: $what" }) }))
    }

    private fun say(text: String, interrupt: Boolean = true) {
        if (text.isBlank()) return
        speaker(text, interrupt)
    }
}
