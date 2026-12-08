package app.gamenative.accessibility.sense

import android.graphics.Rect
import android.graphics.Region
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.AdapterView
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.TextView
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.AccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import kotlin.math.roundToInt

/** What is on the screen now, in reading order. */
internal class SenseScreen(val title: String, val items: List<SenseItem>, val webViews: List<WebView>) {

    companion object {
        /**
         * Reads a window from its root view. Compose screens are read through their semantics, the
         * same labels, states and actions Backtalk or TalkBack gets; ordinary views and web pages
         * are read in their own ways.
         */
        fun read(root: View, webItems: (WebView) -> List<SenseItem> = { emptyList() }): SenseScreen {
            val reader = Reader(webItems)
            reader.view(root)
            val items = reader.items
            val title = reader.paneTitle
                ?: items.firstOrNull { it.heading && it.label.isNotBlank() && !it.isControl }?.label
                ?: ""
            return SenseScreen(title, items, reader.webViews)
        }
    }

    private class Reader(private val webItems: (WebView) -> List<SenseItem>) {
        val items = ArrayList<SenseItem>()
        val webViews = ArrayList<WebView>()
        var paneTitle: String? = null

        fun view(view: View) {
            if (view.visibility != View.VISIBLE) return
            if (view is RootForTest) {
                val compose = ComposeReader(view)
                items += compose.items()
                if (paneTitle == null) paneTitle = compose.paneTitle
            }
            when (view) {
                is WebView -> {
                    webViews += view
                    items += webItems(view)
                }
                is EditText -> items += editText(view)
                is TextView -> textView(view)?.let { items += it }
                is ViewGroup -> {
                    if (view !is RootForTest) described(view)?.let { items += it }
                    for (i in 0 until view.childCount) view(view.getChildAt(i))
                }
                else -> described(view)?.let { items += it }
            }
        }

        private fun textView(view: TextView): SenseItem? {
            val label = view.contentDescription?.toString() ?: view.text?.toString().orEmpty()
            val press = press(view)
            if (label.isBlank() && press == null) return null
            return SenseItem(
                key = view,
                label = label,
                role = if (view is CompoundButton) "check box" else if (press != null) "button" else "",
                state = (view as? CompoundButton)?.let { if (it.isChecked) "checked" else "not checked" }.orEmpty(),
                enabled = view.isEnabled,
                activate = press,
            )
        }

        private fun described(view: View): SenseItem? {
            val label = view.contentDescription?.toString().orEmpty()
            val press = press(view) ?: return null
            return if (label.isBlank()) null else SenseItem(key = view, label = label, role = "button", enabled = view.isEnabled, activate = press)
        }

        private fun press(view: View): (() -> Boolean)? {
            val list = view.parent as? AdapterView<*>
            if (list != null) {
                val at = list.getPositionForView(view)
                return { list.performItemClick(view, at, list.getItemIdAtPosition(at)) }
            }
            return if (view.hasOnClickListeners()) ({ view.performClick() }) else null
        }

        private fun editText(view: EditText): SenseItem {
            val isSecret = view.transformationMethod is android.text.method.PasswordTransformationMethod
            val edit = object : SenseEdit {
                override val text = if (isSecret) "*".repeat(view.length()) else view.text.toString()
                override val cursor = view.selectionEnd.coerceAtLeast(0)
                override val secret = isSecret

                override fun apply(line: SenseLine, change: SenseEdit.Change): Boolean {
                    if (change != SenseEdit.Change.Cursor) view.setText(line.text)
                    view.setSelection(line.cursor.coerceAtMost(view.length()))
                    return true
                }

                override fun submit(): Boolean = false
            }
            return SenseItem(
                key = view,
                label = (view.contentDescription ?: view.hint)?.toString().orEmpty(),
                role = "edit box",
                state = editState(edit),
                enabled = view.isEnabled,
                edit = edit,
            )
        }
    }

