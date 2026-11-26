package com.fastgallery.local.ui.viewer

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Matrix
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.animation.DecelerateInterpolator
import androidx.appcompat.widget.AppCompatImageView
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 查看器的单页手势视图（§11.4 / §17.4）。
 *
 * 手势矩阵：
 * - 双击：1x ↔ 2.5x，以双击点为锚
 * - 双指：1x–4x，以两指中点为锚
 * - 放大后：单指拖动平移，到边夹住（不露白、不回弹过头）
 * - 未放大时：**不消费横向拖动**，把手势还给翻页容器；纵向拖动留给下拉退出
 * - 单击：交给外面切换工具栏
 *
 * 关键实现点：放大后立刻 `requestDisallowInterceptTouchEvent(true)`，
 * 否则横向拖动会被外层 RecyclerView 抢走，变成"放大后一拖就翻页"的经典 bug。
 */
class ZoomImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : AppCompatImageView(context, attrs, defStyleAttr) {

    var onSingleTap: (() -> Unit)? = null
    var onZoomChanged: ((Boolean) -> Unit)? = null

    /** P5：视频页只显示封面，不参与缩放（否则双击封面会放大一张"假图"） */
    var isZoomEnabled: Boolean = true

    /** 相对"适应屏幕"的放大倍数 */
    private var scale = MIN_SCALE
    private var offsetX = 0f
    private var offsetY = 0f
    private var baseScale = 1f

    private var lastX = 0f
    private var lastY = 0f
    private var panning = false
    private var reportedZoomed = false
    private var animator: ValueAnimator? = null

    private val touchSlop = (context.resources.displayMetrics.density * TOUCH_SLOP_DP)

    val isZoomed: Boolean get() = scale > MIN_SCALE + ZOOM_EPS

