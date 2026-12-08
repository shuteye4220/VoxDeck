package app.gamenative.accessibility.input

import android.content.Context
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.SystemClock
import android.view.KeyCharacterMap
import android.view.KeyEvent
import app.gamenative.BuildConfig
import app.gamenative.accessibility.speech.VoxDeckSpeechRouter
import com.winlator.xserver.Keyboard
import com.winlator.xserver.XKeycode
import com.winlator.xserver.XServer
import java.util.concurrent.Executors
import timber.log.Timber

/**
 * BrailleSense mode: plays games with a HIMS BrailleSense's own Perkins keyboard.
 *
 * On a BrailleSense, the keyboard's chords never reach apps as held keys, and many of them
 * (the arrows, Tab, Escape, Enter) are kept by HIMS's screen reader or turned into system Back.
 * HIMS's braille input service, `han_brailleinput`, offers a key callback that ordinary apps can
 * register, and it reports every chord with the Android key HIMS maps it to and its modifiers. While
 * a game has the keyboard, this bridge registers that callback and types those keys into the game,
 * and the game screen ignores the duplicate Android key events from the same presses.
 *
 * The service's interface and numbers come from the BrailleSense's own framework (firmware
 * R04_20230912; see shuteye4220/BS6Firmware docs/service-interfaces.md). Only two of its calls are
 * used: registerCallback (3) and unregisterCallback (4). The callback answers "not handled", so the
 * BrailleSense carries on as normal.
 *
 * Keys of its own (none of them reach apps otherwise):
 *  - Space+7: hold. The next key is pressed and held down until your next press, for games where
 *    you hold a key to keep moving. (Chords are reported only when released, so a real hold can't
 *    be passed on.)
 *  - Space+8: release anything being held.
 *  - F2: open the VoxDeck game menu (Escape and Back go to the game in BrailleSense mode).
 *  - Space+1-3-5-6, HIMS's close-app chord, is never passed to the game (it would arrive as Alt+F4).
 */
object BrailleSenseBridge {

    private const val SERVICE = "han_brailleinput"
    private const val CALLBACK_DESCRIPTOR = "com.jawon.han.input.IHanBrailleInputServiceCallback"
    private const val REGISTER_CALLBACK = 3
    private const val UNREGISTER_CALLBACK = 4
    private const val ON_RESPONSE = 1
    private const val TYPE_KEY = -1

    // The chord bitmask in each event, one bit per key: 7 3 2 1 Space 4 5 6 8, then F2 ...
    private const val SPACE = 0x2000
    private const val DOT7 = 0x200
    private const val DOT8 = 0x20000
    private const val F2 = 0x80000
    private const val HOLD_CHORD = SPACE or DOT7
    private const val RELEASE_CHORD = SPACE or DOT8
    private const val CLOSE_APP_CHORD = 0x1B400 // Space+1-3-5-6

    // Long enough for games that check the keyboard once a frame; VoxDeck's own taps use the same.
    private const val TAP_MS = 55L

    private const val PREFS = "voxdeck_braillesense_prefs"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_DOUBLE_HOLD = "double_press_holds"
    private const val DOUBLE_PRESS_MS = 350L

    /** What a game screen gives the bridge while it's on screen. */
    class Session(
        val xServer: () -> XServer?,
        val keyboard: () -> Keyboard?,
        /** True while the game itself has the keyboard (no VoxDeck or GameNative menu open). */
        val gameHasInput: () -> Boolean,
        val openMenu: () -> Unit,
    )

    private val main = Handler(Looper.getMainLooper())
    // Binder calls to the service, off the main thread and in order.
    private val binderThread = Executors.newSingleThreadExecutor { r -> Thread(r, "braillesense-bridge") }

    // All of the state below is used on the main thread only.
    private var session: Session? = null
    private var registered: Registration? = null
    private var enabledCache: Boolean? = null
    private var armed = false
    private var held: Press? = null
    private var pendingRelease: Runnable? = null
    private var announcedFor: Session? = null // say "on" once per game, not on every resume
    private var doubleHoldCache: Boolean? = null
    private var lastPress: Press? = null
    private var lastPressAt = 0L

    /**
     * Set by the VoxDeck overlay while one of its own dialogs (type text, speech history, help,
     * read screen text) is open: the BrailleSense keys are for the dialog then, not the game.
     */
    var overlayDialogOpen = false

    @Volatile private var available: Boolean? = null

    /** A key with its modifiers, as pressed into the game. */
    private data class Press(val keyCode: Int, val meta: Int)

    /** Whether this device has HIMS's braille input service. */
    fun isAvailable(): Boolean {
        available?.let { return it }
        val found = try {
            service() != null
        } catch (t: Throwable) {
            false
        }
        available = found
        return found
    }

