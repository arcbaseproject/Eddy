package app.eddy.browser

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioManager
import android.graphics.Color
import android.provider.Settings
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.ViewConfiguration
import android.view.Window
import android.widget.FrameLayout
import android.widget.TextView
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Wraps a full-screen video with player gestures: double-tap the left or right third to seek 10 s, swipe up or down
 * on the left half for brightness and on the right half for volume, swipe sideways to seek, pinch to zoom in and crop. Every other touch goes to the page's own player.
 */
@SuppressLint("ViewConstructor")
class VideoGestureLayout(context: Context, private val window: Window, private val seek: (Int) -> Unit) : FrameLayout(context) {
    private enum class Mode { PAGE, SWALLOW, BRIGHTNESS, VOLUME, SEEK, ZOOM }

    private val audio = context.getSystemService(AudioManager::class.java)
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var mode = Mode.PAGE
    private var downX = 0f
    private var downY = 0f
    private var lastY = 0f
    private var zoom = 1f

    private val seekLabel = TextView(context).apply {
        setTextColor(Color.WHITE)
        setShadowLayer(8f, 0f, 0f, Color.BLACK)
        textSize = 32f
    }

    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            if (mode == Mode.ZOOM) zoomTo(zoom * detector.scaleFactor)
            return true
        }
        // Close to the original size means "undo", which is hard to hit exactly with two fingers.
        override fun onScaleEnd(detector: ScaleGestureDetector) { if (zoom < 1.05f) zoomTo(1f) }
    }).apply { isQuickScaleEnabled = false }

    private val taps = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDoubleTap(e: MotionEvent): Boolean {
            val seconds = when {
                e.x < width / 3f -> -10
                e.x > width * 2 / 3f -> 10
                else -> return false
            }
            seek(seconds)
            return true
        }
    })

    @SuppressLint("ClickableViewAccessibility")
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) { mode = Mode.PAGE; downX = ev.x; downY = ev.y }
        // The second tap of a seek never reaches the page, so its player does not also react to a double tap.
        if (taps.onTouchEvent(ev) && ev.actionMasked == MotionEvent.ACTION_DOWN) mode = Mode.SWALLOW
        if (ev.actionMasked == MotionEvent.ACTION_POINTER_DOWN && (mode == Mode.PAGE || mode == Mode.SEEK)) takeOver(Mode.ZOOM, ev)
        pinch.onTouchEvent(ev)
        if (mode == Mode.PAGE && ev.actionMasked == MotionEvent.ACTION_MOVE && ev.pointerCount == 1) {
            val dx = ev.x - downX
            val dy = ev.y - downY
            // Swipes starting at the top or bottom edge are left for the system bars.
            val edge = height * 0.1f
            if (abs(dy) > slop * 2 && abs(dy) > abs(dx) * 2 && downY in edge..height - edge) {
                takeOver(if (downX < width / 2f) Mode.BRIGHTNESS else Mode.VOLUME, ev)
                lastY = ev.y
            } else if (abs(dx) > slop * 2 && abs(dx) > abs(dy) * 2 && downY in edge..height * 0.75f) {
                // The bottom quarter is left out: players keep their own progress bar there.
                takeOver(Mode.SEEK, ev)
                addView(seekLabel, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
            }
        }
        if (ev.actionMasked == MotionEvent.ACTION_MOVE) when (mode) {
            Mode.BRIGHTNESS -> brightness(ev.y)
            Mode.VOLUME -> volume(ev.y)
            Mode.SEEK -> seekLabel.text = String.format(Locale.getDefault(), "%+d s", swipedSeconds(ev.x))
            else -> {}
        }
        if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
            removeView(seekLabel)
            if (mode == Mode.SEEK && ev.actionMasked == MotionEvent.ACTION_UP) swipedSeconds(ev.x).takeIf { it != 0 }?.let(seek)
        }
        return if (mode == Mode.PAGE) super.dispatchTouchEvent(ev) else true
    }

    /** Claims the rest of this touch; the page sees it end. */
    private fun takeOver(next: Mode, ev: MotionEvent) {
        mode = next
        removeView(seekLabel)
        val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
        super.dispatchTouchEvent(cancel)
        cancel.recycle()
    }

    /** A swipe across the whole width seeks 90 s. */
    private fun swipedSeconds(x: Float) = ((x - downX) / width * 90).roundToInt()

    /** Scales the page's whole full-screen view, so it works with any player, including ones in iframes. */
    private fun zoomTo(value: Float) {
        zoom = value.coerceIn(1f, 3f)
        getChildAt(0)?.apply { scaleX = zoom; scaleY = zoom }
    }

    /** A swipe across 60% of the screen height goes from darkest to brightest. */
    private fun brightness(y: Float) {
        val attrs = window.attributes
        // shortcut: assumes the system setting runs 0-255, so the first swipe can jump on devices with a wider range; read the real max if users report it.
        val current = attrs.screenBrightness.takeIf { it >= 0 }
            ?: (Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128) / 255f)
        attrs.screenBrightness = (current + (lastY - y) / (height * 0.6f)).coerceIn(0.01f, 1f)
        window.attributes = attrs
        lastY = y
    }

    /** A swipe across half the screen height covers the whole volume range; the system shows its volume panel. */
    private fun volume(y: Float) {
        val step = height / 2f / audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        while (lastY - y >= step) { audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI); lastY -= step }
        while (y - lastY >= step) { audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI); lastY += step }
    }
}
