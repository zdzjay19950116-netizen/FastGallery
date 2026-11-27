package com.fastgallery.local.ui.folders

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.fastgallery.local.R
import com.fastgallery.local.core.perf.Perf
import com.fastgallery.local.databinding.ItemAllPhotosBinding
import com.fastgallery.local.databinding.ItemFolderBinding
import com.fastgallery.local.databinding.ItemVolumeHeaderBinding
import com.fastgallery.local.image.CoverLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 文件夹页适配器。只做三件事：绑文字、异步取四宫格封面、显示多选态。
 *
 * 封面回调必须校验 tag（同 §18.1 的防错位思路）：卡片被复用后旧任务回来不能覆盖新图。
 * 三类行：卷分组标题（占满一行）、全部照片（占满一行，横向卡片）、普通文件夹卡片。
 *
 * R1 起 [submit] 会按 key 增量刷新：删掉的卡片走 remove 动画（渐隐），
 * 其余情况仍整表刷新。多选态走 [setSelection]，只重绑勾选样式、不重取封面。
 */
class FoldersAdapter(
    private val coverLoader: CoverLoader,
    private val coverCellSize: Int,
    private val allPhotosCellSize: Int,
    private val onCardClick: (FolderListItem.Card) -> Unit,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private var items: List<FolderListItem> = emptyList()

    private var selectionMode: Boolean = false
    private var selectedKeys: Set<String> = emptySet()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** SD1：一次滑动发起了多少个封面请求（`cover.requests`）。只在主线程 bind 里累加 */
    private var coverRequests = 0
    private var coverRequestsLogged = 0
    private var coverRequestWindowAt = 0L

    /**
     * SD1 埋点：按 1 秒窗口节流打一行。快滑时这是"几百个解码任务同时压卡"的直接证据，
     * 只看累计数没有意义，所以窗口内计数才是 §2 T6 要的口径。
     */
    private fun noteCoverRequest() {
        if (!Perf.enabled) return
        coverRequests++
        val now = Perf.nowMs()
        if (coverRequestWindowAt == 0L) {
            coverRequestWindowAt = now
            return
        }
        if (now - coverRequestWindowAt < REQUEST_LOG_WINDOW_MS) return
        Perf.mark(
            "cover.requests",
            "windowMs" to (now - coverRequestWindowAt),
            "count" to (coverRequests - coverRequestsLogged),
            "total" to coverRequests,
        )
        coverRequestWindowAt = now
        coverRequestsLogged = coverRequests
    }

    /** 当前可选的 key（"全部照片"不在其中） */
    fun selectableKeys(): List<String> =
        items.filterIsInstance<FolderListItem.Card>().filter { !it.allPhotos }.map { it.key }

    /** 当前列表里的全部文件夹卡片（不含"全部照片"），顺序与列表一致 */
    fun currentCards(): List<FolderListItem.Card> =
        items.filterIsInstance<FolderListItem.Card>().filter { !it.allPhotos }

    /** 按 key 找当前列表里的文件夹卡片（重试删除时取张数用） */
    fun findCard(key: String): FolderListItem.Card? =
        items.filterIsInstance<FolderListItem.Card>().firstOrNull { !it.allPhotos && it.key == key }

    /**
     * R2：position → 文件夹 key。卷标题、"全部照片"、越界一律返回 null，
     * 触摸控制器据此判断这一格能不能长按 / 滑动选中。
     */
    fun keyAt(position: Int): String? {
        val card = items.getOrNull(position) as? FolderListItem.Card ?: return null
        return if (card.allPhotos) null else card.key
    }

    /**
     * R2 滑动选择：把 anchor..position 之间的文件夹卡片整段加进选中，返回本次新增的 key。
     * 卷标题与"全部照片"直接跳过；勾选样式走 [PAYLOAD_SELECTION] 局部刷新 ——
     * 不能整表重绑，否则拖动时四宫格封面会闪。
     */
    fun selectRange(anchor: Int, position: Int): Set<String> {
        if (items.isEmpty()) return emptySet()
        val from = minOf(anchor, position).coerceIn(0, items.size - 1)
        val to = maxOf(anchor, position).coerceIn(0, items.size - 1)
        val added = LinkedHashSet<String>()
        for (index in from..to) {
            val key = keyAt(index) ?: continue
            if (key !in selectedKeys) added.add(key)
        }
        if (added.isEmpty()) return emptySet()
        // 本地先亮：不等下一帧 state 回灌，拖动时勾选跟手
        selectedKeys = selectedKeys + added
        selectionMode = true
        for (index in from..to) {
            if (keyAt(index) != null) notifyItemChanged(index, PAYLOAD_SELECTION)
        }
        return added
    }

    fun submit(newItems: List<FolderListItem>) {
        val old = items
        if (old == newItems) return
        items = newItems
        if (!notifyStructuralChange(old, newItems)) notifyDataSetChanged()
    }

    /**
     * 只在"增删若干项、其余顺序不变"时做增量通知，这样被删掉的卡片才有 remove 动画。
     * 顺序变了（排序、置顶）或只是内容变了就返回 false，交给整表刷新。
     */
    private fun notifyStructuralChange(old: List<FolderListItem>, new: List<FolderListItem>): Boolean {
        val change = structuralChange(old.map { keyOf(it) }, new.map { keyOf(it) }) ?: return false
        val (removed, added) = change
        removed.sortedDescending().forEach { notifyItemRemoved(it) }
        added.sorted().forEach { notifyItemInserted(it) }
        return true
    }

    private fun keyOf(item: FolderListItem): String = when (item) {
        is FolderListItem.Header -> "h:${item.key}"
        is FolderListItem.Card -> if (item.allPhotos) "c:all" else "c:${item.key}"
    }

    fun setSelection(active: Boolean, keys: Set<String>) {
        if (selectionMode == active && selectedKeys == keys) return
        selectionMode = active
        selectedKeys = keys
        // 带 payload：只重绑勾选样式，封面不闪
        notifyItemRangeChanged(0, itemCount, PAYLOAD_SELECTION)
    }

    fun cancel() {
        scope.cancel()
    }

    override fun getItemCount(): Int = items.size

    override fun getItemViewType(position: Int): Int = when (val item = items[position]) {
        is FolderListItem.Header -> TYPE_HEADER
        is FolderListItem.Card -> if (item.allPhotos) TYPE_ALL_PHOTOS else TYPE_CARD
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            TYPE_HEADER -> HeaderHolder(ItemVolumeHeaderBinding.inflate(inflater, parent, false))
            TYPE_ALL_PHOTOS -> AllPhotosHolder(ItemAllPhotosBinding.inflate(inflater, parent, false))
            else -> CardHolder(ItemFolderBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isNotEmpty() && payloads.all { it === PAYLOAD_SELECTION } && holder is CardHolder) {
            val item = items[position]
            if (item is FolderListItem.Card) holder.bindSelection(item)
            return
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = items[position]) {
            is FolderListItem.Header -> (holder as HeaderHolder).bind(item)
            is FolderListItem.Card ->
                if (item.allPhotos) {
                    (holder as AllPhotosHolder).bind(item)
                } else {
                    (holder as CardHolder).bind(item)
                }
        }
    }

    private class HeaderHolder(private val binding: ItemVolumeHeaderBinding) :
        RecyclerView.ViewHolder(binding.root) {
        fun bind(item: FolderListItem.Header) {
            binding.headerTitle.text = item.title
        }
    }

    private inner class AllPhotosHolder(private val binding: ItemAllPhotosBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(item: FolderListItem.Card) {
            val context = binding.root.context
            binding.name.text = item.title
            binding.count.text = countText(context, item)
            binding.cover.tag = item.key
            binding.cover.setImageDrawable(null)
            binding.root.setOnClickListener { onCardClick(item) }
            if (item.refs.isEmpty()) return
            noteCoverRequest()
            scope.launch {
                val bitmap = coverLoader.load(item.refs, allPhotosCellSize)
                if (binding.cover.tag == item.key) {
                    binding.cover.setImageBitmap(bitmap)
                }
            }
        }
    }

    private inner class CardHolder(private val binding: ItemFolderBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(item: FolderListItem.Card) {
            val context = binding.root.context
            binding.name.text = item.title
            binding.count.text = countText(context, item)
            binding.cover.tag = item.key
            binding.cover.setImageDrawable(null)
            binding.root.setOnClickListener { onCardClick(item) }
            bindSelection(item)

            if (item.refs.isEmpty()) return
            noteCoverRequest()
            scope.launch {
                val bitmap = coverLoader.load(item.refs, coverCellSize)
                if (binding.cover.tag == item.key) {
                    binding.cover.setImageBitmap(bitmap)
                }
            }
        }

        /** 多选态：每张卡片显示圆圈，选中的再加遮罩；不在多选态时都不显示 */
        fun bindSelection(item: FolderListItem.Card) {
            val selected = selectionMode && item.key in selectedKeys
            binding.selectionScrim.visibility = if (selected) View.VISIBLE else View.GONE
            binding.selectionCheck.visibility = if (selectionMode) View.VISIBLE else View.GONE
            binding.selectionCheck.setBackgroundResource(
                if (selected) R.drawable.bg_check_selected else R.drawable.bg_check_ring,
            )
            // A2：勾号只在选中时出现。R3 的 ic_check 是白色实心盘，未选中态会把空心圈整个盖成白块，
            // 和 bg_check_ring 注释里的"半透明深底 + 白描边"对不上；现在勾号单独一层，橙色盘面只管底色。
            binding.selectionCheck.setImageResource(if (selected) R.drawable.ic_check else 0)
        }
    }

    /** P5：有视频时显示"x 张 · y 视频"，纯图片目录保持原来的"x 张" */
    private fun countText(context: Context, item: FolderListItem.Card): String =
        if (item.videoCount > 0) {
            context.getString(R.string.folder_count_videos, item.count, item.videoCount)
        } else {
            context.getString(R.string.folder_count, item.count)
        }

    companion object {
        const val TYPE_HEADER = 1
        const val TYPE_CARD = 2
        const val TYPE_ALL_PHOTOS = 3

        /** 半跨行（标题 / 全部照片）判定，Activity 的 SpanSizeLookup 用它 */
        fun isFullSpan(viewType: Int): Boolean = viewType == TYPE_HEADER || viewType == TYPE_ALL_PHOTOS

        /** 选择态变化的局部刷新标记 */
        private val PAYLOAD_SELECTION = Any()

        /** SD1：`cover.requests` 的统计窗口 */
        private const val REQUEST_LOG_WINDOW_MS = 1000L

        /** 供单测复用：同一套"增删才算结构变化"的判定。返回 (被删位置, 新增位置)，不算结构变化时返回 null */
        internal fun structuralChange(old: List<String>, new: List<String>): Pair<List<Int>, List<Int>>? {
            if (old == new) return null
            val newSet = new.toSet()
            val oldSet = old.toSet()
            val removed = old.indices.filter { old[it] !in newSet }
            val added = new.indices.filter { new[it] !in oldSet }
            if (removed.isEmpty() && added.isEmpty()) return null
            // 去掉增删的项之后，两边剩下的必须一模一样，否则就是"重排"，不能按位置通知
            if (old.filter { it in newSet } != new.filter { it in oldSet }) return null
            return removed to added
        }
    }
}