    /** Reads one Compose window through its semantics tree. Main thread only. */
    private class ComposeReader(private val root: RootForTest) {
        var paneTitle: String? = null
            private set

        private val visible = HashSet<Int>()

        fun items(): List<SenseItem> {
            val top = root.semanticsOwner.unmergedRootSemanticsNode
            val space = Region(bounds(top))
            findVisible(top, top, space, inScroller = false)
            val out = ArrayList<SenseItem>()
            walk(top, emptyList(), insideItem = false, out)
            return joinToggleLabels(out)
        }

        // ---- What can be seen ----

        /**
         * Finds the nodes that aren't hidden behind something, working down from the front as
         * TalkBack's own Compose support does. What a scrolling column has scrolled out of sight
         * counts as visible, because it can still be read and used.
         */
        private fun findVisible(top: SemanticsNode, node: SemanticsNode, space: Region, inScroller: Boolean) {
            val config = node.config
            if (node !== top && (!node.layoutInfo.isPlaced || isHidden(config))) return
            val bounds = bounds(node)
            if (bounds.isEmpty) {
                if (!inScroller && node !== top) return
            } else if (node !== top) {
                val part = Region(bounds)
                if (!part.op(space, Region.Op.INTERSECT) && !inScroller) return
            }
            visible += node.id
            if (!config.isClearingSemantics) {
                val scrolls = inScroller || isScroller(config)
                for (child in node.children.asReversed()) findVisible(top, child, space, scrolls)
            }
            if (node !== top && !bounds.isEmpty && covers(config)) space.op(bounds, Region.Op.DIFFERENCE)
        }

        private fun isScroller(config: SemanticsConfiguration): Boolean =
            config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null ||
                config.getOrNull(SemanticsProperties.HorizontalScrollAxisRange) != null

        private fun covers(config: SemanticsConfiguration): Boolean =
            config.isMergingSemanticsOfDescendants ||
                config.getOrNull(SemanticsProperties.Text) != null ||
                config.getOrNull(SemanticsProperties.ContentDescription) != null ||
                config.getOrNull(SemanticsProperties.EditableText) != null ||
                config.getOrNull(SemanticsActions.OnClick) != null

        // By name, since Compose has been renaming this property between versions.
        private fun isHidden(config: SemanticsConfiguration): Boolean =
            config.any { (key, _) -> key.name == "InvisibleToUser" || key.name == "HideFromAccessibility" }

        private fun bounds(node: SemanticsNode): Rect {
            val r = node.boundsInRoot
            return Rect(r.left.roundToInt(), r.top.roundToInt(), r.right.roundToInt(), r.bottom.roundToInt())
        }

        // ---- Reading order ----

        private class Placed(val node: SemanticsNode, val index: Float, val top: Float, val bottom: Float, val left: Float)

        /** Top to bottom, and left to right for things side by side. */
        private fun inOrder(children: List<SemanticsNode>): List<SemanticsNode> {
            if (children.size < 2) return children
            val placed = children.map {
                val at = it.positionInRoot
                val index = it.config.getOrNull(SemanticsProperties.TraversalIndex) ?: 0f
                Placed(it, index, at.y, at.y + it.size.height, at.x)
            }.sortedWith(compareBy({ it.index }, { it.top }))

            val out = ArrayList<SemanticsNode>(placed.size)
            val row = ArrayList<Placed>()
            var rowTop = 0f
            var rowBottom = 0f
            fun endRow() {
                row.sortBy { it.left }
                row.forEach { out += it.node }
                row.clear()
            }
            for (p in placed) {
                val overlap = minOf(rowBottom, p.bottom) - maxOf(rowTop, p.top)
                val shorter = minOf(rowBottom - rowTop, p.bottom - p.top)
                val sideBySide = row.isNotEmpty() && p.index == row[0].index && shorter > 0 && overlap > shorter * 0.3f
                if (!sideBySide) {
                    endRow()
                    rowTop = p.top
                    rowBottom = p.bottom
                } else {
                    rowTop = minOf(rowTop, p.top)
                    rowBottom = maxOf(rowBottom, p.bottom)
                }
                row += p
            }
            endRow()
            return out
        }

