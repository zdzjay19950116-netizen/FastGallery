package com.fastgallery.local.ui.viewer

import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.fastgallery.local.data.media.MediaItem
import com.fastgallery.local.databinding.ItemViewerPageBinding
import com.fastgallery.local.image.AnimatedSource
import com.fastgallery.local.image.ViewerImageLoader
import com.fastgallery.local.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 查看器的一页（§11.4）。
 *
 * 每页的加载顺序与全 App 一致：**先判动图 → 动图走 APNG4Android / Coil，静图走 [ViewerImageLoader]**。
 * 回收/翻走时必须 `stop()` 动画并清空 drawable，否则连看 20 个动图内存就往上涨（本轮验收项）。
 *
 * 尺寸方向：加载前不看 view 尺寸，直接按"屏幕长边 × [CURRENT_SCALE]"算目标，
 * 与竖屏/横屏无关；这样预加载和真实绑定用的是同一个缓存键，命中率才高。
 */
class ViewerAdapter(
    private val loader: ViewerImageLoader,
    private val animated: AnimatedSource,
    private val onSingleTap: () -> Unit,
    private val onZoomChanged: (Boolean) -> Unit,
    private val onPageStateChanged: () -> Unit,
) : RecyclerView.Adapter<ViewerAdapter.Holder>() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val items = ArrayList<MediaItem>()

    /** 当前页的解码倍数（相对屏幕长边） */
    var currentScale: Float = CURRENT_SCALE

    fun item(position: Int): MediaItem? = items.getOrNull(position)

    fun submit(page: List<MediaItem>, reset: Boolean) {
        if (reset) {
            items.clear()
            items.addAll(page)
            notifyDataSetChanged()
            return
        }
        if (page.isEmpty()) return
        val start = items.size
        items.addAll(page)
        notifyItemRangeInserted(start, page.size)
    }

    /** 翻页落定后停掉其它页的动图，别让看不见的页面继续解码 */
    fun pauseAnimationsExcept(recyclerView: RecyclerView, keepPosition: Int) {
        for (index in 0 until recyclerView.childCount) {
            val child = recyclerView.getChildAt(index) ?: continue
            val position = recyclerView.getChildAdapterPosition(child)
            if (position == RecyclerView.NO_POSITION || position == keepPosition) continue
            (recyclerView.findContainingViewHolder(child) as? Holder)?.stopAnimation()
        }
    }

    fun cancel() {
        scope.cancel()
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemViewerPageBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = items[position]
        holder.bind(item, position)
        holder.binding.image.onSingleTap = onSingleTap
        holder.binding.image.onZoomChanged = onZoomChanged
    }

    override fun onViewRecycled(holder: Holder) {
        holder.release()
        super.onViewRecycled(holder)
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        cancel()
        super.onDetachedFromRecyclerView(recyclerView)
    }

    inner class Holder(val binding: ItemViewerPageBinding) : RecyclerView.ViewHolder(binding.root) {

        private var job: Job? = null
        private var boundRef: String? = null

        var isAnimated = false
            private set
        var isPlaying = false
            private set
        var isFailed = false
            private set

        val isZoomed: Boolean get() = binding.image.isZoomed

        fun bind(item: MediaItem, position: Int) {
            job?.cancel()
            stopAnimation()
            binding.image.setImageDrawable(null)
            boundRef = item.ref

            isAnimated = false
            isPlaying = false
            isFailed = false
            binding.progress.visibility = View.VISIBLE
            binding.error.visibility = View.GONE
            binding.badge.visibility = View.GONE
            binding.root.contentDescription = item.name

            job = scope.launch {
                val kind = withContext(Dispatchers.IO) { animated.kindOf(item) }
                if (boundRef != item.ref) return@launch

                val drawable = openAnimated(item, kind)
                if (boundRef != item.ref) {
                    (drawable as? Animatable)?.stop()
                    return@launch
                }
                if (drawable != null) {
                    showAnimated(drawable, kind)
                    onPageStateChanged()
                    return@launch
                }

                val bitmap = loader.loadStatic(item, currentScale)
                if (boundRef != item.ref) return@launch
                binding.progress.visibility = View.GONE
                if (bitmap == null) {
                    isFailed = true
                    binding.error.visibility = View.VISIBLE
                } else {
                    binding.image.setImageBitmap(bitmap)
                }
                onPageStateChanged()
            }
        }

        private suspend fun openAnimated(item: MediaItem, kind: AnimatedSource.Kind): Drawable? = when (kind) {
            AnimatedSource.Kind.NONE -> null
            AnimatedSource.Kind.APNG -> withContext(Dispatchers.IO) {
                animated.createApng(item, loader.targetLongSide(currentScale))
            }
            else -> loader.loadAnimatedDrawable(item, currentScale)
        }

        private fun showAnimated(drawable: Drawable, kind: AnimatedSource.Kind) {
            isAnimated = true
            isPlaying = true
            binding.image.setImageDrawable(drawable)
            binding.badge.text = kind.label
            binding.badge.visibility = View.VISIBLE
            binding.progress.visibility = View.GONE
            (drawable as? Animatable)?.start()
        }

        /** 返回 true 表示当前为"正在播放" */
        fun toggleAnimation(): Boolean {
            if (!isAnimated) return false
            val drawable = binding.image.drawable as? Animatable ?: return false
            if (isPlaying) {
                drawable.stop()
            } else {
                drawable.start()
            }
            isPlaying = !isPlaying
            onPageStateChanged()
            return isPlaying
        }

        fun stopAnimation() {
            (binding.image.drawable as? Animatable)?.stop()
            isPlaying = false
        }

        fun release() {
            job?.cancel()
            job = null
            stopAnimation()
            boundRef = null
            binding.image.setImageDrawable(null)
        }

        fun errorText(): CharSequence = binding.root.context.getString(R.string.viewer_decode_failed)
    }

    companion object {
        /** 当前页：屏幕长边 ×2，撑住 2.5x 双击放大 */
        const val CURRENT_SCALE = 2.0f

        /** 相邻页预加载：×1，够当"秒开"的底子，又不吃内存 */
        const val NEIGHBOR_SCALE = 1.0f
    }
}
