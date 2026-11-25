package com.fastgallery.local.ui.common

import android.content.Context
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatImageView

/**
 * 正方形 ImageView：高度直接等于宽度。
 *
 * 为什么不用 ConstraintLayout 的 `layout_constraintDimensionRatio`：
 * 它要求控件本身有约束，而 RecyclerView 的 item 根节点没有父约束，比例会退化成 0 高
 * （P3 首版就踩了这个坑：列表有数据但整屏空白）。
 */
class SquareImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : AppCompatImageView(context, attrs, defStyleAttr) {

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, widthMeasureSpec)
    }
}