        /** Adds an item for each thing to stop on. Inside one, only the buttons within it are separate. */
        private fun walk(node: SemanticsNode, scrollers: List<SenseScroller>, insideItem: Boolean, out: MutableList<SenseItem>) {
            for (child in inOrder(node.children)) {
                if (child.id !in visible) continue
                val config = child.config
                config.getOrNull(SemanticsProperties.PaneTitle)?.let { if (paneTitle == null && it.isNotBlank()) paneTitle = it }
                val merges = config.isMergingSemanticsOfDescendants
                if (merges || !insideItem) item(child, scrollers)?.let { out += it }
                if (config.isClearingSemantics) continue
                val inside = scroller(child)?.let { listOf(it) + scrollers } ?: scrollers
                walk(child, inside, insideItem || merges, out)
            }
        }

        // ---- One item ----

        /** An item's properties: its own first, then those of what's inside it. */
        private class Gathered {
            val labels = ArrayList<String>()
            val configs = ArrayList<SemanticsConfiguration>()

            fun <T : Any> first(get: (SemanticsConfiguration) -> T?): T? = configs.firstNotNullOfOrNull(get)

            fun has(test: (SemanticsConfiguration) -> Boolean): Boolean = configs.any(test)
        }

        private fun gather(node: SemanticsNode, into: Gathered, labelled: Boolean) {
            val config = node.config
            into.configs += config
            val description = config.getOrNull(SemanticsProperties.ContentDescription)
                ?.filter { it.isNotBlank() }?.joinToString(", ").orEmpty()
            val text = config.getOrNull(SemanticsProperties.Text)
                ?.map { it.text }?.filter { it.isNotBlank() }?.joinToString(", ").orEmpty()
            val own = description.ifEmpty { text }
            if (!labelled && own.isNotEmpty()) into.labels += own
            if (config.isClearingSemantics) return
            for (child in inOrder(node.children)) {
                if (child.id in visible && !child.config.isMergingSemanticsOfDescendants) {
                    // A description of the whole thing stands in for the text inside it.
                    gather(child, into, labelled || description.isNotEmpty())
                }
            }
        }

