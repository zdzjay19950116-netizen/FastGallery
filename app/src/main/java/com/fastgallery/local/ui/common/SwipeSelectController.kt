package com.fastgallery.local.ui.common

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * 通用「长按进多选 + 滑动区间选择 + 边缘自动滚动」（R2 / B4）。
 *
 * 网格页与文件夹页共用同一套触摸逻辑，页面差异全部由回调注入，控制器自己不碰业务状态：
 * [isSelectionMode] 当前是否已在多选、[isSelectable] 这一格能不能选、
 * [onEnterSelection] 长按进入多选、[onSelectRange] 区间选中、[onSelectionChanged] 选完通知 UI。
 *
 * 与 RecyclerView 的分工（与 R1 前的网格页行为一致）：
 * - 单指未长按 → 事件原样放行，滚动与单击都不受影响
 * - 长按触发 → 接管 MOVE（否则手指一划就变成滚动），并把经过的行整段选中
 * - 手指停在上/下边缘 → 持续自动滚动，继续选中新划过的行
 *
 * 边缘滚动参数（R2 从「恒定 1/20 屏 / 40ms」改成曲线）：
 * 触发区上下各 1/6 屏；速度按「离边缘的距离」在 [EDGE_MIN_SCREENS_PER_SEC]–[EDGE_MAX_SCREENS_PER_SEC]
 * 之间线性插值，刚进触发区最慢、贴边最快，参数集中在这里，页面不再各写一套。
 */
