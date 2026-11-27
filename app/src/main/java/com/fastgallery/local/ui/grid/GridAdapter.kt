package com.fastgallery.local.ui.grid

import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.fastgallery.local.R
import com.fastgallery.local.core.perf.Perf
import com.fastgallery.local.data.media.MediaItem
import com.fastgallery.local.databinding.ItemMediaBinding
import com.fastgallery.local.image.AnimatedBadges
import com.fastgallery.local.image.ThumbRequest
import com.fastgallery.local.image.ThumbnailLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** SD5：phase1 铺上去之后等这么久没再滚，才发 phase2 精解（计划书 §4.5 第 4 条"停手 150ms"） */
private const val PHASE2_IDLE_MS = 150L

/**
 * 网格适配器。三条硬规矩（§6.4 / §18.1）：
 *
 * 1. 绑定前先取消上一个请求，并用 `tag = ref` 校验回调，防止复用后图片错位
 * 2. FLING 期间只画占位，停手 150ms 后才真正解码（低端机掉帧的头号原因）
 * 3. 解码尺寸 = 当前列宽（cellPx），绝不解原图
 *
 * 选中状态放在这里而不是 ViewModel：它跟 item 位置强绑定，`notifyItemChanged` 才够快。
 */
class GridAdapter(
    private val loader: ThumbnailLoader,
    private val badges: AnimatedBadges,
    private val onItemClick: (position: Int) -> Unit,
) : RecyclerView.Adapter<GridAdapter.Holder>() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val items = ArrayList<MediaItem>()
    private val selectedRefs = HashSet<String>()

    var cellPx: Int = 0
    var fastScrolling: Boolean = false
    var selectionMode: Boolean = false
        private set

    /**
     * SD1：首屏铺满打点（`thumb.firstOnScreen`，§2 T5 的采集点）。
     * 只跟**第一次**首屏：记下当时可见范围的全部 ref，谁先回来都行，全到齐打一行。
     */
    private var firstScreenRefs: Set<String>? = null
    private val firstScreenFilled = HashSet<String>()
    private var firstScreenStartMs = 0L
    private var firstScreenLogged = false

    /**
     * SD5：每格"真的贴上图"的时刻。
     * 为什么需要它：L2 全命中的时候，格子往往在 `trackFirstScreen` 的 post 回调之前就贴好了图，
     * 只靠"之后发生的 noteThumbShown"永远等不到，`thumb.firstOnScreen` 就不打了 —— 冷 L2 有数据、
     * 热 L2（验收要求 ≤150ms 的那条）反而没有数据。这里记一份"已贴图"，注册首屏时先把它们算进去。
     */
    private val shownAtMs = HashMap<String, Long>()

    /** GridActivity 首屏数据落地、且列表已布局后调一次 */
    fun trackFirstScreen(first: Int, last: Int, sinceMs: Long) {
        if (!Perf.enabled || firstScreenRefs != null) return
        if (first < 0 || last < first) return
        val refs = (first..last).mapNotNull { items.getOrNull(it)?.ref }.toSet()
        if (refs.isEmpty()) return
        firstScreenRefs = refs
        firstScreenFilled.clear()
        firstScreenStartMs = sinceMs
        // 已经贴好图的格子直接算"已铺满"（否则热 L2 这条链路永远打不出点）
        refs.forEach { ref ->
            val at = shownAtMs[ref]
            if (at != null && at >= sinceMs) firstScreenFilled.add(ref)
        }
        Perf.mark("thumb.track", "cells" to refs.size, "filled" to firstScreenFilled.size)
        if (firstScreenFilled.size >= refs.size) logFirstScreenMs(refs.size)
    }

    private fun logFirstScreenMs(cells: Int) {
        if (firstScreenLogged) return
        firstScreenLogged = true
        Perf.mark(
            "thumb.firstOnScreen",
            "ms" to (SystemClock.elapsedRealtime() - firstScreenStartMs),
            "cells" to cells,
            "cellPx" to cellPx,
        )
    }

    private fun noteThumbShown(ref: String) {
        if (!Perf.enabled) return
        shownAtMs[ref] = SystemClock.elapsedRealtime()
        val refs = firstScreenRefs ?: return
        if (firstScreenLogged || ref !in refs) return
        firstScreenFilled.add(ref)
        if (firstScreenFilled.size < refs.size) return
        logFirstScreenMs(refs.size)
    }

    fun item(position: Int): MediaItem = items[position]

    fun itemOrNull(position: Int): MediaItem? = items.getOrNull(position)

    /** R2：只读的「位置 → ref」，给触摸控制器判断这一格能不能选（越界返回 null） */
    fun refAt(position: Int): String? = items.getOrNull(position)?.ref

    fun submit(page: List<MediaItem>, reset: Boolean) {
        if (reset) {
            items.clear()
            selectedRefs.clear()
            selectionMode = false
            items.addAll(page)
            notifyDataSetChanged()
            return
        }
        if (page.isEmpty()) return
        val start = items.size
        items.addAll(page)
        notifyItemRangeInserted(start, page.size)
    }

    // ------------------------------------------------------------------ 多选

    fun selectedCount(): Int = selectedRefs.size

    fun isSelected(position: Int): Boolean = items.getOrNull(position)?.let { selectedRefs.contains(it.ref) } == true

    /** 删除用：把选中的项整批取出来（保持列表顺序，不交给 Set 打乱） */
    fun selectedItems(): List<MediaItem> = items.filter { selectedRefs.contains(it.ref) }

    fun enterSelection(position: Int) {
        selectionMode = true
        val item = items.getOrNull(position) ?: return
        selectedRefs.add(item.ref)
        notifyItemChanged(position)
    }

    fun toggle(position: Int) {
        val item = items.getOrNull(position) ?: return
        if (!selectedRefs.remove(item.ref)) selectedRefs.add(item.ref)
        notifyItemChanged(position)
        if (selectedRefs.isEmpty()) exitSelection()
    }

    /** 滑动选择：把 anchor..position 整段置为选中（跳过已选，减少刷新量） */
    fun selectRange(anchor: Int, position: Int) {
        val from = minOf(anchor, position).coerceAtLeast(0)
        val to = maxOf(anchor, position).coerceAtMost(items.size - 1)
        if (to < from) return
        for (index in from..to) {
            val item = items[index]
            if (selectedRefs.add(item.ref)) notifyItemChanged(index)
        }
    }

    fun toggleSelectAll() {
        if (selectedRefs.size == items.size) {
            clearSelection()
        } else {
            items.forEach { selectedRefs.add(it.ref) }
            notifyDataSetChanged()
        }
    }

    /**
     * R-01：把"已经加载进来的全部"选中并进入多选。
     * 调用前 ViewModel 已经把整目录拉完（[GridViewModel.loadAll]），所以这里的"全部"
     * 就是整个文件夹，而不是原来的"已加载的 200 条"。
     */
    fun selectAllLoaded() {
        if (items.isEmpty()) return
        selectionMode = true
        items.forEach { selectedRefs.add(it.ref) }
        notifyDataSetChanged()
    }

    fun clearSelection() {
        selectedRefs.clear()
        notifyDataSetChanged()
    }

    fun exitSelection() {
        selectionMode = false
        selectedRefs.clear()
        notifyDataSetChanged()
    }

    /**
     * 删除成功后按 ref 摘项（§11.5「删除后不到位移列表」）。
     *
     * 只对连续段调 `notifyItemRangeRemoved`：RecyclerView 会自己把后面的项补上来，
     * 滚动位置和未删项的绑定都不丢。绝不用 `notifyDataSetChanged` —— 那个会跳位置。
     *
     * 从后往前扫，保证删除时前面的下标仍然有效。
     */
    fun removeRefs(refs: Collection<String>): RemovedCount {
        if (refs.isEmpty() || items.isEmpty()) return RemovedCount(0, 0)
        val target = if (refs is Set<String>) refs else refs.toHashSet()
        var images = 0
        var videos = 0

        var end = items.size - 1
        while (end >= 0) {
            if (!target.contains(items[end].ref)) {
                end--
                continue
            }
            var start = end
            while (start > 0 && target.contains(items[start - 1].ref)) start--
            for (index in start..end) {
                if (items[index].isVideo) videos++ else images++
            }
            val count = end - start + 1
            items.subList(start, end + 1).clear()
            notifyItemRangeRemoved(start, count)
            end = start - 1
        }
        selectedRefs.removeAll(target)
        if (items.isEmpty()) selectionMode = false
        return RemovedCount(images, videos)
    }

    fun notifyRangeChanged(firstVisible: Int, lastVisible: Int) {
        if (items.isEmpty()) return
        val from = firstVisible.coerceIn(0, items.size - 1)
        val to = lastVisible.coerceIn(0, items.size - 1)
        if (to < from) return
        notifyItemRangeChanged(from, to - from + 1)
    }

    /**
     * 前后各一屏的预取；滚得越快越依赖它，所以只排轻量请求，不解码缩略图以外的东西。
     *
     * R2：`direction` > 0 表示刚才是往下滚（往位置大的方向），沿这个方向多取一屏、背面维持一屏；
     * 传 0（默认）时与 R1 完全相同。
     *
     * SD5：**视频不预取**（计划书 §4.5 第 5 条：抽帧只给可见格），图片请求带上 thumbUri。
     */
    fun prefetchAround(firstVisible: Int, lastVisible: Int, spanCount: Int, direction: Int = 0) {
        if (items.isEmpty() || cellPx <= 0) return
        val visibleCount = (lastVisible - firstVisible + 1).coerceAtLeast(1)
        val rows = (visibleCount + spanCount - 1) / spanCount
        val backRows = if (direction < 0) rows * 2 else rows
        val forwardRows = if (direction > 0) rows * 2 else rows
        val from = (firstVisible - backRows * spanCount).coerceAtLeast(0)
        val to = (lastVisible + forwardRows * spanCount).coerceAtMost(items.size - 1)
        if (to < from) return
        val requests = ArrayList<ThumbRequest>(to - from + 1)
        for (index in from..to) {
            val item = items[index]
            if (item.isVideo) continue
            requests.add(item.toThumbRequest())
        }
        loader.prefetch(requests, cellPx)
    }

    /**
     * SD5：进目录后预热前 [screens] 屏的 phase1（小图、2 并发）。
     * 优先级高于普通预取、低于可见项；预热出来的小图直接进 L1/L2，可见格绑定时就是命中。
     */
    fun warmAround(firstVisible: Int, lastVisible: Int, spanCount: Int, screens: Int = 2) {
        if (items.isEmpty() || cellPx <= 0) return
        val visibleCount = (lastVisible - firstVisible + 1).coerceAtLeast(1)
        val rows = (visibleCount + spanCount - 1) / spanCount
        val from = firstVisible.coerceIn(0, items.size - 1)
        val to = (lastVisible + rows * spanCount * (screens - 1)).coerceAtMost(items.size - 1)
        if (to < from) return
        val requests = ArrayList<ThumbRequest>(to - from + 1)
        for (index in from..to) {
            val item = items[index]
            if (item.isVideo) continue
            requests.add(item.toThumbRequest())
        }
        loader.prefetchSmall(requests)
    }

    /** SD5：从 [from] 起最多 [count] 条做成请求（给"把当前目录钉在 L2"用） */
    fun requestsFrom(from: Int, count: Int): List<ThumbRequest> {
        if (items.isEmpty() || count <= 0) return emptyList()
        val start = from.coerceIn(0, items.size - 1)
        val end = (start + count - 1).coerceAtMost(items.size - 1)
        return (start..end).map { items[it].toThumbRequest() }
    }

    private fun MediaItem.toThumbRequest(): ThumbRequest = ThumbRequest(
        ref = ref,
        modified = modified,
        isRemovable = isRemovable,
        isVideo = isVideo,
        thumbUri = thumbUri,
        name = name,
    )

    fun cancel() {
        scope.cancel()
    }

    // ------------------------------------------------------------------ RecyclerView 回调

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemMediaBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = items[position]
        holder.bind(item, isSelected(position), cellPx, fastScrolling, selectionMode)
        holder.binding.root.setOnClickListener {
            val current = holder.bindingAdapterPosition
            if (current != RecyclerView.NO_POSITION) onItemClick(current)
        }
    }

    override fun onViewRecycled(holder: Holder) {
        holder.recycle()
        super.onViewRecycled(holder)
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        cancel()
        super.onDetachedFromRecyclerView(recyclerView)
    }

    inner class Holder(val binding: ItemMediaBinding) : RecyclerView.ViewHolder(binding.root) {

        private var job: Job? = null
        private var badgeJob: Job? = null

        fun bind(item: MediaItem, selected: Boolean, cellPx: Int, fastScrolling: Boolean, selectionMode: Boolean) {
            job?.cancel()
            badgeJob?.cancel()
            // R-05 的渐隐动画会改 alpha，复用前必须复位，否则划过一屏"半透明图"
            binding.root.alpha = 1f
            // tag 校验：复用后旧请求回来不能覆盖新图（图库类 App 最常见的错位 bug）
            binding.image.tag = item.ref
            binding.image.setImageDrawable(null)

            var badge = if (item.isVideo) {
                // 卡上视频直扫不读时长（§5.5 性能预算），未知时长时退成"视频"二字
                item.badge ?: binding.root.context.getString(R.string.video_badge)
            } else {
                item.badge
            }
            // R-06：静态 WebP / AVIF / HEIC 不再打角标；动图靠文件头判定后补上
            if (!item.isVideo && badge == null && badges.isCandidate(item)) {
                badge = badges.cached(item)
                if (badge == null && !badges.isKnown(item)) {
                    badgeJob = scope.launch {
                        val label = badges.resolve(item)
                        if (binding.image.tag == item.ref) showBadge(label)
                    }
                }
            }
            showBadge(badge)
            binding.playIcon.visibility = if (item.isVideo) View.VISIBLE else View.GONE

            binding.selectionScrim.visibility = if (selected) View.VISIBLE else View.GONE
            binding.selectionCheck.visibility = if (selected) View.VISIBLE else View.GONE

            if (fastScrolling || cellPx <= 0) return

            // SD5 两段式：同一个格子、同一个 ImageView，先铺 160px 小图，停手后换列宽精解图。
            // 不加新控件、不改布局，tag 校验照旧 —— 复用后旧请求回来照样覆盖不了新图。
            val request = item.toThumbRequest()
            job = scope.launch {
                val small = loader.loadSmall(request)
                if (binding.image.tag != item.ref) return@launch
                if (small != null) {
                    binding.image.setImageBitmap(small)
                    if (Perf.enabled) noteThumbShown(item.ref)
                }

                // phase2 只在"停手"时才发：滚动中把这一格交给停手后的重绑（不在这里排队）
                delay(PHASE2_IDLE_MS)
                if (fastScrolling) return@launch
                val exact = loader.loadExact(request, cellPx)
                if (binding.image.tag == item.ref && exact != null) {
                    binding.image.setImageBitmap(exact)
                    // 首屏只管"格子有没有图"：L2 命中时 small 可能早被淘汰、只有 exact 在，也算铺满
                    if (Perf.enabled) noteThumbShown(item.ref)
                }
            }
        }

        private fun showBadge(label: String?) {
            if (label == null) {
                binding.badge.visibility = View.GONE
            } else {
                binding.badge.text = label
                binding.badge.visibility = View.VISIBLE
            }
        }

        fun recycle() {
            job?.cancel()
            badgeJob?.cancel()
            job = null
            badgeJob = null
            binding.image.tag = null
            binding.image.setImageDrawable(null)
        }
    }

    /** 删掉的图片/视频各几条，用于修正副标题计数 */
    data class RemovedCount(val images: Int, val videos: Int)
}