        private fun item(node: SemanticsNode, scrollers: List<SenseScroller>): SenseItem? {
            val g = Gathered()
            if (node.config.isMergingSemanticsOfDescendants) {
                gather(node, g, labelled = false)
            } else {
                val config = node.config
                g.configs += config
                val description = config.getOrNull(SemanticsProperties.ContentDescription)?.filter { it.isNotBlank() }.orEmpty()
                val text = config.getOrNull(SemanticsProperties.Text)?.map { it.text }?.filter { it.isNotBlank() }.orEmpty()
                g.labels.addAll(description.ifEmpty { text })
            }

            val edit = edit(g)
            val click = g.first { it.getOrNull(SemanticsActions.OnClick) }
            val toggle = g.first { it.getOrNull(SemanticsProperties.ToggleableState) }?.toString()
            val progress = g.first { it.getOrNull(SemanticsProperties.ProgressBarRangeInfo) }
            val stateText = g.first { it.getOrNull(SemanticsProperties.StateDescription) }
            if (g.labels.isEmpty() && edit == null && click?.action == null && toggle == null && progress == null && stateText == null) {
                return null
            }

            val roleName = g.first { it.getOrNull(SemanticsProperties.Role) }?.toString()
            val selected = g.first { it.getOrNull(SemanticsProperties.Selected) }
            val role = when {
                edit != null -> "edit box"
                roleName == "Button" -> "button"
                roleName == "Checkbox" -> "check box"
                roleName == "Switch" -> "switch"
                roleName == "RadioButton" -> "radio button"
                roleName == "Tab" -> "tab"
                roleName == "DropdownList" -> "drop-down list"
                toggle != null -> "check box"
                else -> ""
            }
            val states = ArrayList<String>()
            if (stateText != null) {
                states += stateText
            } else {
                when (toggle) {
                    "On" -> states += if (role == "switch") "on" else "checked"
                    "Off" -> states += if (role == "switch") "off" else "not checked"
                    "Indeterminate" -> states += "partly checked"
                }
                if (toggle == null && selected == true) states += "selected"
                if (toggle == null && selected == false && role == "radio button") states += "not selected"
            }
            val setProgress = g.first { it.getOrNull(SemanticsActions.SetProgress) }?.action
            if (progress != null) {
                val start = progress.range.start
                val size = progress.range.endInclusive - start
                if (stateText == null) {
                    states += if (size <= 0f) "in progress" else "${((progress.current - start) / size * 100).roundToInt()} percent"
                }
            }
            val adjust: ((Int) -> Boolean)? = if (progress != null && setProgress != null) {
                val size = progress.range.endInclusive - progress.range.start
                val step = if (progress.steps > 0) size / (progress.steps + 1) else size / 20f
                ({ by ->
                    setProgress((progress.current + step * by).coerceIn(progress.range.start, progress.range.endInclusive))
                })
            } else {
                null
            }
            g.first { it.getOrNull(SemanticsProperties.Error) }?.let { states += it }
            edit?.let { states += editState(it) }

            val enabled = !g.has { it.getOrNull(SemanticsProperties.Disabled) != null }
            val position = node.positionInRoot
            return SenseItem(
                key = Key(System.identityHashCode(root), node.id),
                label = g.labels.joinToString(", "),
                role = role,
                state = states.filter { it.isNotBlank() }.joinToString(", "),
                enabled = enabled,
                heading = g.has { it.getOrNull(SemanticsProperties.Heading) != null },
                live = when (g.first { it.getOrNull(SemanticsProperties.LiveRegion) }) {
                    null -> SenseItem.Live.NO
                    LiveRegionMode.Assertive -> SenseItem.Live.ASSERTIVE
                    else -> SenseItem.Live.POLITE
                },
                activateLabel = click?.label?.takeIf { it.isNotBlank() },
                activate = click?.action,
                actions = actions(g, edit),
                adjust = adjust,
                edit = edit,
                scrollers = scrollers,
                top = position.y,
                bottom = position.y + node.size.height,
            )
        }

        private data class Key(val root: Int, val node: Int)

        private fun actions(g: Gathered, edit: SenseEdit?): List<SenseAction> {
            val out = ArrayList<SenseAction>()
            g.configs.forEach { config ->
                config.getOrNull(SemanticsActions.CustomActions)?.forEach { custom -> out += SenseAction(custom.label) { custom.action() } }
            }
            fun add(name: String, get: (SemanticsConfiguration) -> AccessibilityAction<() -> Boolean>?) {
                val found = g.first(get) ?: return
                val run = found.action ?: return
                out += SenseAction(found.label?.takeIf { it.isNotBlank() } ?: name) { run() }
            }
            add("Long press") { it.getOrNull(SemanticsActions.OnLongClick) }
            add("Expand") { it.getOrNull(SemanticsActions.Expand) }
            add("Collapse") { it.getOrNull(SemanticsActions.Collapse) }
            add("Dismiss") { it.getOrNull(SemanticsActions.Dismiss) }
            if (edit != null) add("Paste") { it.getOrNull(SemanticsActions.PasteText) }
            return out
        }

