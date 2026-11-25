package com.fastgallery.local.ui.grid

import android.content.Context
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.fastgallery.local.R
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 捏合变列的仪器测试。
 *
 * 为什么必须仪器测试：`adb shell input` 只能注入单指，双指手势过不了 ScaleGestureDetector，
 * 只能靠 UiAutomation 注入多点 MotionEvent 才验证得了（这条曾经是 P3 唯一没法在命令行验的项）。
 */
@RunWith(AndroidJUnit4::class)
class GridPinchTest {

    @Test
    fun pinchOut_increasesSpanCount() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val intent = GridActivity.intent(
            context = context,
            volumeId = "",
            folderPath = "",
            title = "pinch",
            allPhotos = true,
            count = 0,
        )
        ActivityScenario.launch<GridActivity>(intent).use { scenario ->
            var before = 0
            scenario.onActivity { activity ->
                before = spanOf(activity)
            }
            Thread.sleep(400)
            injectPinch()

            var after = 0
            scenario.onActivity { activity ->
                after = spanOf(activity)
            }
            assertTrue("捏合后列数应增加：before=$before after=$after", after > before)
        }
    }

    private fun spanOf(activity: GridActivity): Int {
        val recycler = activity.findViewById<RecyclerView>(R.id.recycler)
        return (recycler.layoutManager as GridLayoutManager).spanCount
    }

    private fun injectPinch() {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val centerX = 540f
        val centerY = 900f
        val start = 90f
        val end = 320f
        val downTime = SystemClock.uptimeMillis()

        fun multi(action: Int, xs: List<Float>, time: Long): MotionEvent {
            val properties = xs.indices.map { index ->
                MotionEvent.PointerProperties().apply {
                    id = index
                    toolType = MotionEvent.TOOL_TYPE_FINGER
                }
            }
            val coords = xs.map { x ->
                MotionEvent.PointerCoords().apply {
                    this.x = x
                    y = centerY
                    pressure = 1f
                    size = 1f
                }
            }
            return MotionEvent.obtain(
                downTime,
                time,
                action,
                xs.size,
                properties.toTypedArray(),
                coords.toTypedArray(),
                0,
                0,
                1f,
                1f,
                0,
                0,
                InputDevice.SOURCE_TOUCHSCREEN,
                0,
            )
        }

        val indexShift = MotionEvent.ACTION_POINTER_INDEX_SHIFT

        automation.injectInputEvent(multi(MotionEvent.ACTION_DOWN, listOf(centerX - start), downTime), true)
        Thread.sleep(40)
        automation.injectInputEvent(
            multi(MotionEvent.ACTION_POINTER_DOWN or (1 shl indexShift), listOf(centerX - start, centerX + start), SystemClock.uptimeMillis()),
            true,
        )
        listOf(140f, 200f, 260f, end).forEach { offset ->
            Thread.sleep(40)
            automation.injectInputEvent(
                multi(MotionEvent.ACTION_MOVE, listOf(centerX - offset, centerX + offset), SystemClock.uptimeMillis()),
                true,
            )
        }
        Thread.sleep(40)
        automation.injectInputEvent(
            multi(MotionEvent.ACTION_POINTER_UP or (1 shl indexShift), listOf(centerX - end, centerX + end), SystemClock.uptimeMillis()),
            true,
        )
        automation.injectInputEvent(
            multi(MotionEvent.ACTION_UP, listOf(centerX - end), SystemClock.uptimeMillis()),
            true,
        )
    }
}
