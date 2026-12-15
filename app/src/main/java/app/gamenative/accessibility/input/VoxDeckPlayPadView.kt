package app.gamenative.accessibility.input

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import app.gamenative.R
import com.winlator.xserver.XKeycode
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Accessible Direct Touch Play Pad view for blind and visually impaired players.
 *
 * Uses id = R.id.dev_nvgt_direct_touch_region so both BackTalk (DIRECT_TOUCH_REGIONS)
 * and SandFly (IDirectTouch / direct_touch.xml) pass raw touches directly to this pad
 * while keeping the top toolbar, dialogs, and system bars in Explore by Touch.
 */
class VoxDeckPlayPadView(context: Context) : View(context) {

    enum class PadMode(val label: String) {
        GESTURE("Audio Game Gesture Pad"),
        JRPG_TACTILE("JRPG Tactile Pad"),
        KEYBOARD_ONLY("Physical Keyboard Only"),
    }

    interface KeySink {
        fun pressKey(keycode: XKeycode)
        fun releaseKey(keycode: XKeycode)
        fun tapKey(keycode: XKeycode, holdMs: Long = 55L)
        fun tapChord(modifier: XKeycode, keycode: XKeycode, holdMs: Long = 55L)
        fun onRepeatLastSpeech()
        fun onOpenPauseMenu()
        fun onOpenTextEntry()
    }

    var mode: PadMode = PadMode.GESTURE
        set(value) {
            if (field != value) {
                releaseAllHeldKeys()
                field = value
                visibility = if (value == PadMode.KEYBOARD_ONLY) GONE else VISIBLE
            }
        }

    var keySink: KeySink? = null
    var hapticsEnabled: Boolean = true

    private val handler = Handler(Looper.getMainLooper())
    private val swipeThresholdPx = dpToPx(36f)
    private val jrpgDeadZonePx = dpToPx(24f)
    private val doubleTapWindowMs = 260L

    // Gesture-mode tracking
    private var maxPointerCount = 0
    private var downX = 0f
    private var downY = 0f
    private var downTimeMs = 0L
    private var lastSingleTapUpMs = 0L
    private var pendingSingleTapRunnable: Runnable? = null
    private var gestureHeldDirection: XKeycode? = null
    private var gestureHeldSinceMs = 0L
    private var multiFingerSwipeFired = false

    // JRPG split tactile pad tracking (multi-touch: left thumb D-pad + right thumb buttons)
    private var leftPointerId = MotionEvent.INVALID_POINTER_ID
    private var leftOriginX = 0f
    private var leftOriginY = 0f
    private var leftHeldDirection: XKeycode? = null
    private val rightPointerKeys = mutableMapOf<Int, XKeycode>()

