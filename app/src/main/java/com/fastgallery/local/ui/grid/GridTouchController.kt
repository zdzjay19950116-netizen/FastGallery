package com.fastgallery.local.ui.grid

import android.content.Context
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.recyclerview.widget.RecyclerView
import com.fastgallery.local.ui.common.SwipeSelectController
import kotlin.math.roundToInt

/**
 * 网格手势：双指捏合变列（§11.3）+ 长按多选 / 滑动选择 / 边缘自动滚动。
 *
 * R2 起选择相关的逻辑整体挪进 [SwipeSelectController]（与文件夹页共用），
 * 这里只剩捏合这一层薄封装：捏合、单击、滚动三条行为与 R1 完全一致，
 * 边缘触发区与速度曲线随之升级成「1/6 屏 + 0.3–2.5 屏/秒线性加速」。
 */
class GridTouchController(
    context: Context,
    recycler: RecyclerView,
    private val adapter: GridAdapter,
    private val currentSpan: () -> Int,
    private val onSpanChanged: (Int) -> Unit,
    onSelectionChanged: () -> Unit,
) : RecyclerView.OnItemTouchListener {

    private val swipe = SwipeSelectController(
        context = context,
        recycler = recycler,
        isSelectionMode = { adapter.selectionMode },
        isSelectable = { position -> adapter.refAt(position) != null },
        onEnterSelection = { position -> adapter.enterSelection(position) },
        onSelectRange = { anchor, position -> adapter.selectRange(anchor, position) },
        onSelectionChanged = onSelectionChanged,
    )

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            private var spanAtStart = 0

            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                spanAtStart = currentSpan()
                swipe.cancelLongPress()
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

    override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(e)
        if (e.pointerCount >= 2 || scaleDetector.isInProgress) {
            // 双指：捏合期间不让 RecyclerView 滚动，也不让多选的拖选继续
            swipe.abortDrag()
            return e.actionMasked != MotionEvent.ACTION_UP &&
                e.actionMasked != MotionEvent.ACTION_CANCEL
        }
        return swipe.onInterceptTouchEvent(rv, e)
    }

    override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) {
        scaleDetector.onTouchEvent(e)
        swipe.onTouchEvent(rv, e)
    }

    override fun onRequestDisallowInterceptTouchEvent(disallowIntercept: Boolean) = Unit

    companion object {
        const val MIN_SPAN = 2
        const val MAX_SPAN = 6
    }
}
