package app.gamenative.accessibility.sense

import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.SystemClock
import java.util.concurrent.Executors
import timber.log.Timber

/**
 * Takes the BrailleSense keyboard while VoxDeck Sense is in front.
 *
 * HIMS's input service, han_brailleinput, lets an app register a key callback. In an app named
 * com.extra.han.* HIMS's screen reader leaves the keys alone, and a key the callback answers
 * "handled" goes nowhere else (both confirmed on a BrailleSense 6 mini with BS6 Probe). Only two of
 * the service's calls are used, registerCallback (3) and unregisterCallback (4).
 *
 * Answering "handled" for a key nothing acts on would leave a keyboard that does nothing, so it's
 * answered only for presses VoxDeck has a use for, only while [hold] keeps being called, and for at
 * most [HOLD_MS] after the last time: if VoxDeck gets stuck, the keys go back to the BrailleSense by
 * themselves. F1 and Space+1-3-5-6 are never taken.
 */
internal object SenseKeyHub {
    private const val SERVICE = "han_brailleinput"
    private const val CALLBACK_DESCRIPTOR = "com.jawon.han.input.IHanBrailleInputServiceCallback"
    private const val REGISTER_CALLBACK = 3
    private const val UNREGISTER_CALLBACK = 4
    private const val ON_RESPONSE = 1
    private const val TYPE_KEY = -1
    private const val HOLD_MS = 2500L

    /** Told of each key taken, on the main thread. */
    var onKey: (SenseKey) -> Unit = {}

    /** A game has the keyboard, so take the keys a game uses rather than the menus'. */
    @Volatile var forGame = false

    private val main = Handler(Looper.getMainLooper())
    // Calls to the service, off the main thread and in order.
    private val binderThread = Executors.newSingleThreadExecutor { r -> Thread(r, "voxdeck-sense-keys").apply { isDaemon = true } }

    @Volatile private var takeUntil = 0L
    private var held = false // main thread
    private var registration: Registration? = null // binder thread

    private class Registration(val service: IBinder, val descriptor: String)

    private val callback = object : Binder() {
        init {
            attachInterface(null, CALLBACK_DESCRIPTOR)
        }

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != ON_RESPONSE) return super.onTransact(code, data, reply, flags)
            var taken = false
            try {
                data.enforceInterface(CALLBACK_DESCRIPTOR)
                val type = data.readInt()
                data.readInt() // the key code again
                val key = if (type == TYPE_KEY) SenseKeys.parse(data.readString()) else null
                if (key != null && SystemClock.uptimeMillis() < takeUntil) {
                    taken = if (forGame) SenseKeys.isForGame(key) else SenseKeys.decode(key) != null
                    if (taken) main.post { if (held) deliver(key) }
                }
            } catch (e: RuntimeException) {
                Timber.w(e, "[Sense] Unreadable key event")
            }
            reply?.writeNoException()
            reply?.writeInt(if (taken) 1 else 0) // whether it was handled here
            return true
        }
    }

    private fun deliver(key: SenseKey) {
        try {
            onKey(key)
        } catch (e: Exception) {
            Timber.e(e, "[Sense] Key failed")
        }
    }

    /** Takes the keys, or goes on holding them. Call often: they're let go of soon after it stops. */
    fun hold() {
        takeUntil = SystemClock.uptimeMillis() + HOLD_MS
        if (held) return
        held = true
        binderThread.execute {
            if (registration != null) return@execute
            try {
                val service = service() ?: return@execute // not a BrailleSense
                val descriptor = service.interfaceDescriptor ?: return@execute
                transact(service, descriptor, REGISTER_CALLBACK)
                registration = Registration(service, descriptor)
            } catch (e: Exception) {
                Timber.w(e, "[Sense] Couldn't register for keys")
            }
        }
    }

    /** Gives the keys back. */
    fun release() {
        takeUntil = 0
        if (!held) return
        held = false
        binderThread.execute {
            val reg = registration ?: return@execute
            registration = null
            try {
                transact(reg.service, reg.descriptor, UNREGISTER_CALLBACK)
            } catch (e: Exception) {
                Timber.w(e, "[Sense] Couldn't unregister for keys")
            }
        }
    }

    private fun transact(service: IBinder, descriptor: String, code: Int) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(descriptor)
            data.writeStrongBinder(callback)
            service.transact(code, data, reply, 0)
            reply.readException()
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun service(): IBinder? {
        val manager = Class.forName("android.os.ServiceManager")
        return manager.getMethod("checkService", String::class.java).invoke(null, SERVICE) as IBinder?
    }
}
