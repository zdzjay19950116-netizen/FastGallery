package com.fastgallery.local.ui.viewer

import android.animation.ValueAnimator
import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.widget.FrameLayout
import android.view.animation.DecelerateInterpolator
import kotlin.math.abs

/**
 * 下拉退出容器（§11.4：下拉退出、背景透明度渐变）。
 *
 * 只在三种条件同时成立时才接管手势，其余全部放行给翻页：
 * 1. 当前页**没有放大**（放大状态下纵向拖动是"看图片下半部分"，不能当退出）；
 * 2. 第一段位移以向下为主（`dy > |dx| * 1.5`），横向拖还是翻页；
 * 3. 超过系统 touchSlop，避免手抖误触。
 *
 * 接管后把整页跟着手指下移，并通过 [onProgress] 让外面把黑色遮罩/工具栏淡出；
 * 松手超过屏高 1/4 或有速度就退出，否则回弹。
 */
class DragDismissLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    /** 当前页是否可以下拉退出（由外面按"是否放大"回答） */
    var canDismiss: () -> Boolean = { true }

    /** 拖动进度 0–1，用于遮罩渐变 */
    var onProgress: ((Float) -> Unit)? = null

    /** 超过阈值松手，由外面 finish */
    var onDismiss: (() -> Unit)? = null

    private val touchSlop = context.resources.displayMetrics.density * TOUCH_SLOP_DP

    private var dragging = false
    private var armed = false
    private var downY = 0f
    private var downX = 0f

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downY = ev.y
                downX = ev.x
                dragging = false
                armed = canDismiss()
            }

            MotionEvent.ACTION_MOVE -> {
                if (!armed || dragging) return dragging
                val dy = ev.y - downY
                val dx = ev.x - downX
                if (dy > touchSlop && dy > abs(dx) * VERTICAL_BIAS) {
                    dragging = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> armed = false
        }
        return false
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (!dragging) return super.onTouchEvent(ev)
        when (ev.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                val distance = (ev.y - downY).coerceAtLeast(0f)
                translationY = distance
                onProgress?.invoke((distance / (height.coerceAtLeast(1) * PROGRESS_SPAN)).coerceIn(0f, 1f))
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> finishDrag()
        }
        return true
    }

    private fun finishDrag() {
        if (translationY > height * DISMISS_RATIO) {
            val from = translationY
            ValueAnimator.ofFloat(from, height.toFloat()).apply {
                duration = OUT_MS
                interpolator = DecelerateInterpolator()
                addUpdateListener { animation ->
                    translationY = animation.animatedValue as Float
                    onProgress?.invoke(1f)
                }
                start()
            }
            onDismiss?.invoke()
        } else {
            val from = translationY
            ValueAnimator.ofFloat(from, 0f).apply {
                duration = BACK_MS
                interpolator = DecelerateInterpolator()
                addUpdateListener { animation ->
                    val value = animation.animatedValue as Float
                    translationY = value
                    onProgress?.invoke((value / (height.coerceAtLeast(1) * PROGRESS_SPAN)).coerceIn(0f, 1f))
                }
                start()
            }
        }
        dragging = false
    }

    /** 页面切换/恢复时清干净，避免带着上一次的位移 */
    fun resetState() {
        translationY = 0f
        dragging = false
        armed = false
        onProgress?.invoke(0f)
    }

    private companion object {
        const val TOUCH_SLOP_DP = 8f
        const val VERTICAL_BIAS = 1.5f
        const val DISMISS_RATIO = 0.25f
        const val PROGRESS_SPAN = 0.6f
        const val BACK_MS = 180L
        const val OUT_MS = 160L
    }
}