    /** 仅测试用：当前相对"适应屏幕"的放大倍数（手动手势测试断言缩放是否生效） */
    val scaleForTest: Float get() = scale

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                if (!isZoomEnabled) return false
                animator?.cancel()
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (!isZoomEnabled) return false
                val next = (scale * detector.scaleFactor).coerceIn(MIN_SCALE, MAX_SCALE)
                zoomAround(next, detector.focusX, detector.focusY)
                return true
            }
        },
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (!isZoomEnabled) return false
                val target = if (isZoomed) MIN_SCALE else DOUBLE_TAP_SCALE
                animateTo(target, e.x, e.y)
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                onSingleTap?.invoke()
                return true
            }
        },
    )

    init {
        scaleType = ScaleType.MATRIX
        isClickable = true
    }

    override fun setImageDrawable(drawable: Drawable?) {
        super.setImageDrawable(drawable)
        computeBaseScale()
        resetTransform()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        computeBaseScale()
        resetTransform()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (drawable == null) return super.onTouchEvent(event)
        // 新手势开始前先掐掉上一段缩放动画；必须放在手势检测器之前，
        // 否则会把"这一次按下"刚启动的双击动画一起 cancel 掉（表现为双击完全没反应）
        if (event.actionMasked == MotionEvent.ACTION_DOWN) animator?.cancel()
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = event.x
                lastY = event.y
                panning = false
                // 已放大：从头就抢住手势，否则外层 RecyclerView 会在第一段 MOVE 里把拖动吃掉
                parent?.requestDisallowInterceptTouchEvent(isZoomed)
            }

            MotionEvent.ACTION_MOVE -> {
                if (!scaleDetector.isInProgress && isZoomed) {
                    val dx = event.x - lastX
                    val dy = event.y - lastY
                    if (!panning && abs(dx) + abs(dy) > touchSlop) panning = true
                    if (panning) {
                        offsetX += dx
                        offsetY += dy
                        clampOffset()
                        applyMatrix()
                        parent?.requestDisallowInterceptTouchEvent(true)
                    }
                }
                lastX = event.x
                lastY = event.y
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                // 第二根手指一落下就抢住手势：宽高对称的捏合在 x 轴上也是"横拖"，
                // 等 onScaleBegin 再抢已经晚了，翻页组件会在第一段 MOVE 里把整串事件 cancel 掉
                if (isZoomEnabled) parent?.requestDisallowInterceptTouchEvent(true)
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                panning = false
                parent?.requestDisallowInterceptTouchEvent(false)
                // 双击的第二次抬起时缩放动画刚开始跑（scale 还停在 1f），不能在这里复位，
                // 否则 animateTo 会被 cancel，双击看起来"完全没反应"
                if (scale <= MIN_SCALE + ZOOM_EPS && animator?.isRunning != true) resetTransform()
            }
        }
        return true
    }

    /** 回到"整图适应屏幕"，翻页/复用 view 时必须调用，否则会带着上一张的缩放状态 */
    fun resetTransform() {
        animator?.cancel()
        animator = null
        scale = MIN_SCALE
        offsetX = 0f
        offsetY = 0f
        applyMatrix()
        notifyZoomChanged()
    }

    // ------------------------------------------------------------------ 变换

    private fun computeBaseScale() {
        val drawable = drawable
        val viewWidth = width
        val viewHeight = height
        if (drawable == null || viewWidth <= 0 || viewHeight <= 0) {
            baseScale = 1f
            return
        }
        val drawableWidth = drawable.intrinsicWidth
        val drawableHeight = drawable.intrinsicHeight
        if (drawableWidth <= 0 || drawableHeight <= 0) {
            baseScale = 1f
            return
        }
        baseScale = min(
            viewWidth.toFloat() / drawableWidth,
            viewHeight.toFloat() / drawableHeight,
        )
    }

    private fun scaledContentWidth(): Float {
        val drawable = drawable ?: return 0f
        return drawable.intrinsicWidth * baseScale * scale
    }

    private fun scaledContentHeight(): Float {
        val drawable = drawable ?: return 0f
        return drawable.intrinsicHeight * baseScale * scale
    }

    private fun applyMatrix() {
        if (drawable == null) {
            imageMatrix = null
            return
        }
        val contentWidth = scaledContentWidth()
        val contentHeight = scaledContentHeight()
        val matrix = Matrix()
        matrix.postScale(baseScale * scale, baseScale * scale)
        matrix.postTranslate(
            (width - contentWidth) / 2f + offsetX,
            (height - contentHeight) / 2f + offsetY,
        )
        imageMatrix = matrix
    }

    private fun clampOffset() {
        val maxX = max(0f, (scaledContentWidth() - width) / 2f)
        val maxY = max(0f, (scaledContentHeight() - height) / 2f)
        offsetX = offsetX.coerceIn(-maxX, maxX)
        offsetY = offsetY.coerceIn(-maxY, maxY)
    }

    /** 以 (focusX, focusY) 为锚把 scale 调到 newScale：锚点在屏幕上不动 */
    private fun zoomAround(newScale: Float, focusX: Float, focusY: Float) {
        if (drawable == null) return
        val viewWidth = width.toFloat()
        val viewHeight = height.toFloat()
        val baseWidth = drawable!!.intrinsicWidth * baseScale
        val baseHeight = drawable!!.intrinsicHeight * baseScale

        val oldLeft = (viewWidth - baseWidth * scale) / 2f + offsetX
        val ratioX = if (scale <= 0f) 0f else (focusX - oldLeft) / scale
        offsetX = (focusX - ratioX * newScale) - (viewWidth - baseWidth * newScale) / 2f

        val oldTop = (viewHeight - baseHeight * scale) / 2f + offsetY
        val ratioY = if (scale <= 0f) 0f else (focusY - oldTop) / scale
        offsetY = (focusY - ratioY * newScale) - (viewHeight - baseHeight * newScale) / 2f

        scale = newScale
        clampOffset()
        applyMatrix()
        notifyZoomChanged()
    }

    private fun animateTo(targetScale: Float, focusX: Float, focusY: Float) {
        animator?.cancel()
        val from = scale
        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = ANIM_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener { animation ->
                val fraction = animation.animatedFraction
                zoomAround(from + (targetScale - from) * fraction, focusX, focusY)
            }
        }
        this.animator = animator
        animator.start()
    }

    private fun notifyZoomChanged() {
        val zoomed = isZoomed
        if (zoomed == reportedZoomed) return
        reportedZoomed = zoomed
        onZoomChanged?.invoke(zoomed)
    }

    private companion object {
        const val MIN_SCALE = 1f
        const val MAX_SCALE = 4f
        const val DOUBLE_TAP_SCALE = 2.5f
        const val ZOOM_EPS = 0.02f
        const val ANIM_MS = 200L
        const val TOUCH_SLOP_DP = 8f
    }
}
