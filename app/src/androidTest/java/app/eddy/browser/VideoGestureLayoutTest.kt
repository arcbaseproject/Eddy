package app.eddy.browser

import android.content.Intent
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class VideoGestureLayoutTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val seeks = mutableListOf<Int>()

    private fun withLayout(block: (VideoGestureLayout, View) -> Unit) {
        ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java)).use { scenario ->
            scenario.onActivity { activity ->
                val video = View(activity)
                val layout = VideoGestureLayout(activity, activity.window) { seeks += it }
                layout.addView(video)
                layout.measure(View.MeasureSpec.makeMeasureSpec(2000, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY))
                layout.layout(0, 0, 2000, 1000)
                block(layout, video)
            }
        }
    }

    /** Sends one event with a finger at each of [points]. */
    private fun VideoGestureLayout.touch(action: Int, start: Long, at: Long, vararg points: Pair<Float, Float>) {
        val ids = Array(points.size) { i -> MotionEvent.PointerProperties().apply { id = i; toolType = MotionEvent.TOOL_TYPE_FINGER } }
        val coords = Array(points.size) { i -> MotionEvent.PointerCoords().apply { x = points[i].first; y = points[i].second; pressure = 1f; size = 1f } }
        val event = MotionEvent.obtain(start, start + at, action, points.size, ids, coords, 0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
        dispatchTouchEvent(event)
        event.recycle()
    }

    private fun VideoGestureLayout.swipe(y: Float, end: Int) {
        val t = SystemClock.uptimeMillis()
        touch(MotionEvent.ACTION_DOWN, t, 0, 800f to y)
        touch(MotionEvent.ACTION_MOVE, t, 50, 1000f to y)
        touch(MotionEvent.ACTION_MOVE, t, 100, 1200f to y)
        touch(end, t, 150, 1200f to y)
    }

    @Test fun sidewaysSwipeSeeksOnceOnRelease() = withLayout { layout, _ ->
        layout.swipe(500f, MotionEvent.ACTION_UP)
        assertEquals(listOf(18), seeks)
        assertEquals("The label is gone", 1, layout.childCount)
    }

    @Test fun progressBarAreaAndCancelledSwipesDoNotSeek() = withLayout { layout, _ ->
        layout.swipe(900f, MotionEvent.ACTION_UP)
        layout.swipe(500f, MotionEvent.ACTION_CANCEL)
        assertEquals(emptyList<Int>(), seeks)
        assertEquals(1, layout.childCount)
    }

    @Test fun pinchZoomsAndNeverShrinksBelowFullSize() = withLayout { layout, video ->
        fun pinch(from: Float, to: Float) {
            val t = SystemClock.uptimeMillis()
            val down = MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            val up = MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            for (step in 0..10) {
                val half = (from + (to - from) * step / 10) / 2
                val points = arrayOf(1000f - half to 500f, 1000f + half to 500f)
                if (step == 0) {
                    layout.touch(MotionEvent.ACTION_DOWN, t, 0, points[0])
                    layout.touch(down, t, 5, *points)
                } else layout.touch(MotionEvent.ACTION_MOVE, t, 10L + step * 16, *points)
                if (step == 10) {
                    layout.touch(up, t, 200, *points)
                    layout.touch(MotionEvent.ACTION_UP, t, 210, points[0])
                }
            }
        }
        pinch(600f, 1200f)
        assertTrue("Zoomed to ${video.scaleX}", video.scaleX > 1.3f)
        pinch(1600f, 400f)
        assertEquals(1f, video.scaleX)
        assertEquals(emptyList<Int>(), seeks)
    }
}
