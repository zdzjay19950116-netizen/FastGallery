package com.fastgallery.local.ui.grid

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.ViewConfiguration
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * 网格手势：长按进多选 + 滑动选择 + 双指捏合变列（§11.3）。
 *
 * 与 RecyclerView 的分工：
 * - 单指未长按 → 完全交给 RecyclerView（滚动、点击都不受影响）
 * - 长按触发后 → 由本控制器接管 MOVE（否则手指一划就变成滚动），并把经过的格子整段选中
 * - 双指 → 接管并透传给 ScaleGestureDetector，捏合期间不滚动
 *
 * 边缘自动滚动：手指停在上下 1/8 屏的高度时，每 40ms 滚一屏的 1/20，滚动后继续选中。
 */
class GridTouchController(
    context: Context,
    private val recycler: RecyclerView,
    private val adapter: GridAdapter,
    private val currentSpan: () -> Int,
    private val onSpanChanged: (Int) -> Unit,
    private val onSelectionChanged: () -> Unit,
) : RecyclerView.OnItemTouchListener {

    private val handler = Handler(Looper.getMainLooper())
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()

    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var downPosition = RecyclerView.NO_POSITION
    private var anchorPosition = RecyclerView.NO_POSITION
    private var lastPosition = RecyclerView.NO_POSITION

    private var trackingLongPress = false
    private var selecting = false
    private var edgeDirection = 0

    private val longPressRunnable = Runnable { startSelection() }

    private val edgeScrollRunnable = object : Runnable {
        override fun run() {
            if (!selecting || edgeDirection == 0) return
            recycler.scrollBy(0, edgeDirection * edgeStep())
            val position = positionNear(lastX, lastY)
            if (position != RecyclerView.NO_POSITION && position != lastPosition) {
                adapter.selectRange(anchorPosition, position)
                lastPosition = position
                onSelectionChanged()
            }
            handler.postDelayed(this, EDGE_SCROLL_INTERVAL_MS)
        }
    }

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            private var spanAtStart = 0

            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                spanAtStart = currentSpan()
                cancelLongPress()
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (spanAtStart <= 0) return false
                val desired = (spanAtStart * detector.scaleFactor)
                    .roundToInt()
                    .coerceIn(MIN_SPAN, MAX_SPAN)
                if (desired != currentSpan()) onSpanChanged(desired)
                return true
            }
        },
    )

    // ------------------------------------------------------------------ 拦截与分发

    override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(e)
        if (e.pointerCount >= 2 || scaleDetector.isInProgress) {
            cancelLongPress()
            trackingLongPress = false
            return e.actionMasked != MotionEvent.ACTION_UP &&
                e.actionMasked != MotionEvent.ACTION_CANCEL
        }
        lastX = e.x
        lastY = e.y
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x
                downY = e.y
                downPosition = positionAt(e.x, e.y)
                if (downPosition != RecyclerView.NO_POSITION) armLongPress()
            }
            MotionEvent.ACTION_MOVE -> {
                if (selecting) {
                    handleSelectMove(e)
                    return true
                }
                if (trackingLongPress && hypot(e.x - downX, e.y - downY) > touchSlop) cancelLongPress()
            }
            MotionEvent.ACTION_POINTER_DOWN -> cancelLongPress()
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                cancelLongPress()
                if (selecting) {
                    endSelect()
                    return true
                }
            }
        }
        return false
    }

    override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) {
        scaleDetector.onTouchEvent(e)
        lastX = e.x
        lastY = e.y
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> if (selecting) handleSelectMove(e)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (selecting) endSelect()
        }
    }

    override fun onRequestDisallowInterceptTouchEvent(disallowIntercept: Boolean) = Unit

    // ------------------------------------------------------------------ 长按 / 滑动选择

    private fun armLongPress() {
        trackingLongPress = true
        handler.removeCallbacks(longPressRunnable)
        handler.postDelayed(longPressRunnable, longPressTimeout)
    }

    private fun cancelLongPress() {
        trackingLongPress = false
        handler.removeCallbacks(longPressRunnable)
    }

    private fun startSelection() {
        if (downPosition == RecyclerView.NO_POSITION) return
        if (!adapter.selectionMode) {
            adapter.enterSelection(downPosition)
        } else {
            adapter.selectRange(downPosition, downPosition)
        }
        selecting = true
        anchorPosition = downPosition
        lastPosition = downPosition
        recycler.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        recycler.parent?.requestDisallowInterceptTouchEvent(true)
        onSelectionChanged()
    }

    private fun handleSelectMove(e: MotionEvent) {
        val position = positionNear(e.x, e.y)
        if (position != RecyclerView.NO_POSITION && position != lastPosition) {
            adapter.selectRange(anchorPosition, position)
            lastPosition = position
            onSelectionChanged()
        }
        updateEdgeScroll(e.y)
    }

    private fun updateEdgeScroll(y: Float) {
        val height = recycler.height
        if (height <= 0) return
        val zone = height / EDGE_ZONE_DIVISOR
        edgeDirection = when {
            y < zone -> -1
            y > height - zone -> 1
            else -> 0
        }
        handler.removeCallbacks(edgeScrollRunnable)
        if (edgeDirection != 0) handler.postDelayed(edgeScrollRunnable, EDGE_SCROLL_INTERVAL_MS)
    }

    private fun endSelect() {
        selecting = false
        edgeDirection = 0
        handler.removeCallbacks(edgeScrollRunnable)
        recycler.parent?.requestDisallowInterceptTouchEvent(false)
        // 进入多选后停留在这里，由 Topbar 的退出按钮/返回键结束选择态（§11.3）
        onSelectionChanged()
    }

    // ------------------------------------------------------------------ 坐标换算

    private fun positionAt(x: Float, y: Float): Int {
        val child = recycler.findChildViewUnder(x, y) ?: return RecyclerView.NO_POSITION
        return recycler.getChildAdapterPosition(child)
    }

    /** 手指划到两个 item 之间的缝隙、或已划出列表时，取最近的一行 */
    @SuppressLint("NotifyDataSetChanged")
    private fun positionNear(x: Float, y: Float): Int {
        val exact = positionAt(x, y)
        if (exact != RecyclerView.NO_POSITION) return exact
        if (y < 0f) return recycler.getChildAdapterPosition(recycler.getChildAt(0) ?: return RecyclerView.NO_POSITION)
        if (recycler.childCount == 0) return RecyclerView.NO_POSITION
        var nearest = RecyclerView.NO_POSITION
        var bestDistance = Float.MAX_VALUE
        for (index in 0 until recycler.childCount) {
            val child = recycler.getChildAt(index) ?: continue
            val distance = kotlin.math.abs(child.top + child.height / 2f - y)
            if (distance < bestDistance) {
                bestDistance = distance
                nearest = recycler.getChildAdapterPosition(child)
            }
        }
        return nearest
    }

    private fun edgeStep(): Int = (recycler.height / EDGE_STEP_DIVISOR).coerceAtLeast(24)

    companion object {
        const val MIN_SPAN = 2
        const val MAX_SPAN = 6
        private const val EDGE_ZONE_DIVISOR = 8
        private const val EDGE_STEP_DIVISOR = 20
        private const val EDGE_SCROLL_INTERVAL_MS = 40L
    }
}
