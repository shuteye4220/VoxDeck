package app.gamenative.accessibility.sense

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

/**
 * Reads a web page, for sign-in pages and browser games. A script run in the page lists what's
 * on it; what it sends back is only ever treated as text to read. Pages inside the page from
 * another site, like some "I'm not a robot" checks, can't be read this way.
 *
 * A password's characters are never sent back, only how many there are.
 */
internal class SenseWeb(val view: WebView, private val onChanged: () -> Unit) {
    var items: List<SenseItem> = emptyList()
        private set

    /** Things the page has announced since last asked. */
    val announcements = ArrayDeque<String>()

    /** Send every key to the page, for playing a game in it. Null until the user chooses. */
    var wantsPlay: Boolean? = null

    private val main = Handler(Looper.getMainLooper())
    private var askedAt = 0L
    private var asking = false
    private var last = ""

    /** Looks at the page again, if it hasn't been for a little while. The answer comes later. */
    fun refresh(force: Boolean = false) {
        val now = SystemClock.uptimeMillis()
        // An answer can be lost when the page changes.
        if (asking && now - askedAt < LOST_MS) return
        if (!force && now - askedAt < REFRESH_MS) return
        asking = true
        askedAt = now
        run(SNAPSHOT) { answer ->
            asking = false
            if (answer != null) read(answer)
        }
    }

    private fun run(script: String, then: (String?) -> Unit = {}) {
        try {
            view.evaluateJavascript(script) { then(it) }
        } catch (e: IllegalStateException) {
            asking = false // the page has been closed
        }
    }

    private fun read(answer: String) {
        if (answer.length > MAX_ANSWER) return
        val json = try {
            // evaluateJavascript wraps the script's own JSON text in a JSON string.
            JSONObject(JSONTokener(answer).nextValue() as? String ?: return)
        } catch (e: JSONException) {
            return
        }
        json.optJSONArray("live")?.let { live ->
            for (i in 0 until live.length()) announcements += live.optString(i)
        }
        val list = json.optJSONArray("items") ?: JSONArray()
        val text = list.toString()
        if (text != last) {
            last = text
            items = (0 until list.length()).mapNotNull { list.optJSONObject(it)?.let(::item) }
        }
        onChanged()
    }

    private data class Key(val view: Int, val id: String)

    private fun item(json: JSONObject): SenseItem {
        val id = json.optString("id")
        val kind = json.optString("kind")
        val disabled = json.optBoolean("disabled")
        val edit = if (kind == "edit") WebEdit(id, json) else null
        return SenseItem(
            key = Key(System.identityHashCode(view), id),
            label = json.optString("label"),
            role = when (kind) {
                "edit" -> "edit box"
                "check" -> "check box"
                "radio" -> "radio button"
                "button", "link" -> kind
                "list" -> "list box"
                else -> ""
            },
            state = edit?.let { editState(it) } ?: json.optString("state"),
            enabled = !disabled,
            heading = json.optBoolean("heading"),
            activate = if (kind == "text" || edit != null) null else ({ call("press", id); true }),
            adjust = if (kind == "list") ({ by -> call("step", id, by.toString()); true }) else null,
            edit = edit,
        )
    }

    private inner class WebEdit(private val id: String, json: JSONObject) : SenseEdit {
        override val secret = json.optBoolean("secret")
        override val text = if (secret) "*".repeat(json.optInt("length").coerceIn(0, 200)) else json.optString("value")
        override val cursor = json.optInt("cursor", text.length).coerceIn(0, text.length)

        override fun apply(line: SenseLine, change: SenseEdit.Change): Boolean {
            when (change) {
                is SenseEdit.Change.Insert -> call("insert", id, change.char.toString())
                SenseEdit.Change.Backspace -> call("erase", id, "delete")
                SenseEdit.Change.Delete -> call("erase", id, "forwardDelete")
                SenseEdit.Change.Clear -> call("clear", id)
                SenseEdit.Change.Cursor -> call("cursor", id, line.cursor.toString())
            }
            return true
        }

        override fun submit(): Boolean {
            run("window.__voxSense&&window.__voxSense.focus(${JSONObject.quote(id)})") {
                press(KeyEvent.KEYCODE_ENTER, 0)
                refreshSoon()
            }
            return true
        }
    }

    private fun call(name: String, vararg args: String) {
        val quoted = args.joinToString(",") { JSONObject.quote(it) }
        run("window.__voxSense&&window.__voxSense.$name($quoted)") { refreshSoon() }
    }

