package com.fastgallery.local.ui.viewer

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.recyclerview.widget.RecyclerView
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.fastgallery.local.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 查看器手势的仪器测试（§17.4 验收：双击、双指、下拉退出）。
 *
 * 为什么必须仪器测试：`adb shell input` 只能注入单指、也打不出 300ms 内的双击，
 * 双击与双指只有通过 UiAutomation 注入多点 MotionEvent 才验得了。
 *
 * 依赖设备上存在 `Pictures/P4Test` 里的实拍/样图（P4 验证目录）；没有就 Assume 跳过，不算失败。
 */
@RunWith(AndroidJUnit4::class)
class ViewerGestureTest {

    private val automation = InstrumentationRegistry.getInstrumentation().uiAutomation

    @Test
    fun doubleTap_zoomsTo2_5x() {
        launchViewer().use { scenario ->
            waitForImage(scenario)
            injectDoubleTap(540f, 1100f)
            Thread.sleep(400)

            val scale = scaleOf(scenario)
            assertTrue("双击后应放大到 2.5x 左右，实际 $scale", scale >= 2.4f && scale <= 2.6f)
        }
    }

    @Test
    fun pinchOut_growsScaleAndClampsAt4x() {
        launchViewer().use { scenario ->
            waitForImage(scenario)
            injectPinch(startOffset = 80f, endOffset = 420f)
            Thread.sleep(200)

            val scale = scaleOf(scenario)
            assertTrue("双指外扩后应放大，实际 $scale", scale > 1.2f)
            assertTrue("不能超过 4x 上限，实际 $scale", scale <= 4.01f)
        }
    }

    @Test
    fun dragDown_dismissesViewer() {
        val scenario = launchViewer()
        waitForImage(scenario)
        injectVerticalDrag(fromY = 900f, toY = 2100f)
        Thread.sleep(600)

        // 退出后 Activity 已 destroy，不能再回调 onActivity，只能看 Scenario 状态
        val state = scenario.state
        assertTrue("下拉超过 1/4 屏高应退出查看器，实际 $state", state == Lifecycle.State.DESTROYED)
        scenario.close()
    }

    // ------------------------------------------------------------------ 启动与读取

    private fun launchViewer(): ActivityScenario<ViewerActivity> {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val intent = ViewerActivity.intent(
            context = context,
            volumeId = "primary",
            folderPath = "Pictures/P4Test",
            allPhotos = false,
            position = 0,
            total = 6,
        )
        return ActivityScenario.launch(intent)
    }

    /** 等第一页真正解出位图/动图再注入手势，否则 ZoomImageView 会直接忽略触摸 */
    private fun waitForImage(scenario: ActivityScenario<ViewerActivity>) {
        val deadline = SystemClock.uptimeMillis() + 8000
        while (SystemClock.uptimeMillis() < deadline) {
            var ready = false
            scenario.onActivity { activity ->
                val recycler = activity.findViewById<RecyclerView>(R.id.pager)
                val image = recycler.findViewHolderForAdapterPosition(0)?.itemView
                    ?.findViewById<ZoomImageView>(R.id.image)
                ready = image?.drawable != null
            }
            if (ready) return
            Thread.sleep(200)
        }
        assumeTrue("设备上没有可显示的样本图，跳过手势测试", false)
    }

    private fun scaleOf(scenario: ActivityScenario<ViewerActivity>): Float {
        var scale = 0f
        scenario.onActivity { activity ->
            val recycler = activity.findViewById<RecyclerView>(R.id.pager)
            val image = recycler.findViewHolderForAdapterPosition(0)?.itemView
                ?.findViewById<ZoomImageView>(R.id.image)
            scale = image?.scaleForTest ?: 0f
        }
        return scale
    }

    // ------------------------------------------------------------------ 注入

    private fun single(action: Int, x: Float, y: Float, downTime: Long, eventTime: Long): MotionEvent =
        MotionEvent.obtain(downTime, eventTime, action, x, y, 0)

    private fun injectDoubleTap(x: Float, y: Float) {
        val firstDown = SystemClock.uptimeMillis()
        automation.injectInputEvent(single(MotionEvent.ACTION_DOWN, x, y, firstDown, firstDown), true)
        automation.injectInputEvent(single(MotionEvent.ACTION_UP, x, y, firstDown, firstDown + 40), true)
        Thread.sleep(80)
        val secondDown = SystemClock.uptimeMillis()
        automation.injectInputEvent(single(MotionEvent.ACTION_DOWN, x, y, secondDown, secondDown), true)
        automation.injectInputEvent(single(MotionEvent.ACTION_UP, x, y, secondDown, secondDown + 40), true)
    }

    private fun injectVerticalDrag(fromY: Float, toY: Float) {
        val x = 540f
        val downTime = SystemClock.uptimeMillis()
        automation.injectInputEvent(single(MotionEvent.ACTION_DOWN, x, fromY, downTime, downTime), true)
        val steps = 8
        for (step in 1..steps) {
            Thread.sleep(30)
            val y = fromY + (toY - fromY) * step / steps
            automation.injectInputEvent(single(MotionEvent.ACTION_MOVE, x, y, downTime, SystemClock.uptimeMillis()), true)
        }
        automation.injectInputEvent(single(MotionEvent.ACTION_UP, x, toY, downTime, SystemClock.uptimeMillis()), true)
    }

    private fun injectPinch(startOffset: Float, endOffset: Float) {
        val centerX = 540f
        val centerY = 1200f
        val downTime = SystemClock.uptimeMillis()
        val shift = MotionEvent.ACTION_POINTER_INDEX_SHIFT

        fun multi(action: Int, xs: List<Float>, time: Long): MotionEvent {
            val properties = xs.indices.map { index ->
                MotionEvent.PointerProperties().apply {
                    id = index
                    toolType = MotionEvent.TOOL_TYPE_FINGER
                }
            }
            val coords = xs.map { offset ->
                MotionEvent.PointerCoords().apply {
                    x = offset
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

        automation.injectInputEvent(
            multi(MotionEvent.ACTION_DOWN, listOf(centerX - startOffset), downTime),
            true,
        )
        Thread.sleep(40)
        automation.injectInputEvent(
            multi(
                MotionEvent.ACTION_POINTER_DOWN or (1 shl shift),
                listOf(centerX - startOffset, centerX + startOffset),
                SystemClock.uptimeMillis(),
            ),
            true,
        )
        listOf(0.3f, 0.5f, 0.75f, 1f).forEach { progress ->
            Thread.sleep(40)
            val offset = startOffset + (endOffset - startOffset) * progress
            automation.injectInputEvent(
                multi(
                    MotionEvent.ACTION_MOVE,
                    listOf(centerX - offset, centerX + offset),
                    SystemClock.uptimeMillis(),
                ),
                true,
            )
        }
        Thread.sleep(40)
        automation.injectInputEvent(
            multi(
                MotionEvent.ACTION_POINTER_UP or (1 shl shift),
                listOf(centerX - endOffset, centerX + endOffset),
                SystemClock.uptimeMillis(),
            ),
            true,
        )
        automation.injectInputEvent(
            multi(MotionEvent.ACTION_UP, listOf(centerX - endOffset), SystemClock.uptimeMillis()),
            true,
        )
    }
}
