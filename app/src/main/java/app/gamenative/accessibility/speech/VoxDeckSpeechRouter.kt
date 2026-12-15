package app.gamenative.accessibility.speech

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import app.gamenative.BuildConfig
import fyi.quin.backtalk.speech.ISpeechControl as BackTalkSpeechControl
import io.github.aaron_gh.sandfly.speech.ISpeechControl as SandFlySpeechControl
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.ceil
import timber.log.Timber

/**
 * Mirrors SandFly / BackTalk's SpeechControlPolicy.RateLimiter (5-utterance burst,
 * 1 utterance per second refill) with trailing-edge coalescing so rapid menu swipes
 * are never silently dropped on the floor by the screen reader's spam guard.
 */
internal class SandFlySpeechCoalescer(
    private val burst: Int = DEFAULT_BURST,
    private val refillMs: Long = DEFAULT_REFILL_MS,
) {
    data class PendingUtterance(
        val text: String,
        val interrupt: Boolean,
        val rate: Float,
        val pitch: Float,
        val volume: Float,
    )

    sealed class Action {
        data class SpeakNow(val utterance: PendingUtterance) : Action()
        data class ScheduleFlush(val delayMs: Long) : Action()
    }

    private var tokens: Double = burst.toDouble()
    private var updatedMs: Long = -1L
    private var pending: PendingUtterance? = null

    @Synchronized
    fun submit(utterance: PendingUtterance, nowMs: Long): Action {
        refillLocked(nowMs)
        if (pending == null && tokens >= 1.0) {
            tokens -= 1.0
            return Action.SpeakNow(utterance)
        }
        pending = mergeLocked(pending, utterance)
        val waitMs = waitUntilNextTokenLocked()
        return Action.ScheduleFlush(waitMs)
    }

    @Synchronized
    fun flushIfReady(nowMs: Long): Action? {
        val current = pending ?: return null
        refillLocked(nowMs)
        if (tokens >= 1.0) {
            tokens -= 1.0
            pending = null
            return Action.SpeakNow(current)
        }
        return Action.ScheduleFlush(waitUntilNextTokenLocked())
    }

    @Synchronized
    fun clearPending() {
        pending = null
    }

    private fun refillLocked(nowMs: Long) {
        if (updatedMs < 0L) {
            updatedMs = nowMs
            return
        }
        val elapsed = (nowMs - updatedMs).coerceAtLeast(0L)
        if (elapsed > 0L) {
            tokens = (tokens + elapsed.toDouble() / refillMs).coerceAtMost(burst.toDouble())
            updatedMs = nowMs
        }
    }

    private fun waitUntilNextTokenLocked(): Long {
        val needed = (1.0 - tokens).coerceAtLeast(0.0)
        return ceil(needed * refillMs).toLong().coerceAtLeast(25L)
    }

    private fun mergeLocked(existing: PendingUtterance?, incoming: PendingUtterance): PendingUtterance {
        if (existing == null || incoming.interrupt) {
            // During fast scrolling (interrupt=true), always keep the latest item the user landed on.
            return incoming
        }
        val combined = if (existing.text.endsWith(".") || existing.text.endsWith("!") || existing.text.endsWith("?")) {
            "${existing.text} ${incoming.text}"
        } else {
            "${existing.text}. ${incoming.text}"
        }
        return incoming.copy(
            text = combined,
            interrupt = existing.interrupt,
        )
    }

    companion object {
        // SandFly's SpeechControlPolicy uses burst=5, refillMs=1000L.
        // We add a 35ms safety margin so clock/binder jitter never triggers a rejected speak.
        const val DEFAULT_BURST = 5
        const val DEFAULT_REFILL_MS = 1035L
    }
}

/**
 * Routes speech from Windows/Linux games and VoxDeck's own accessibility feedback to:
 *   1. SandFly's ISpeechControl AIDL service (default, with smart rate-limit coalescing)
 *   2. BackTalk's ISpeechControl AIDL service (with smart rate-limit coalescing)
 *   3. Direct Android TextToSpeech (optional zero-rate-limit mode, and universal fallback)
 */
object VoxDeckSpeechRouter {

    enum class ActiveBackend {
        SANDFLY,
        BACKTALK,
        ANDROID_TTS,
        NONE,
    }