    private val vibrator: Vibrator? by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            vm?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }

    init {
        id = R.id.dev_nvgt_direct_touch_region
        isClickable = true
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        contentDescription = "EchoDeck direct touch play pad"
        setBackgroundColor(0x01000000) // Nearly transparent hit target
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (mode == PadMode.KEYBOARD_ONLY) return false
        return when (mode) {
            PadMode.GESTURE -> handleGestureTouch(event)
            PadMode.JRPG_TACTILE -> handleJrpgTouch(event)
            PadMode.KEYBOARD_ONLY -> false
        }
    }

    private fun handleGestureTouch(event: MotionEvent): Boolean {
        val action = event.actionMasked
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                maxPointerCount = 1
                downX = event.x
                downY = event.y
                downTimeMs = event.eventTime
                multiFingerSwipeFired = false
                setGestureHeldDirection(null)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                maxPointerCount = maxOf(maxPointerCount, event.pointerCount)
                // Cancel single-finger direction hold when second/third finger arrives
                setGestureHeldDirection(null)
                cancelPendingSingleTap()
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.x - downX
                val dy = event.y - downY
                val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
                if (maxPointerCount == 1 && dist >= swipeThresholdPx) {
                    val dir = directionForDelta(dx, dy)
                    setGestureHeldDirection(dir)
                } else if (maxPointerCount == 2 && !multiFingerSwipeFired && dist >= swipeThresholdPx * 1.25f) {
                    multiFingerSwipeFired = true
                    when (directionForDelta(dx, dy)) {
                        XKeycode.KEY_RIGHT -> {
                            hapticTick(18)
                            keySink?.tapKey(XKeycode.KEY_TAB)
                        }
                        XKeycode.KEY_LEFT -> {
                            hapticTick(18)
                            keySink?.tapChord(XKeycode.KEY_SHIFT_L, XKeycode.KEY_TAB)
                        }
                        XKeycode.KEY_UP -> {
                            hapticTick(18)
                            keySink?.tapKey(XKeycode.KEY_PRIOR)
                        }
                        XKeycode.KEY_DOWN -> {
                            hapticTick(18)
                            keySink?.tapKey(XKeycode.KEY_NEXT)
                        }
                        else -> Unit
                    }
                } else if (maxPointerCount >= 3 && !multiFingerSwipeFired && dy >= swipeThresholdPx * 1.4f) {
                    multiFingerSwipeFired = true
                    hapticTick(30)
                    keySink?.onOpenPauseMenu()
                } else if (maxPointerCount >= 3 && !multiFingerSwipeFired && dy <= -swipeThresholdPx * 1.4f) {
                    multiFingerSwipeFired = true
                    hapticTick(30)
                    keySink?.onOpenTextEntry()
                }
            }
            MotionEvent.ACTION_UP -> {
                val heldDir = gestureHeldDirection
                val heldDurationMs = if (heldDir != null) event.eventTime - gestureHeldSinceMs else 0L
                if (heldDir != null && heldDurationMs < 40L) {
                    // Ensure quick flicks stay pressed long enough for frame-polled games to register.
                    gestureHeldDirection = null
                    handler.postDelayed({ keySink?.releaseKey(heldDir) }, 40L - heldDurationMs)
                } else {
                    setGestureHeldDirection(null)
                }

                val dx = event.x - downX
                val dy = event.y - downY
                val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
                val elapsed = event.eventTime - downTimeMs

                if (heldDir != null) {
                    // Swipe-and-hold direction already sent press on swipe and release handled above.
                } else if (maxPointerCount == 1 && dist >= swipeThresholdPx) {
                    // Fast single-frame flick where ACTION_UP crossed the threshold before ACTION_MOVE did.
                    hapticTick(14)
                    keySink?.tapKey(directionForDelta(dx, dy), holdMs = 45L)
                } else if (maxPointerCount == 1 && dist < swipeThresholdPx && elapsed < 450L) {
                    val now = event.eventTime
                    if (now - lastSingleTapUpMs <= doubleTapWindowMs) {
                        cancelPendingSingleTap()
                        lastSingleTapUpMs = 0L
                        hapticTick(20)
                        keySink?.tapKey(XKeycode.KEY_SPACE)
                    } else {
                        lastSingleTapUpMs = now
                        val tapRunnable = Runnable {
                            pendingSingleTapRunnable = null
                            hapticTick(12)
                            keySink?.tapKey(XKeycode.KEY_ENTER)
                        }
                        pendingSingleTapRunnable = tapRunnable
                        handler.postDelayed(tapRunnable, doubleTapWindowMs)
                    }
                } else if (maxPointerCount == 2 && !multiFingerSwipeFired && elapsed < 500L) {
                    hapticTick(22)
                    keySink?.tapKey(XKeycode.KEY_ESC)
                } else if (maxPointerCount >= 3 && !multiFingerSwipeFired && elapsed < 550L) {
                    hapticTick(25)
                    keySink?.onRepeatLastSpeech()
                }
                maxPointerCount = 0
                multiFingerSwipeFired = false
            }
            MotionEvent.ACTION_CANCEL -> {
                releaseAllHeldKeys()
                maxPointerCount = 0
                multiFingerSwipeFired = false
            }
        }
        return true
    }

    private fun handleJrpgTouch(event: MotionEvent): Boolean {
        val midX = width / 2f
        val midY = height / 2f
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val idx = event.actionIndex
                val pid = event.getPointerId(idx)
                val x = event.getX(idx)
                val y = event.getY(idx)
                if (x < midX && leftPointerId == MotionEvent.INVALID_POINTER_ID) {
                    leftPointerId = pid
                    leftOriginX = x
                    leftOriginY = y
                    hapticTick(10)
                } else if (x >= midX) {
                    val key = jrpgRightButtonFor(x, y, midX, midY)
                    rightPointerKeys[pid] = key
                    hapticTick(18)
                    keySink?.pressKey(key)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (leftPointerId != MotionEvent.INVALID_POINTER_ID) {
                    val idx = event.findPointerIndex(leftPointerId)
                    if (idx >= 0) {
                        val dx = event.getX(idx) - leftOriginX
                        val dy = event.getY(idx) - leftOriginY
                        val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
                        val dir = if (dist >= jrpgDeadZonePx) directionForDelta(dx, dy) else null
                        setLeftHeldDirection(dir)
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val idx = event.actionIndex
                val pid = event.getPointerId(idx)
                if (pid == leftPointerId) {
                    setLeftHeldDirection(null)
                    leftPointerId = MotionEvent.INVALID_POINTER_ID
                } else {
                    rightPointerKeys.remove(pid)?.let { key ->
                        keySink?.releaseKey(key)
                    }
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                releaseAllHeldKeys()
            }
        }
        return true
    }

    private fun jrpgRightButtonFor(x: Float, y: Float, midX: Float, midY: Float): XKeycode {
        val rightMidX = midX + (width - midX) / 2f
        val isTop = y < midY
        val isInner = x < rightMidX
        return when {
            !isTop && isInner -> XKeycode.KEY_ENTER // Bottom-left: Confirm
            !isTop && !isInner -> XKeycode.KEY_ESC  // Bottom-right: Cancel / Back
            isTop && isInner -> XKeycode.KEY_TAB    // Top-left: Menu / Tab
            else -> XKeycode.KEY_SPACE              // Top-right: Action / Mod Hotkey
        }
    }

    private fun directionForDelta(dx: Float, dy: Float): XKeycode {
        return if (abs(dx) >= abs(dy)) {
            if (dx > 0f) XKeycode.KEY_RIGHT else XKeycode.KEY_LEFT
        } else {
            if (dy > 0f) XKeycode.KEY_DOWN else XKeycode.KEY_UP
        }
    }

    private fun setGestureHeldDirection(newDir: XKeycode?) {
        if (gestureHeldDirection == newDir) return
        gestureHeldDirection?.let { keySink?.releaseKey(it) }
        gestureHeldDirection = newDir
        if (newDir != null) {
            gestureHeldSinceMs = android.os.SystemClock.uptimeMillis()
            hapticTick(14)
            keySink?.pressKey(newDir)
        }
    }

    private fun setLeftHeldDirection(newDir: XKeycode?) {
        if (leftHeldDirection == newDir) return
        leftHeldDirection?.let { keySink?.releaseKey(it) }
        leftHeldDirection = newDir
        if (newDir != null) {
            hapticTick(14)
            keySink?.pressKey(newDir)
        }
    }

    private fun cancelPendingSingleTap() {
        pendingSingleTapRunnable?.let { handler.removeCallbacks(it) }
        pendingSingleTapRunnable = null
    }

    fun releaseAllHeldKeys() {
        cancelPendingSingleTap()
        setGestureHeldDirection(null)
        setLeftHeldDirection(null)
        leftPointerId = MotionEvent.INVALID_POINTER_ID
        val keys = rightPointerKeys.values.toList()
        rightPointerKeys.clear()
        keys.forEach { keySink?.releaseKey(it) }
    }

    override fun onDetachedFromWindow() {
        releaseAllHeldKeys()
        super.onDetachedFromWindow()
    }

    private fun hapticTick(durationMs: Long) {
        if (!hapticsEnabled) return
        val v = vibrator ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                v.vibrate(VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                v.vibrate(durationMs)
            }
        } catch (_: Exception) {
        }
    }

    private fun dpToPx(dp: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, resources.displayMetrics)
}
