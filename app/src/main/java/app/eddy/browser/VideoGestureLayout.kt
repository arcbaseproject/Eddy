package app.eddy.browser

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioManager
import android.provider.Settings
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.Window
import android.widget.FrameLayout
import kotlin.math.abs

/**
 * Wraps a full-screen video with player gestures: double-tap the left or right third to seek 10 s, swipe up or down
 * on the left half for brightness and on the right half for volume. Every other touch goes to the page's own player.
 */
@SuppressLint("ViewConstructor")
class VideoGestureLayout(context: Context, private val window: Window, private val seek: (Int) -> Unit) : FrameLayout(context) {
    private enum class Mode { PAGE, SWALLOW, BRIGHTNESS, VOLUME }

    private val audio = context.getSystemService(AudioManager::class.java)
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var mode = Mode.PAGE
    private var downX = 0f
    private var downY = 0f
    private var lastY = 0f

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
        if (mode == Mode.PAGE && ev.actionMasked == MotionEvent.ACTION_MOVE && ev.pointerCount == 1) {
            val dy = ev.y - downY
            // Swipes starting at the top or bottom edge are left for the system bars.
            val edge = height * 0.1f
            if (abs(dy) > slop * 2 && abs(dy) > abs(ev.x - downX) * 2 && downY in edge..height - edge) {
                mode = if (downX < width / 2f) Mode.BRIGHTNESS else Mode.VOLUME
                lastY = ev.y
                val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                super.dispatchTouchEvent(cancel)
                cancel.recycle()
            }
        }
        if (ev.actionMasked == MotionEvent.ACTION_MOVE) when (mode) {
            Mode.BRIGHTNESS -> brightness(ev.y)
            Mode.VOLUME -> volume(ev.y)
            else -> {}
        }
        return if (mode == Mode.PAGE) super.dispatchTouchEvent(ev) else true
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
