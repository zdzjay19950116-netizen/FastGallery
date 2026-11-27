package com.fastgallery.local.ui.folders

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import androidx.recyclerview.widget.RecyclerView
import com.fastgallery.local.R
import com.fastgallery.local.core.perf.Perf
import com.fastgallery.local.databinding.ItemAllPhotosBinding
import com.fastgallery.local.databinding.ItemFolderBinding
import com.fastgallery.local.databinding.ItemVolumeHeaderBinding
import com.fastgallery.local.image.CoverLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 文件夹页适配器。只做三件事：绑文字、异步取封面、显示多选态。
 *
 * 封面回调必须校验 tag（同 §18.1 的防错位思路）：卡片被复用后旧任务回来不能覆盖新图。
 * 三类行：卷分组标题（占满一行）、全部照片（占满一行，横向卡片）、普通文件夹卡片。
 *
 * R1 起 [submit] 会按 key 增量刷新：删掉的卡片走 remove 动画（渐隐），
 * 其余情况仍整表刷新。多选态走 [setSelection]，只重绑勾选样式、不重取封面。
 *
 * SD6 起封面有三条新规矩（计划书 §4.6）：
 * 1. **滚动门控**：`DRAGGING/SETTLING` 期间一个解码都不发，只吃 `CoverLoader` 内存里现成的；
 *    停手由 Activity 调 [flushCovers]，分两波：先 refs[0] 铺满整卡，再补成四宫格。
 * 2. **Job + tag 双保险**：绑新内容 / 回收时先 `cancel()`，回来时再比 tag。
 * 3. **重绑不重取**：同一张卡因为进度条、选中之类的原因被整表重绑时，封面状态原样保留，不闪不重解。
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

    private var recycler: RecyclerView? = null

    /** true = 列表静止。滚动中不发任何封面请求（§4.6 第 4 条） */
    private var scrollIdle: Boolean = true

    /** 停手后的批量发起（两波：单图 → 四宫格） */
    private var flushWave: Job? = null

    /** SD1：一次滑动发起了多少个封面请求（`cover.requests`）。只在主线程累加 */
    private var coverRequests = 0
    private var coverRequestsLogged = 0
    private var coverRequestWindowAt = 0L

    fun attachRecycler(recyclerView: RecyclerView) {
        recycler = recyclerView
    }

    /**
     * 滚动状态：`DRAGGING/SETTLING` 一律当"还在动"。
     * 一进入动就撤掉在飞的任务（卡上只有 2 个封面名额，别让旧任务把新的堵在后面）。
     */
    fun setScrollIdle(idle: Boolean) {
        if (scrollIdle == idle) return
        scrollIdle = idle
        if (!idle) {
            flushWave?.cancel()
            flushWave = null
            visibleSlots().forEach { it.cancelJob() }
        }
    }

    /**
     * 停手后由 Activity 在 120ms 后调用（§4.6 第 4 条）。
     *
     * 为什么分两波而不是"每张卡自己跑完两段"：整屏 8 张卡同时进来时，
     * 如果每张卡先解单图再解四宫格，会有一半卡片还在解单图、另一半已经开始拼 4 张，
     * 停手 300ms 内"当前屏全部补齐"就压不住。先让所有卡都有颜色，再统一拼。
     */
    fun flushCovers() {
        // 只发"还没人管"的槽：滚动中绑的卡没有任务，要靠这一波；停手后新绑的卡在 bind 里已经自己发了，
        // 再发一遍会把同一个解码做两次（实测 `cover.requests` 翻倍、四宫格晚 120ms）
        val slots = visibleSlots().filter { it.needsCoverWork() }
        if (slots.isEmpty()) return
        flushWave?.cancel()
        flushWave = scope.launch {
            if (!scrollIdle) return@launch
            slots.forEach { it.beginRequest() }
            // 第一波：单图铺满整卡（目标 ≤50ms/张，卡上并发 2 由 CoverLoader 限死）
            slots.map { slot -> async { slot.loadSinglePhase() } }.awaitAll()
            if (!scrollIdle) return@launch
            // 第二波：四宫格补齐（各自一个 job，卡片回收时能被单独取消）
            slots.forEach { it.startGridPhase() }
        }
    }

    fun cancel() {
        flushWave?.cancel()
        scope.cancel()
    }

    /** 当前挂在屏幕上的封面槽（回收后就从 RecyclerView 里消失了，所以这就是"可见项"） */
    private fun visibleSlots(): List<CoverSlot> {
        val rv = recycler ?: return emptyList()
        val out = ArrayList<CoverSlot>(rv.childCount)
        for (index in 0 until rv.childCount) {
            when (val holder = rv.getChildViewHolder(rv.getChildAt(index))) {
                is CardHolder -> if (holder.slot.hasItem()) out.add(holder.slot)
                is AllPhotosHolder -> if (holder.slot.hasItem()) out.add(holder.slot)
            }
        }
        return out
    }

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

    /** SD6：回收就把任务撤掉、tag 清掉，晚到的结果一律贴不上 */
    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        when (holder) {
            is CardHolder -> holder.slot.recycle()
            is AllPhotosHolder -> holder.slot.recycle()
        }
        super.onViewRecycled(holder)
    }

    /** 列表整段重建（换卷 / 换排序）时，旧槽位上的任务也要停 */
    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        recycler = null
        super.onDetachedFromRecyclerView(recyclerView)
    }

    private class HeaderHolder(private val binding: ItemVolumeHeaderBinding) :
        RecyclerView.ViewHolder(binding.root) {
        fun bind(item: FolderListItem.Header) {
            binding.headerTitle.text = item.title
        }
    }

    private inner class AllPhotosHolder(private val binding: ItemAllPhotosBinding) :
        RecyclerView.ViewHolder(binding.root) {

        val slot = CoverSlot(binding.cover, allPhotosCellSize)

        fun bind(item: FolderListItem.Card) {
            val context = binding.root.context
            binding.name.text = item.title
            binding.count.text = countText(context, item)
            binding.root.setOnClickListener { onCardClick(item) }
            slot.bind(item)
        }
    }

    private inner class CardHolder(private val binding: ItemFolderBinding) :
        RecyclerView.ViewHolder(binding.root) {

        val slot = CoverSlot(binding.cover, coverCellSize)

        fun bind(item: FolderListItem.Card) {
            val context = binding.root.context
            binding.name.text = item.title
            binding.count.text = countText(context, item)
            binding.root.setOnClickListener { onCardClick(item) }
            bindSelection(item)
            slot.bind(item)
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

    /**
     * 一张卡片的封面槽：两段式（粗版整卡 → 四宫格）、滚动门控、Job + tag 双保险都在这里。
     *
     * 槽只持有 ImageView，不持有 Holder：这样"整屏一起发起"可以直接按槽遍历（见 [visibleSlots]）。
     */
    private inner class CoverSlot(private val view: ImageView, private val cellSize: Int) {

        /** 第一段（粗版）与第二段（四宫格）各一个 Job：回收时一起撤，第二段发起时不会误杀第一段 */
        private var singleJob: Job? = null
        private var gridJob: Job? = null
        private var card: FolderListItem.Card? = null

        /** 0 = 还是底色，1 = 粗版整卡，2 = 四宫格 */
        private var phase = 0

        /** `cover.firstCard` 的起点：停手后批量发起的时刻（不是 bind 时刻） */
        private var requestAt = 0L
        private var firstLogged = false

        fun hasItem(): Boolean = card != null

        /** 还差图、而且没有任务在跑（批量发起只挑这种） */
        fun needsCoverWork(): Boolean = card?.refs?.isNotEmpty() == true && phase < 2 && !hasJob()

        fun bind(item: FolderListItem.Card) {
            val previous = card
            // 同一张卡、同样的封面源：只是被整表重绑（进度条 / 选中 / 张数变了），封面状态原样保留
            val reusable = previous != null && previous.key == item.key && previous.refs == item.refs &&
                previous.coverModified == item.coverModified && view.tag == item.key
            card = item
            if (!reusable) {
                cancelJob()
                phase = 0
                firstLogged = false
                requestAt = 0L
                view.tag = item.key
                view.setImageDrawable(null)
                // 滚动中不发起解码，只吃内存里现成的（来回滑不该再把卡打一遍）
                if (item.refs.isNotEmpty()) {
                    val composed = coverLoader.peek(item.refs, cellSize, item.coverModified)
                    if (composed != null) {
                        view.setImageBitmap(composed)
                        phase = 2
                    } else {
                        val coarse = coverLoader.peekSingle(item.refs.first(), cellSize, item.coverModified)
                        if (coarse != null) {
                            view.setImageBitmap(coarse)
                            phase = 1
                        }
                    }
                }
            }
            // 静止时会自己补图（慢速滑动 / 首屏落地都属于"静止"）
            if (item.refs.isNotEmpty() && scrollIdle && phase < 2 && !hasJob()) {
                requestBoth()
            }
        }

        private fun hasJob(): Boolean = singleJob != null || gridJob != null

        /** 走完两段：先粗版铺满，再四宫格替换 */
        private fun requestBoth() {
            if (phase >= 2 || card == null) return
            beginRequest()
            cancelJob()
            singleJob = scope.launch {
                loadSinglePhase()
                if (!scrollIdle) return@launch
                startGridPhase()
            }
        }

        /** 口径起点 + 请求计数（`cover.requests` 只算真发起的解码） */
        fun beginRequest() {
            requestAt = Perf.nowMs()
            noteCoverRequest()
        }

        /** 第一段：refs[0] 铺满整卡。目标 ≤50ms（只读 APP1 内嵌缩略图）。
         *  SD7：库里已有该目录的 96px blob 时，先解那 2KB（≈0.3ms），不用读卡 */
        suspend fun loadSinglePhase() {
            val item = card ?: return
            if (phase >= 1 || view.tag != item.key) return
            if (requestAt == 0L) beginRequest()
            val mini = coverLoader.miniBytes(item.volumeId, item.path, item.coverModified)
            val single = coverLoader.loadSingle(
                item.refs.first(), cellSize, item.coverModified, item.isRemovable, mini,
            )
            if (view.tag == item.key && single != null) {
                view.setImageBitmap(single)
                phase = 1
                logFirst(if (mini != null) "mini" else "single")
            }
        }

        /** 第二段：四宫格。**不自动接在第一段后面**，由 [flushCovers] 统一在"整屏都有颜色"之后发起 */
        fun startGridPhase() {
            val item = card ?: return
            if (phase >= 2) return
            if (requestAt == 0L) beginRequest()
            gridJob?.cancel()
            gridJob = scope.launch {
                val composed = coverLoader.load(item.refs, cellSize, item.coverModified, item.isRemovable)
                if (view.tag == item.key && composed != null) {
                    view.setImageBitmap(composed)
                    phase = 2
                    logFirst("grid")
                }
            }
        }

        fun cancelJob() {
            singleJob?.cancel()
            gridJob?.cancel()
            singleJob = null
            gridJob = null
        }

        fun recycle() {
            cancelJob()
            view.tag = null
            view.setImageDrawable(null)
            card = null
            phase = 0
        }

        /** T6 采集点：停手（批量发起）到这张卡出第一张图 */
        private fun logFirst(label: String) {
            if (firstLogged || requestAt == 0L) return
            firstLogged = true
            if (!Perf.enabled) return
            Perf.mark(
                "cover.firstCard",
                "ms" to (Perf.nowMs() - requestAt),
                "phase" to label,
                "cell" to cellSize,
                "path" to (card?.path?.takeLast(24) ?: ""),
            )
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