    enum class PreferredBackend(val prefValue: String, val label: String) {
        SCREEN_READER("screen_reader", "SandFly / BackTalk (Smart Coalescing)"),
        ANDROID_TTS("android_tts", "Direct Android TTS (Unlimited Speed)"),
        ;

        companion object {
            fun fromPref(value: String?): PreferredBackend =
                entries.firstOrNull { it.prefValue == value } ?: SCREEN_READER
        }
    }

    private const val PREFS_NAME = "voxdeck_speech_prefs"
    private const val KEY_PREFERRED_BACKEND = "preferred_backend"
    private const val KEY_SPEECH_RATE = "speech_rate"

    private const val SANDFLY_PACKAGE = "io.github.aaron_gh.sandfly"
    private const val SANDFLY_SPEECH_ACTION = "io.github.aaron_gh.sandfly.action.SPEECH_CONTROL"
    private const val BACKTALK_PACKAGE = "fyi.quin.backtalk"
    private const val BACKTALK_SPEECH_ACTION = "fyi.quin.backtalk.action.SPEECH_CONTROL"
    private const val MAX_HISTORY = 50

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var sandFlySpeech: SandFlySpeechControl? = null

    @Volatile
    private var backTalkSpeech: BackTalkSpeechControl? = null

    // Whether bindService accepted each request, and why the last attempt failed, so the
    // speech test can say what is wrong instead of going silent.
    @Volatile
    private var sandFlyBindAccepted: Boolean = false

    @Volatile
    private var backTalkBindAccepted: Boolean = false

    @Volatile
    private var lastBindProblem: String? = null

    @Volatile
    private var tts: TextToSpeech? = null

    @Volatile
    private var ttsReady: Boolean = false

    @Volatile
    private var lastAppliedTtsRate: Float = Float.NaN

    @Volatile
    private var lastAppliedTtsPitch: Float = Float.NaN

    @Volatile
    private var initialized: Boolean = false

    @Volatile
    var preferredBackend: PreferredBackend = PreferredBackend.SCREEN_READER
        private set

    @Volatile
    var speechRate: Float = 1.0f

    @Volatile
    var speechPitch: Float = 1.0f

    @Volatile
    var speechVolume: Float = 1.0f

    /** Whether the Android voice can speak yet. */
    val isVoiceReady: Boolean get() = ttsReady && tts != null

    /** Told once the Android voice can speak. */
    @Volatile
    var onVoiceReady: (() -> Unit)? = null

    // What to do as each utterance finishes, for speakThen.
    private val whenDone = ConcurrentHashMap<String, () -> Unit>()