    fun isEnabled(context: Context): Boolean {
        if (BuildConfig.SENSE) return true
        enabledCache?.let { return it }
        val on = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)
        enabledCache = on
        return on
    }

    /** Turns BrailleSense mode on or off, now and for later games. */
    fun setEnabled(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, on).apply()
        enabledCache = on
        if (on) {
            if (session != null) register()
        } else {
            releaseAll(announce = false)
            unregister()
        }
    }

    /** Whether pressing an arrow twice quickly holds it down until the next press. */
    fun isDoubleHold(context: Context): Boolean = doubleHoldCache
        ?: context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_DOUBLE_HOLD, false)
            .also { doubleHoldCache = it }

    fun setDoubleHold(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_DOUBLE_HOLD, on).apply()
        doubleHoldCache = on
    }

    /** VoxDeck Sense: whether a game has the keyboard now, and so should be given [onKey]. */
    fun wantsKeys(): Boolean {
        val s = session ?: return false
        return registered != null && !overlayDialogOpen && s.gameHasInput()
    }

    /** The game screen came on screen. */
    fun start(context: Context, newSession: Session) {
        session = newSession
        isDoubleHold(context) // so it's known by the first key
        if (isAvailable() && isEnabled(context)) register()
    }

    /** The game screen left the screen, or closed. */
    fun stop() {
        releaseAll(announce = false)
        session = null
        unregister()
    }

    /**
     * For the game screen's key handler: true for an Android key event the bridge already delivers
     * (or must keep from the game, like the system Back that HIMS's Escape chords also send). Only
     * while the bridge is running and the game has the keyboard; menus get every key as usual.
     */
    fun shouldSwallow(event: KeyEvent): Boolean {
        val s = session ?: return false
        if (registered == null || overlayDialogOpen || !s.gameHasInput()) return false
        return event.deviceId == KeyCharacterMap.VIRTUAL_KEYBOARD
    }

    // ---- Registering the callback ----

    private class Registration(val service: IBinder, val descriptor: String, val callback: Callback)

    private fun register() {
        if (registered != null) return
        val callback = Callback()
        if (BuildConfig.SENSE) {
            // SenseKeyHub has the keyboard, and passes on the game's keys.
            registered = Registration(Binder(), "", callback)
            val s = session
            if (s != null && announcedFor !== s) {
                announcedFor = s
                VoxDeckSpeechRouter.speak("Game keys on. F2 opens the menu.", recordHistory = false)
            }
            return
        }
        // Mark as registered at once, so presses are swallowed and handled consistently; undone if
        // registering fails.
        val pending = Registration(Binder(), "", callback)
        registered = pending
        binderThread.execute {
            try {
                val binder = service() ?: throw IllegalStateException("$SERVICE isn't available")
                val descriptor = binder.interfaceDescriptor ?: throw IllegalStateException("no interface")
                transactCallback(binder, descriptor, REGISTER_CALLBACK, callback)
                val reg = Registration(binder, descriptor, callback)
                main.post {
                    if (registered === pending) {
                        registered = reg
                        Timber.i("[BrailleSense] Key callback registered")
                        val s = session
                        if (s != null && announcedFor !== s) {
                            announcedFor = s
                            VoxDeckSpeechRouter.announce("BrailleSense keyboard on. F2 opens the menu.")
                        }
                    } else {
                        // Stopped while registering: take it straight back off.
                        binderThread.execute { transactCallbackQuietly(reg) }
                    }
                }
            } catch (t: Throwable) {
                Timber.w(t, "[BrailleSense] Couldn't register the key callback")
                main.post {
                    if (registered === pending) registered = null
                    VoxDeckSpeechRouter.announce("BrailleSense keyboard unavailable")
                }
            }
        }
    }

    private fun unregister() {
        val reg = registered ?: return
        registered = null
        if (reg.descriptor.isEmpty()) return // still registering; register() takes it back off
        binderThread.execute { transactCallbackQuietly(reg) }
    }

    private fun transactCallbackQuietly(reg: Registration) {
        try {
            transactCallback(reg.service, reg.descriptor, UNREGISTER_CALLBACK, reg.callback)
            Timber.i("[BrailleSense] Key callback removed")
        } catch (t: Throwable) {
            // The service went away; Android drops the callback when this app exits anyway.
        }
    }

    private fun transactCallback(binder: IBinder, descriptor: String, code: Int, callback: Callback) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(descriptor)
            data.writeStrongBinder(callback)
            binder.transact(code, data, reply, 0)
            reply.readException()
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun service(): IBinder? {
        val sm = Class.forName("android.os.ServiceManager")
        return sm.getMethod("checkService", String::class.java).invoke(null, SERVICE) as IBinder?
    }

    /** Receives onResponse(type, keyCode, "keyCode meta chord") from the input service. */
    private class Callback : Binder() {
        init {
            attachInterface(null, CALLBACK_DESCRIPTOR)
        }

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != ON_RESPONSE) return super.onTransact(code, data, reply, flags)
            try {
                data.enforceInterface(CALLBACK_DESCRIPTOR)
                val type = data.readInt()
                data.readInt() // the key code again
                val text = data.readString()
                main.post { onResponse(type, text) }
            } catch (t: RuntimeException) {
                Timber.w(t, "[BrailleSense] Unreadable key event")
            }
            reply?.writeNoException()
            reply?.writeInt(0) // false: not handled here, so the BrailleSense carries on as normal
            return true
        }
    }

    // ---- Turning events into game keys (main thread) ----

    private fun onResponse(type: Int, text: String?) {
        if (type != TYPE_KEY || text == null) return // function-key and system events: not keys
        val parts = text.trim().split(' ')
        if (parts.size < 3) return
        val keyCode = parts[0].toIntOrNull() ?: return
        val meta = parts[1].toIntOrNull() ?: return
        val chord = parts[2].toIntOrNull() ?: return
        onKey(keyCode, meta, chord)
    }

    /** One press of the BrailleSense keyboard, on the main thread. */
    fun onKey(keyCode: Int, meta: Int, chord: Int) {
        val s = session ?: return
        if (registered == null || overlayDialogOpen || !s.gameHasInput()) return // menus get the Android keys

        when (chord) {
            CLOSE_APP_CHORD -> return
            F2 -> {
                releaseAll(announce = false)
                s.openMenu()
                return
            }
            RELEASE_CHORD -> {
                releaseAll(announce = true)
                return
            }
            HOLD_CHORD -> {
                armed = true
                VoxDeckSpeechRouter.announce("Hold")
                return
            }
        }

        val press = Press(keyCode, meta)
        flushPendingRelease()
        val current = held
        if (current != null) {
            // Any press ends a hold; pressing the held key again only ends it.
            release(current)
            held = null
            if (current == press) {
                VoxDeckSpeechRouter.announce("Released")
                return
            }
        }
        val now = SystemClock.uptimeMillis()
        if (doubleHoldCache == true && isArrow(keyCode) && press == lastPress && now - lastPressAt < DOUBLE_PRESS_MS) armed = true
        // After a hold, the next press starts afresh.
        lastPress = if (armed || current != null) null else press
        lastPressAt = now
        if (!pressDown(s, press)) {
            armed = false
            return
        }
        if (armed) {
            armed = false
            held = press
            VoxDeckSpeechRouter.announce("Holding")
        } else {
            val release = Runnable {
                pendingRelease = null
                release(press)
            }
            pendingRelease = release
            main.postDelayed(release, TAP_MS)
        }
    }

    private fun isArrow(keyCode: Int): Boolean = keyCode in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_RIGHT

    /** Presses the key and its modifiers; false if the game has no such key. */
    private fun pressDown(s: Session, press: Press): Boolean {
        val keyboard = s.keyboard() ?: return false
        val xServer = s.xServer() ?: return false
        val now = SystemClock.uptimeMillis()
        val modifiers = modifiersOf(press.meta)
        modifiers.forEach { xServer.injectKeyPress(it) }
        val mapped = keyboard.onKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, press.keyCode, 0, press.meta))
        if (!mapped) modifiers.asReversed().forEach { xServer.injectKeyRelease(it) }
        return mapped
    }

    private fun release(press: Press) {
        val s = session
        val keyboard = s?.keyboard()
        val xServer = s?.xServer()
        val now = SystemClock.uptimeMillis()
        keyboard?.onKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, press.keyCode, 0, press.meta))
        if (xServer != null) modifiersOf(press.meta).asReversed().forEach { xServer.injectKeyRelease(it) }
    }

    private fun flushPendingRelease() {
        val pending = pendingRelease ?: return
        main.removeCallbacks(pending)
        pending.run()
    }

    private fun releaseAll(announce: Boolean) {
        armed = false
        flushPendingRelease()
        val current = held ?: return
        held = null
        release(current)
        if (announce) VoxDeckSpeechRouter.announce("Released")
    }

    private fun modifiersOf(meta: Int): List<XKeycode> {
        val keys = ArrayList<XKeycode>(3)
        if (meta and KeyEvent.META_CTRL_ON != 0) keys += XKeycode.KEY_CTRL_L
        if (meta and KeyEvent.META_ALT_ON != 0) keys += XKeycode.KEY_ALT_L
        if (meta and KeyEvent.META_SHIFT_ON != 0) keys += XKeycode.KEY_SHIFT_L
        return keys
    }
}