    private fun refreshSoon() {
        main.postDelayed({ refresh(force = true) }, 150)
    }

    /** Presses a key in the page, as a keyboard would. */
    fun press(keyCode: Int, meta: Int) {
        if (keyCode <= 0) return
        view.requestFocus()
        val now = SystemClock.uptimeMillis()
        view.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, meta))
        main.postDelayed(
            {
                val up = SystemClock.uptimeMillis()
                view.dispatchKeyEvent(KeyEvent(now, up, KeyEvent.ACTION_UP, keyCode, 0, meta))
            },
            TAP_MS,
        )
    }

    companion object {
        private const val REFRESH_MS = 800L
        private const val LOST_MS = 4000L
        private const val TAP_MS = 55L
        private const val MAX_ANSWER = 600_000

        internal val SNAPSHOT = """
(function() {
  try {
    var S = window.__voxSense;
    if (!S) {
      S = { next: 1, els: {}, live: [] };
      Object.defineProperty(window, '__voxSense', { value: S });
      var tidy = function(t) { return String(t || '').replace(/\s+/g, ' ').trim(); };
      S.tidy = tidy;
      S.id = function(el) {
        if (!el.__voxId) { el.__voxId = 'e' + (S.next++); }
        S.els[el.__voxId] = el;
        return el.__voxId;
      };
      var get = function(id) { var el = S.els[id]; return el && el.isConnected ? el : null; };
      var tell = function(el) {
        el.dispatchEvent(new Event('input', { bubbles: true }));
        el.dispatchEvent(new Event('change', { bubbles: true }));
      };
      S.focus = function(id) { var el = get(id); if (el && document.activeElement !== el) { el.focus(); } return el; };
      S.press = function(id) { var el = S.focus(id); if (el) { el.click(); } };
      S.step = function(id, by) {
        var el = S.focus(id); if (!el || !el.options) { return; }
        var to = el.selectedIndex + Number(by);
        if (to >= 0 && to < el.options.length) { el.selectedIndex = to; tell(el); }
      };
      S.insert = function(id, text) { if (S.focus(id)) { document.execCommand('insertText', false, text); } };
      S.erase = function(id, how) { if (S.focus(id)) { document.execCommand(how, false); } };
      S.clear = function(id) { if (S.focus(id)) { document.execCommand('selectAll', false); document.execCommand('delete', false); } };
      S.cursor = function(id, at) { var el = S.focus(id); try { el.setSelectionRange(Number(at), Number(at)); } catch (e) {} };
      try {
        new MutationObserver(function(changes) {
          changes.forEach(function(c) {
            var el = c.target.nodeType === 1 ? c.target : c.target.parentElement;
            if (!el || !el.closest) { return; }
            var area = el.closest('[aria-live=polite],[aria-live=assertive],[role=alert],[role=status],[role=log]');
            if (!area) { return; }
            var said = '';
            if (c.addedNodes && c.addedNodes.length) { c.addedNodes.forEach(function(n) { said += ' ' + (n.textContent || ''); }); }
            else if (c.type === 'characterData') { said = c.target.textContent; }
            said = tidy(said).slice(0, 500);
            if (said && S.live.length < 20 && S.live[S.live.length - 1] !== said) { S.live.push(said); }
          });
        }).observe(document.documentElement, { childList: true, subtree: true, characterData: true });
      } catch (e) {}
    }
    var tidy = S.tidy, items = [], buffer = '', bufferHead = false, MAX = 400;
    S.els = {};
    var flush = function(owner) {
      var t = tidy(buffer); buffer = '';
      if (t && items.length < MAX) { items.push({ id: S.id(owner) + 't' + items.length, kind: 'text', label: t.slice(0, 1000), heading: bufferHead }); }
    };
    var name = function(el) {
      var doc = el.ownerDocument, t = el.getAttribute('aria-label');
      if (!tidy(t) && el.getAttribute('aria-labelledby')) {
        t = el.getAttribute('aria-labelledby').split(/\s+/).map(function(i) { var l = doc.getElementById(i); return l ? l.textContent : ''; }).join(' ');
      }
      if (!tidy(t) && el.labels && el.labels.length) { t = el.labels[0].textContent; }
      if (!tidy(t) && el.tagName === 'INPUT' && /^(button|submit|reset)$/i.test(el.type)) { t = el.value || el.type; }
      if (!tidy(t) && !/^(INPUT|SELECT|TEXTAREA)$/.test(el.tagName)) {
        t = el.innerText || '';
        if (!tidy(t)) { var img = el.querySelector && el.querySelector('img[alt],svg[aria-label]'); if (img) { t = img.getAttribute('alt') || img.getAttribute('aria-label'); } }
      }
      if (!tidy(t)) { t = el.getAttribute('placeholder') || el.getAttribute('title') || el.getAttribute('name') || ''; }
      return tidy(t).slice(0, 500);
    };
    var kindOf = function(el) {
      var tag = el.tagName, role = el.getAttribute('role') || '';
      if (tag === 'INPUT') {
        var type = (el.type || '').toLowerCase();
        if (type === 'hidden') { return ''; }
        if (type === 'checkbox') { return 'check'; }
        if (type === 'radio') { return 'radio'; }
        if (/^(button|submit|reset|image|file|color)$/.test(type)) { return 'button'; }
        return 'edit';
      }
      if (tag === 'TEXTAREA' || role === 'textbox' || el.isContentEditable && el.getAttribute('contenteditable')) { return 'edit'; }
      if (tag === 'SELECT') { return 'list'; }
      if (tag === 'A' && el.hasAttribute('href') || role === 'link') { return 'link'; }
      if (role === 'checkbox' || role === 'switch') { return 'check'; }
      if (role === 'radio') { return 'radio'; }
      if (tag === 'BUTTON' || tag === 'SUMMARY' || /^(button|tab|menuitem|option)$/.test(role) || el.hasAttribute('onclick')) { return 'button'; }
      return '';
    };
    var walk = function(el, heading) {
      if (items.length >= MAX) { return; }
      if (/^(SCRIPT|STYLE|NOSCRIPT|TEMPLATE|HEAD)$/.test(el.tagName) || el.getAttribute('aria-hidden') === 'true') { return; }
      var style = el.ownerDocument.defaultView.getComputedStyle(el);
      if (style.display === 'none' || style.visibility === 'hidden') { return; }
      var kind = kindOf(el);
      if (kind) {
        flush(el);
        var item = { id: S.id(el), kind: kind, label: name(el), heading: heading, disabled: !!el.disabled || el.getAttribute('aria-disabled') === 'true' };
        if (kind === 'edit') {
          var value = 'value' in el ? String(el.value || '') : el.textContent;
          item.secret = el.type === 'password';
          if (item.secret) { item.length = value.length; } else { item.value = value.slice(0, 2000); }
          try { if (el.selectionStart !== null && el.selectionStart !== undefined) { item.cursor = el.selectionStart; } } catch (e) {}
        } else if (kind === 'check' || kind === 'radio') {
          var on = 'checked' in el ? el.checked : el.getAttribute('aria-checked') === 'true';
          item.state = on ? 'checked' : 'not checked';
        } else if (kind === 'list') {
          var option = el.options[el.selectedIndex];
          item.state = option ? tidy(option.text) : '';
        } else if (el.getAttribute('aria-expanded')) {
          item.state = el.getAttribute('aria-expanded') === 'true' ? 'expanded' : 'collapsed';
        } else if (el.getAttribute('aria-selected') === 'true') {
          item.state = 'selected';
        }
        items.push(item);
        return;
      }
      if (el.tagName === 'IMG') { var alt = tidy(el.getAttribute('alt')); if (alt) { buffer += ' ' + alt + ' '; } return; }
      if (el.tagName === 'IFRAME') {
        flush(el);
        var inner = null;
        try { inner = el.contentDocument && el.contentDocument.body; } catch (e) {}
        if (inner) { walk(inner, false); }
        else if (el.getBoundingClientRect().height > 20) { items.push({ id: S.id(el), kind: 'text', label: tidy(el.title) + ' embedded page, which VoxDeck can\'t read' }); }
        return;
      }
      var block = !/^inline/.test(style.display) && style.display !== 'contents';
      var isHead = heading || /^H[1-6]$/.test(el.tagName) || el.getAttribute('role') === 'heading';
      if (block) { flush(el); bufferHead = isHead; }
      var kids = el.shadowRoot ? el.shadowRoot.childNodes : el.childNodes;
      for (var i = 0; i < kids.length; i++) {
        var kid = kids[i];
        if (kid.nodeType === 3) { buffer += kid.nodeValue; }
        else if (kid.nodeType === 1) { if (kid.tagName === 'BR') { flush(el); } else { walk(kid, isHead); } }
      }
      if (block) { flush(el); bufferHead = heading; }
    };
    if (document.body) { walk(document.body, false); flush(document.body); }
    return JSON.stringify({ items: items, live: S.live.splice(0) });
  } catch (e) { return null; }
})()
"""
    }
}