        private fun edit(g: Gathered): SenseEdit? {
            val setText = g.first { it.getOrNull(SemanticsActions.SetText) }?.action ?: return null
            val shown = g.first { it.getOrNull(SemanticsProperties.EditableText) }?.text.orEmpty()
            val selection = g.first { it.getOrNull(SemanticsProperties.TextSelectionRange) }
            val setSelection = g.first { it.getOrNull(SemanticsActions.SetSelection) }?.action
            val ime = g.first { it.getOrNull(SemanticsActions.OnImeAction) }?.action
            val imeKind = g.first { it.getOrNull(SemanticsProperties.ImeAction) }?.toString()
            val isSecret = g.has { it.getOrNull(SemanticsProperties.Password) != null }
            return object : SenseEdit {
                override val text = shown
                override val cursor = (selection?.end ?: shown.length).coerceIn(0, shown.length)
                override val secret = isSecret

                override fun apply(line: SenseLine, change: SenseEdit.Change): Boolean {
                    if (change != SenseEdit.Change.Cursor && !setText(AnnotatedString(line.text))) return false
                    // Setting the text leaves the cursor at the end of it.
                    if (change == SenseEdit.Change.Cursor || line.cursor != line.text.length) {
                        setSelection?.invoke(line.cursor, line.cursor, false)
                    }
                    return true
                }

                override fun submit(): Boolean {
                    ime?.invoke()
                    return imeKind == "Search" || imeKind == "Send" || imeKind == "Go"
                }
            }
        }

        private fun scroller(node: SemanticsNode): SenseScroller? {
            val config = node.config
            // Only lists that make their entries as they're needed offer this.
            val goTo = config.getOrNull(SemanticsActions.ScrollToIndex)?.action ?: return null
            val scrollBy = config.getOrNull(SemanticsActions.ScrollBy)?.action ?: return null
            val vertical = config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)
            val range = vertical ?: config.getOrNull(SemanticsProperties.HorizontalScrollAxisRange) ?: return null
            val info = config.getOrNull(SemanticsProperties.CollectionInfo)
            val size = (if (vertical != null) node.size.height else node.size.width) * 0.8f
            return SenseScroller(
                key = Key(System.identityHashCode(root), node.id),
                canGoForward = range.value() < range.maxValue(),
                canGoBack = range.value() > 0f,
                count = info?.let { maxOf(it.rowCount, it.columnCount) } ?: -1,
                scroll = { by ->
                    val distance = if (range.reverseScrolling) -size * by else size * by
                    if (vertical != null) scrollBy(0f, distance) else scrollBy(distance, 0f)
                },
                goTo = { index -> goTo(index) },
            )
        }

        /** A check box or switch with no label of its own takes the text beside it. */
        private fun joinToggleLabels(items: List<SenseItem>): List<SenseItem> {
            val out = ArrayList<SenseItem>(items.size)
            var i = 0
            while (i < items.size) {
                val item = items[i]
                if (isUnlabelledToggle(item)) {
                    val next = items.getOrNull(i + 1)?.takeIf { isTextBeside(item, it) }
                    val before = out.lastOrNull()?.takeIf { isTextBeside(item, it) }
                    if (next != null) {
                        out += item.withLabel(next.label)
                        i += 2
                        continue
                    } else if (before != null) {
                        out.removeAt(out.lastIndex)
                        out += item.withLabel(before.label)
                        i++
                        continue
                    }
                }
                out += item
                i++
            }
            return out
        }

        private fun isUnlabelledToggle(item: SenseItem): Boolean =
            item.label.isBlank() && (item.role == "check box" || item.role == "switch" || item.role == "radio button")

        private fun isTextBeside(toggle: SenseItem, text: SenseItem): Boolean {
            if (text.isControl || text.label.isBlank()) return false
            val middle = (text.top + text.bottom) / 2
            return middle in toggle.top..toggle.bottom
        }
    }
}

internal fun editState(edit: SenseEdit): String = when {
    edit.text.isEmpty() -> "blank"
    edit.secret -> "${edit.text.length} characters"
    else -> edit.text
}