class SwipeSelectController(
    context: Context,
    private val recycler: RecyclerView,
    private val isSelectionMode: () -> Boolean,
    private val isSelectable: (Int) -> Boolean,
    private val onEnterSelection: (Int) -> Unit,
    private val onSelectRange: (Int, Int) -> Unit,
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

    private val longPressRunnable = Runnable { startSelection() }

    private val edgeScrollRunnable = object : Runnable {
        override fun run() {
            if (!selecting) return
            val height = recycler.height
            if (height <= 0) return
            val step = edgeStepPx(lastY, height, EDGE_SCROLL_INTERVAL_MS)
            if (step != 0) {
                recycler.scrollBy(0, step)
                val position = positionNear(lastX, lastY)
                if (position != RecyclerView.NO_POSITION && position != lastPosition) {
                    onSelectRange(anchorPosition, position)
                    lastPosition = position
                    onSelectionChanged()
                }
            }
            // 手指一直按着就继续滚：静止不动也会持续推进并选中新划过的行
            handler.postDelayed(this, EDGE_SCROLL_INTERVAL_MS)
        }
    }

    // ------------------------------------------------------------------ 对外

    /** 当前是否处于多选态（沿用页面自己的口径） */
    val selectionMode: Boolean
        get() = isSelectionMode()

    /** 把 anchor..position 整段选中（页面负责真正写回状态） */
    fun selectRange(anchor: Int, position: Int) = onSelectRange(anchor, position)

    /** 屏幕坐标 → 适配器位置，没命中任何一格时返回 NO_POSITION */
    fun positionAt(x: Float, y: Float): Int {
        val child = recycler.findChildViewUnder(x, y) ?: return RecyclerView.NO_POSITION
        return recycler.getChildAdapterPosition(child)
    }

    fun cancelLongPress() {
        trackingLongPress = false
        handler.removeCallbacks(longPressRunnable)
    }

    /**
     * 中途放弃这次拖动（双指捏合等）：停掉边缘滚动、结束拖选，
     * 但不动已经选中的内容 —— 多选态由页面的退出按钮/返回键收尾。
     */
    fun abortDrag() {
        cancelLongPress()
        if (!selecting) return
        selecting = false
        handler.removeCallbacks(edgeScrollRunnable)
        recycler.parent?.requestDisallowInterceptTouchEvent(false)
    }

    // ------------------------------------------------------------------ 拦截与分发

    override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
        lastX = e.x
        lastY = e.y
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x
                downY = e.y
                downPosition = positionAt(e.x, e.y)
                // 只有能选的格子才参与长按（卷标题、"全部照片"直接放行）
                if (downPosition != RecyclerView.NO_POSITION && isSelectable(downPosition)) armLongPress()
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

    private fun startSelection() {
        if (downPosition == RecyclerView.NO_POSITION) return
        if (!isSelectionMode()) {
            onEnterSelection(downPosition)
        } else {
            onSelectRange(downPosition, downPosition)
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
            onSelectRange(anchorPosition, position)
            lastPosition = position
            onSelectionChanged()
        }
        updateEdgeScroll(e.y)
    }

    private fun updateEdgeScroll(y: Float) {
        handler.removeCallbacks(edgeScrollRunnable)
        if (edgeDirection(y, recycler.height) != 0) handler.postDelayed(edgeScrollRunnable, EDGE_SCROLL_INTERVAL_MS)
    }

    private fun endSelect() {
        selecting = false
        handler.removeCallbacks(edgeScrollRunnable)
        recycler.parent?.requestDisallowInterceptTouchEvent(false)
        // 进多选后停在这里，由顶部的「完成」/返回键退出选择态
        onSelectionChanged()
    }

    // ------------------------------------------------------------------ 坐标换算

    /** 手指划到两个 item 之间的缝隙、或已划出列表时，取最近的一行 */
    private fun positionNear(x: Float, y: Float): Int {
        val exact = positionAt(x, y)
        if (exact != RecyclerView.NO_POSITION) return exact
        if (y < 0f) {
            return recycler.getChildAdapterPosition(recycler.getChildAt(0) ?: return RecyclerView.NO_POSITION)
        }
        if (recycler.childCount == 0) return RecyclerView.NO_POSITION
        var nearest = RecyclerView.NO_POSITION
        var bestDistance = Float.MAX_VALUE
        for (index in 0 until recycler.childCount) {
            val child = recycler.getChildAt(index) ?: continue
            val distance = abs(child.top + child.height / 2f - y)
            if (distance < bestDistance) {
                bestDistance = distance
                nearest = recycler.getChildAdapterPosition(child)
            }
        }
        return nearest
    }

    companion object {
        /** 触发区：屏幕上下各 1/6（原来网格页是 1/8，太靠边才启动） */
        const val EDGE_ZONE_DIVISOR = 6

        /** 边缘滚动节拍，跟一帧对齐（16ms ≈ 60fps；144Hz 屏上滚动本身按 px 推进，不受影响） */
        const val EDGE_SCROLL_INTERVAL_MS = 16L

        /** 刚进触发区时的速度：0.3 屏/秒 */
        const val EDGE_MIN_SCREENS_PER_SEC = 0.3f

        /** 贴到边缘时的速度：2.5 屏/秒 */
        const val EDGE_MAX_SCREENS_PER_SEC = 2.5f

        /** 单步下限，避免极慢速时 scrollBy(0) 卡住不推进 */
        private const val MIN_EDGE_STEP_PX = 2

        /** 手指在 y 处是否处在边缘滚动的触发区里：-1 上 / 1 下 / 0 不动 */
        fun edgeDirection(y: Float, height: Int): Int {
            if (height <= 0) return 0
            val zone = (height / EDGE_ZONE_DIVISOR).coerceAtLeast(1)
            return when {
                y < zone -> -1
                y > height - zone -> 1
                else -> 0
            }
        }

        /**
         * 一个节拍要滚多少像素：速度随「离边缘的距离」线性加快。
         * 刚进触发区 = [EDGE_MIN_SCREENS_PER_SEC]，贴边 = [EDGE_MAX_SCREENS_PER_SEC]。
         * 纯函数，便于单测与真机数据对照。
         */
        fun edgeStepPx(y: Float, height: Int, intervalMs: Long): Int {
            val direction = edgeDirection(y, height)
            if (direction == 0 || height <= 0) return 0
            val zone = (height / EDGE_ZONE_DIVISOR).coerceAtLeast(1).toFloat()
            // 深度：刚进触发区是 0，贴边是 zone
            val depth = if (direction < 0) zone - y else y - (height - zone)
            val ratio = (depth / zone).coerceIn(0f, 1f)
            val screensPerSec = EDGE_MIN_SCREENS_PER_SEC +
                (EDGE_MAX_SCREENS_PER_SEC - EDGE_MIN_SCREENS_PER_SEC) * ratio
            val px = (screensPerSec * height * intervalMs / 1000f).roundToInt()
            return direction * px.coerceAtLeast(MIN_EDGE_STEP_PX)
        }
    }
}