    private val history = CopyOnWriteArrayList<String>()
    private val coalescer = SandFlySpeechCoalescer()
    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }
    private val flushRunnable = Runnable { performScheduledFlush() }

    private val sandFlyConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            sandFlySpeech = SandFlySpeechControl.Stub.asInterface(service)
            Timber.i("[VoxDeckSpeech] Connected to SandFly ISpeechControl")
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            sandFlySpeech = null
            Timber.i("[VoxDeckSpeech] Disconnected from SandFly ISpeechControl")
        }

        override fun onBindingDied(name: ComponentName?) {
            sandFlySpeech = null
            sandFlyBindAccepted = false
            lastBindProblem = "the connection to SandFly ended"
            Timber.w("[VoxDeckSpeech] SandFly binding died")
            appContext?.let { runCatching { it.unbindService(this) } }
        }

        override fun onNullBinding(name: ComponentName?) {
            sandFlyBindAccepted = false
            lastBindProblem = "SandFly refused the connection"
            Timber.w("[VoxDeckSpeech] SandFly returned a null binding")
            appContext?.let { runCatching { it.unbindService(this) } }
        }
    }

    private val backTalkConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            backTalkSpeech = BackTalkSpeechControl.Stub.asInterface(service)
            Timber.i("[VoxDeckSpeech] Connected to BackTalk ISpeechControl")
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            backTalkSpeech = null
            Timber.i("[VoxDeckSpeech] Disconnected from BackTalk ISpeechControl")
        }

        override fun onBindingDied(name: ComponentName?) {
            backTalkSpeech = null
            backTalkBindAccepted = false
            lastBindProblem = "the connection to Backtalk ended"
            Timber.w("[VoxDeckSpeech] BackTalk binding died")
            appContext?.let { runCatching { it.unbindService(this) } }
        }

        override fun onNullBinding(name: ComponentName?) {
            backTalkBindAccepted = false
            lastBindProblem = "Backtalk refused the connection"
            Timber.w("[VoxDeckSpeech] BackTalk returned a null binding")
            appContext?.let { runCatching { it.unbindService(this) } }
        }
    }

    @Synchronized
    fun init(context: Context) {
        if (initialized) return
        val ctx = context.applicationContext
        appContext = ctx
        initialized = true

        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // VoxDeck Sense speaks for itself: no screen reader is listening to hand speech to.
        preferredBackend = if (BuildConfig.SENSE) {
            PreferredBackend.ANDROID_TTS
        } else {
            PreferredBackend.fromPref(prefs.getString(KEY_PREFERRED_BACKEND, null))
        }
        speechRate = prefs.getFloat(KEY_SPEECH_RATE, 1.0f).coerceIn(0.5f, 3.0f)

        if (!BuildConfig.SENSE) bindScreenReaderSpeech(ctx)
        initAndroidTts(ctx)
    }

    fun setPreferredBackend(context: Context, backend: PreferredBackend) {
        if (BuildConfig.SENSE) return
        preferredBackend = backend
        coalescer.clearPending()
        mainHandler.removeCallbacks(flushRunnable)
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PREFERRED_BACKEND, backend.prefValue)
            .apply()
    }

    fun setSavedSpeechRate(context: Context, rate: Float) {
        val clamped = rate.coerceIn(0.5f, 3.0f)
        speechRate = clamped
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putFloat(KEY_SPEECH_RATE, clamped)
            .apply()
    }

    private fun bindScreenReaderSpeech(ctx: Context) {
        lastBindProblem = null
        sandFlyBindAccepted = try {
            val intent = Intent(SANDFLY_SPEECH_ACTION).setPackage(SANDFLY_PACKAGE)
            ctx.bindService(intent, sandFlyConnection, Context.BIND_AUTO_CREATE)
        } catch (e: Exception) {
            Timber.d(e, "[VoxDeckSpeech] SandFly bindService unavailable")
            false
        }
        // A refused bindService still holds the connection, so release it before trying again.
        if (!sandFlyBindAccepted) runCatching { ctx.unbindService(sandFlyConnection) }

        if (!sandFlyBindAccepted) {
            backTalkBindAccepted = try {
                val intent = Intent(BACKTALK_SPEECH_ACTION).setPackage(BACKTALK_PACKAGE)
                ctx.bindService(intent, backTalkConnection, Context.BIND_AUTO_CREATE).also { ok ->
                    if (!ok) lastBindProblem = "Backtalk isn't installed, or this version can't take speech from apps"
                }
            } catch (e: SecurityException) {
                Timber.w(e, "[VoxDeckSpeech] BackTalk refused the bind")
                lastBindProblem = "Android blocked the connection because EchoDeck lacks Backtalk's speak permission"
                false
            } catch (e: Exception) {
                Timber.w(e, "[VoxDeckSpeech] BackTalk bindService unavailable")
                lastBindProblem = "connecting to Backtalk failed: ${e.javaClass.simpleName}"
                false
            }
            if (!backTalkBindAccepted) runCatching { ctx.unbindService(backTalkConnection) }
        }
    }

    /**
     * Binds again when no screen reader speech service is connected or connecting, for example
     * after Backtalk was installed, updated or restarted while VoxDeck was running.
     */
    @Synchronized
    fun reconnectIfNeeded(context: Context) {
        init(context)
        if (BuildConfig.SENSE) return
        val ctx = appContext ?: return
        if (sandFlySpeech != null || backTalkSpeech != null) return
        if (sandFlyBindAccepted || backTalkBindAccepted) return
        bindScreenReaderSpeech(ctx)
    }

    /** A plain-language account of where game speech will go, for the speech test. */
    fun describeStatus(): String {
        val ttsPart = if (ttsReady && tts != null) {
            "An Android speech engine is available as a fallback."
        } else {
            "No Android speech engine is set up, so there is no fallback voice."
        }
        val main = when {
            preferredBackend == PreferredBackend.ANDROID_TTS ->
                if (ttsReady && tts != null) {
                    "Game speech is set to use the Android speech engine directly."
                } else {
                    "Game speech is set to use the Android speech engine directly, but none is set up, so game speech will be silent."
                }
            sandFlySpeech != null -> "Connected to SandFly. Game speech goes through SandFly."
            backTalkSpeech != null ->
                "Connected to Backtalk. A test message was sent to Backtalk. If you didn't hear it, " +
                    "open Backtalk's settings, turn on Let other apps speak, and allow EchoDeck in its Apps list. " +
                    "Backtalk also stays silent while the phone is locked."
            sandFlyBindAccepted || backTalkBindAccepted -> "Still connecting to the screen reader. Try the test again in a moment."
            else -> "Not connected to Backtalk or SandFly" + (lastBindProblem?.let { ": $it." } ?: ".")
        }
        return "$main $ttsPart"
    }

    private fun initAndroidTts(ctx: Context) {
        try {
            tts = TextToSpeech(ctx) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    tts?.language = Locale.getDefault()
                    lastAppliedTtsRate = Float.NaN
                    lastAppliedTtsPitch = Float.NaN
                    tts?.setOnUtteranceProgressListener(progressListener)
                    ttsReady = true
                    onVoiceReady?.invoke()
                    Timber.i("[VoxDeckSpeech] Android TextToSpeech ready")
                } else {
                    Timber.w("[VoxDeckSpeech] Android TextToSpeech init failed: status=%d", status)
                }
            }
        } catch (e: Exception) {
            Timber.w(e, "[VoxDeckSpeech] Could not create Android TextToSpeech")
        }
    }

    fun activeBackend(): ActiveBackend = when {
        preferredBackend == PreferredBackend.ANDROID_TTS && ttsReady && tts != null -> ActiveBackend.ANDROID_TTS
        sandFlySpeech != null -> ActiveBackend.SANDFLY
        backTalkSpeech != null -> ActiveBackend.BACKTALK
        ttsReady && tts != null -> ActiveBackend.ANDROID_TTS
        else -> ActiveBackend.NONE
    }

    fun lastSpoken(): String? = history.lastOrNull()

    fun recentHistory(): List<String> = history.toList()

    fun speak(
        text: String,
        interrupt: Boolean = false,
        rate: Float = speechRate,
        pitch: Float = speechPitch,
        volume: Float = speechVolume,
        recordHistory: Boolean = true,
    ) {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return

        if (recordHistory) {
            history.add(cleaned)
            while (history.size > MAX_HISTORY) {
                history.removeAt(0)
            }
        }

        val clampedRate = rate.coerceIn(0.25f, 4.0f)
        val clampedPitch = pitch.coerceIn(0.25f, 4.0f)
        val clampedVolume = volume.coerceIn(0.0f, 1.0f)

        // Direct Android TTS mode bypasses screen-reader rate limits for instant rapid scrolling.
        if (preferredBackend == PreferredBackend.ANDROID_TTS && speakViaAndroidTts(cleaned, interrupt, clampedRate, clampedPitch)) {
            return
        }

        if (sandFlySpeech != null || backTalkSpeech != null) {
            val utterance = SandFlySpeechCoalescer.PendingUtterance(
                text = cleaned,
                interrupt = interrupt,
                rate = clampedRate,
                pitch = clampedPitch,
                volume = clampedVolume,
            )
            when (val action = coalescer.submit(utterance, SystemClock.uptimeMillis())) {
                is SandFlySpeechCoalescer.Action.SpeakNow -> {
                    mainHandler.removeCallbacks(flushRunnable)
                    if (!deliverToScreenReader(action.utterance)) {
                        speakViaAndroidTts(cleaned, interrupt, clampedRate, clampedPitch)
                    }
                }
                is SandFlySpeechCoalescer.Action.ScheduleFlush -> {
                    mainHandler.removeCallbacks(flushRunnable)
                    mainHandler.postDelayed(flushRunnable, action.delayMs)
                }
            }
            return
        }

        speakViaAndroidTts(cleaned, interrupt, clampedRate, clampedPitch)
    }

    private fun performScheduledFlush() {
        when (val action = coalescer.flushIfReady(SystemClock.uptimeMillis())) {
            is SandFlySpeechCoalescer.Action.SpeakNow -> {
                if (!deliverToScreenReader(action.utterance)) {
                    speakViaAndroidTts(
                        action.utterance.text,
                        action.utterance.interrupt,
                        action.utterance.rate,
                        action.utterance.pitch,
                    )
                }
            }
            is SandFlySpeechCoalescer.Action.ScheduleFlush -> {
                mainHandler.removeCallbacks(flushRunnable)
                mainHandler.postDelayed(flushRunnable, action.delayMs)
            }
            null -> Unit
        }
    }

    private fun deliverToScreenReader(u: SandFlySpeechCoalescer.PendingUtterance): Boolean {
        sandFlySpeech?.let { sf ->
            try {
                sf.speak(u.text, u.interrupt, u.rate, u.pitch, u.volume)
                return true
            } catch (e: Exception) {
                Timber.w(e, "[VoxDeckSpeech] SandFly speak failed, falling back")
                sandFlySpeech = null
            }
        }

        backTalkSpeech?.let { bt ->
            try {
                bt.speak(u.text, u.interrupt, u.rate, u.pitch, u.volume)
                return true
            } catch (e: Exception) {
                Timber.w(e, "[VoxDeckSpeech] BackTalk speak failed, falling back")
                backTalkSpeech = null
            }
        }

        return false
    }

    private fun speakViaAndroidTts(
        text: String,
        interrupt: Boolean,
        rate: Float,
        pitch: Float,
    ): Boolean {
        val engine = tts
        if (ttsReady && engine != null) {
            return try {
                if (lastAppliedTtsRate != rate) {
                    engine.setSpeechRate(rate)
                    lastAppliedTtsRate = rate
                }
                if (lastAppliedTtsPitch != pitch) {
                    engine.setPitch(pitch)
                    lastAppliedTtsPitch = pitch
                }
                val queueMode = if (interrupt) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
                engine.speak(text, queueMode, null, "vd_${System.nanoTime()}")
                true
            } catch (e: Exception) {
                Timber.w(e, "[VoxDeckSpeech] Android TTS speak failed")
                false
            }
        }
        return false
    }

    private val progressListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) = Unit

        override fun onDone(utteranceId: String?) {
            utteranceId?.let { whenDone.remove(it) }?.let { mainHandler.post(it) }
        }

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) {
            utteranceId?.let { whenDone.remove(it) }
        }

        override fun onStop(utteranceId: String?, interrupted: Boolean) {
            utteranceId?.let { whenDone.remove(it) }
        }
    }

    /** Speaks with the Android voice, then runs [then] on the main thread unless cut short. */
    fun speakThen(text: String, then: () -> Unit) {
        val engine = tts
        if (!ttsReady || engine == null) return
        val id = "vd_then_${System.nanoTime()}"
        if (lastAppliedTtsRate != speechRate) {
            engine.setSpeechRate(speechRate)
            lastAppliedTtsRate = speechRate
        }
        whenDone[id] = then
        if (engine.speak(text, TextToSpeech.QUEUE_ADD, null, id) != TextToSpeech.SUCCESS) whenDone.remove(id)
    }

    fun announce(text: String) {
        speak(text = text, interrupt = true, recordHistory = false)
    }

    fun repeatLast() {
        val last = lastSpoken()
        if (last != null) {
            speak(text = last, interrupt = true, recordHistory = false)
        } else {
            announce("No recent game speech")
        }
    }

    fun stop() {
        coalescer.clearPending()
        mainHandler.removeCallbacks(flushRunnable)

        if (preferredBackend == PreferredBackend.ANDROID_TTS) {
            if (ttsReady) {
                try {
                    tts?.stop()
                } catch (e: Exception) {
                    Timber.w(e, "[VoxDeckSpeech] Android TTS stop failed")
                }
            }
            return
        }

        sandFlySpeech?.let { sf ->
            try {
                sf.stop()
                return
            } catch (e: Exception) {
                Timber.w(e, "[VoxDeckSpeech] SandFly stop failed")
                sandFlySpeech = null
            }
        }
        backTalkSpeech?.let { bt ->
            try {
                bt.stop()
                return
            } catch (e: Exception) {
                Timber.w(e, "[VoxDeckSpeech] BackTalk stop failed")
                backTalkSpeech = null
            }
        }
        if (ttsReady) {
            try {
                tts?.stop()
            } catch (e: Exception) {
                Timber.w(e, "[VoxDeckSpeech] Android TTS stop failed")
            }
        }
    }
}
