package app.gamenative.accessibility.ocr

import android.graphics.Bitmap
import android.os.Handler
import android.os.HandlerThread
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Reads the text drawn on the game screen, for games and installers that show text a screen
 * reader can't reach (Wine draws everything onto one surface).
 *
 * The game's own surface is copied with PixelCopy, so VoxDeck's overlay and dialogs on top of it
 * never end up in the picture. Recognition uses ML Kit's bundled Latin model, which runs on the
 * device and needs no network or Google Play services.
 */
object VoxDeckScreenText {

    sealed class Result {
        /** Lines in reading order: top to bottom, then left to right. */
        data class Text(val lines: List<String>) : Result()
        data class Failed(val reason: String) : Result()
    }

    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    suspend fun read(root: View): Result {
        val surface = withContext(Dispatchers.Main) { findGameSurface(root.rootView) }
            ?: return Result.Failed("No game screen found. Start a game first.")
        val bitmap = capture(surface) ?: return Result.Failed("Couldn't capture the game screen.")
        return try {
            recognize(bitmap)
        } finally {
            bitmap.recycle()
        }
    }

    /** The largest visible SurfaceView in the window: the Wine X server's screen. */
    private fun findGameSurface(view: View): SurfaceView? {
        var best: SurfaceView? = null
        var bestArea = 0L
        fun visit(v: View) {
            if (v.visibility != View.VISIBLE) return
            if (v is SurfaceView && v.holder.surface?.isValid == true) {
                val area = v.width.toLong() * v.height.toLong()
                if (area > bestArea) {
                    best = v
                    bestArea = area
                }
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) visit(v.getChildAt(i))
            }
        }
        visit(view)
        return best
    }

    private suspend fun capture(surface: SurfaceView): Bitmap? {
        val width = surface.width
        val height = surface.height
        if (width <= 0 || height <= 0) return null
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val thread = HandlerThread("EchoDeckScreenText").apply { start() }
        return try {
            val result = suspendCancellableCoroutine { cont ->
                try {
                    PixelCopy.request(surface, bitmap, { code -> cont.resume(code) }, Handler(thread.looper))
                } catch (t: Throwable) {
                    Timber.w(t, "[VoxDeckOCR] PixelCopy request failed")
                    cont.resume(PixelCopy.ERROR_UNKNOWN)
                }
            }
            if (result == PixelCopy.SUCCESS) {
                bitmap
            } else {
                Timber.w("[VoxDeckOCR] PixelCopy returned %d", result)
                bitmap.recycle()
                null
            }
        } finally {
            thread.quitSafely()
        }
    }

    private suspend fun recognize(bitmap: Bitmap): Result = suspendCancellableCoroutine { cont ->
        recognizer.process(InputImage.fromBitmap(bitmap, 0))
            .addOnSuccessListener { text ->
                val lines = text.textBlocks
                    .flatMap { block -> block.lines }
                    .mapNotNull { line ->
                        val box = line.boundingBox ?: return@mapNotNull null
                        val content = line.text.trim()
                        if (content.isEmpty()) null else Triple(box.top, box.left, content)
                    }
                    // Group lines whose tops are within a few pixels into one row, so text side by
                    // side (buttons, columns) reads left to right.
                    .sortedWith(compareBy<Triple<Int, Int, String>>({ it.first / ROW_TOLERANCE_PX }, { it.second }))
                    .map { it.third }
                if (cont.isActive) cont.resume(Result.Text(lines))
            }
            .addOnFailureListener { e ->
                Timber.w(e, "[VoxDeckOCR] Text recognition failed")
                if (cont.isActive) cont.resume(Result.Failed("Text recognition failed: ${e.message ?: e.javaClass.simpleName}"))
            }
    }

    private const val ROW_TOLERANCE_PX = 12
}
