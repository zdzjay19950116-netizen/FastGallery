package com.fastgallery.local.ui.grid

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.widget.ImageView
import android.widget.RadioGroup
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.doOnLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.fastgallery.local.R
import com.fastgallery.local.core.ServiceLocator
import com.fastgallery.local.core.log.Lg
import com.fastgallery.local.core.perf.Perf
import com.fastgallery.local.core.permission.PermissionHelper
import com.fastgallery.local.core.ui.applySystemBarInsets
import com.fastgallery.local.data.media.MediaItem
import com.fastgallery.local.data.prefs.SortKey
import com.fastgallery.local.databinding.ActivityGridBinding
import com.fastgallery.local.delete.DeleteFailureReason
import com.fastgallery.local.delete.DeleteItem
import com.fastgallery.local.delete.DeleteMode
import com.fastgallery.local.delete.DeleteOutcome
import com.fastgallery.local.image.ThumbnailLoader
import com.fastgallery.local.media.VideoLauncher
import com.fastgallery.local.ui.common.tintDangerPositive
import com.fastgallery.local.ui.trash.TrashActivity
import com.fastgallery.local.ui.viewer.ViewerActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * 网格页（§11.3）：一个文件夹或"全部照片"的缩略图墙。
 *
 * P3 浏览 + 多选，P4 查看器，P5 视频，P6 删除闭环：
 * 长按多选 → 底部删除条 → 确认（可关）→ 直删 / 系统确认框 / 进回收站 → 按 ref 局部摘项。
 */
class GridActivity : AppCompatActivity() {

    private lateinit var binding: ActivityGridBinding
    private lateinit var adapter: GridAdapter
    private lateinit var layoutManager: GridLayoutManager

    private val viewModel: GridViewModel by viewModels {
        GridViewModel.factory(
            repository = ServiceLocator.gridRepository,
            prefs = ServiceLocator.viewPrefs,
            sortPrefs = ServiceLocator.sortPrefs,
            volumeId = intent.getStringExtra(EXTRA_VOLUME_ID).orEmpty(),
            folderPath = intent.getStringExtra(EXTRA_FOLDER_PATH).orEmpty(),
            allPhotos = intent.getBooleanExtra(EXTRA_ALL_PHOTOS, false),
        )
    }

    private val spanPrefs by lazy { getSharedPreferences(PREFS_NAME, MODE_PRIVATE) }
    private var spanCount = DEFAULT_SPAN
    private var totalCount = 0

    /** P5：目录里的视频数；副标题和查看器总数都按"开关是否打开"算 */
    private var totalVideoCount = 0
    private var idleJob: kotlinx.coroutines.Job? = null

    /** R2：最近一次滚动的方向（1 往下 / -1 往上 / 0 不动），预取沿这个方向多取一屏 */
    private var lastScrollDirection = 0

    /** P4：从查看器返回 / 重建后要恢复到的位置（-1 表示不需要恢复） */
    private var pendingScrollPosition = -1
    private var pendingScrollOffset = 0

    /** 打开过查看器：查看器会把缩略图 L1 清掉，回来时要重新绑一次可见项 */
    private var reopenedFromViewer = false

    /** P5：刚从外部播放器回来，要重扫当前目录（播放器里可能删/改了文件，§8） */
    private var pendingExternalRefresh = false

    private lateinit var scrollListener: RecyclerView.OnScrollListener

    /** SD1：进网格页的时刻，`thumb.firstOnScreen` 用它算"从打开到首屏铺满" */
    private val gridOpenAtMs = SystemClock.elapsedRealtime()

    // ------------------------------------------------------------------ P6 删除状态

    private var deleting = false

    /** R-05：渐隐动画进行中，忽略点击，避免动画对象被复用 */
    private var removingAnim = false

    /** R-01：正在"拉完整目录再全选" */
    private var selectAllLoading = false

    /** 查看器是带结果回来的：在查看器里删了图，网格要按 ref 摘掉（R-03） */
    private val viewerLauncher: ActivityResultLauncher<Intent> =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            reopenedFromViewer = true
            if (result.resultCode == Activity.RESULT_OK) {
                val refs = result.data?.getStringArrayListExtra(ViewerActivity.EXTRA_DELETED_REFS)
                if (!refs.isNullOrEmpty()) {
                    applyRemoved(refs.toHashSet())
                }
            }
        }

    /** 系统确认框的批次队列：每批 ≤200（§9.2），逐批弹，用户取消就整条停下 */
    private data class SystemBatch(val request: IntentSenderRequest, val items: List<DeleteItem>)

    private val systemBatches = ArrayDeque<SystemBatch>()
    private val systemConfirmed = ArrayList<DeleteItem>()
    private var systemCancelled = false

    private val systemDeleteLauncher: ActivityResultLauncher<IntentSenderRequest> =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
            val batch = systemBatches.removeFirstOrNull()
            if (result.resultCode == Activity.RESULT_OK && batch != null) {
                systemConfirmed.addAll(batch.items)
            } else {
                systemCancelled = true
                systemBatches.clear()
            }
            val next = systemBatches.firstOrNull()
            if (next != null) {
                runCatching { systemDeleteLauncher.launch(next.request) }.onFailure { onSystemFlowFinished() }
            } else {
                onSystemFlowFinished()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityGridBinding.inflate(layoutInflater)
        setContentView(binding.root)
        // P7：网格页底部的删除条与最后一行格子都要躲开手势条（§10 共性）
        applySystemBarInsets(binding.root)

        spanCount = spanPrefs.getInt(KEY_SPAN, DEFAULT_SPAN).coerceIn(GridTouchController.MIN_SPAN, GridTouchController.MAX_SPAN)
        totalCount = intent.getIntExtra(EXTRA_COUNT, 0)
        totalVideoCount = intent.getIntExtra(EXTRA_VIDEO_COUNT, 0)
        pendingScrollPosition = savedInstanceState?.getInt(STATE_FIRST_POSITION, -1) ?: -1
        pendingScrollOffset = savedInstanceState?.getInt(STATE_FIRST_OFFSET, 0) ?: 0
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { getString(R.string.grid_title) }

        layoutManager = GridLayoutManager(this, spanCount)
        binding.recycler.layoutManager = layoutManager
        // 网格不需要 item 动画：滚动时任何动画都在抢帧
        binding.recycler.itemAnimator = null
        // R2 实测：这里加 setHasFixedSize(true) 反而把"每 10 次滑动 2 个抖动帧"变成 10 个
        // （0.33% → 1.65%，同一手势同一目录，p99 都在 30ms），按"用数据说话"撤掉，别再改回来。
        // 依据见 docs/progress.md 的 R2 段。

        adapter = GridAdapter(
            loader = ServiceLocator.thumbnailLoader,
            badges = ServiceLocator.animatedBadges,
            onItemClick = { position -> onItemTap(position) },
        )
        binding.recycler.adapter = adapter

        binding.recycler.addOnItemTouchListener(
            GridTouchController(
                context = this,
                recycler = binding.recycler,
                adapter = adapter,
                currentSpan = { spanCount },
                onSpanChanged = { span -> applySpan(span) },
                onSelectionChanged = { syncSelectionUi() },
            ),
        )

        scrollListener = object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                val flinging = newState == RecyclerView.SCROLL_STATE_SETTLING
                adapter.fastScrolling = flinging
                if (flinging) {
                    idleJob?.cancel()
                    return
                }
                // 停手 150ms 后再把可见范围重新绑一次：FLING 期间只画了占位
                idleJob?.cancel()
                idleJob = lifecycleScope.launch {
                    delay(IDLE_RELOAD_MS)
                    val range = visibleRange()
                    adapter.notifyRangeChanged(range.first, range.second)
                    adapter.prefetchAround(range.first, range.second, spanCount, lastScrollDirection)
                    // SD5：停手后把当前窗口的前 200 条钉在 L2，翻回去不再重解
                    pinVisibleWindow()
                }
            }

            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                // R2：记下滚动方向，停手后的预取沿这个方向多取一屏
                if (dy != 0) lastScrollDirection = if (dy > 0) 1 else -1
                if (dy <= 0) return
                val last = layoutManager.findLastVisibleItemPosition()
                if (last != RecyclerView.NO_POSITION && last >= adapter.itemCount - PAGE_TRIGGER) {
                    viewModel.loadMore()
                }
            }
        }
        binding.recycler.addOnScrollListener(scrollListener)

        binding.toolbar.title = title
        binding.toolbar.subtitle = subtitleText()
        binding.toolbar.inflateMenu(R.menu.menu_grid)
        binding.toolbar.menu.findItem(R.id.action_show_videos).isChecked = viewModel.showVideos
        binding.toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_sort -> {
                    showSortDialog()
                    true
                }
                R.id.action_show_videos -> {
                    item.isChecked = !item.isChecked
                    val enabled = item.isChecked
                    reloadKeepingPosition { viewModel.setShowVideos(enabled) }
                    true
                }
                R.id.action_trash -> {
                    startActivity(Intent(this, TrashActivity::class.java))
                    true
                }
                else -> false
            }
        }
        binding.toolbar.setNavigationOnClickListener {
            if (adapter.selectionMode) {
                exitSelection()
            } else {
                finish()
            }
        }
        binding.selectAll.setOnClickListener { toggleSelectAll() }
        binding.deleteSelected.setOnClickListener { onDeleteClick() }
        binding.emptyBack.setOnClickListener { finish() }

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (adapter.selectionMode) exitSelection() else finish()
                }
            },
        )

        binding.recycler.doOnLayout {
            updateCellSize()
            adapter.notifyRangeChanged(0, layoutManager.findLastVisibleItemPosition().coerceAtLeast(0))
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collectLatest { state -> render(state) }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val first = layoutManager.findFirstVisibleItemPosition()
        if (first != RecyclerView.NO_POSITION) {
            val view = layoutManager.findViewByPosition(first)
            outState.putInt(STATE_FIRST_POSITION, first)
            outState.putInt(STATE_FIRST_OFFSET, view?.top ?: 0)
        }
    }

    override fun onResume() {
        super.onResume()
        if (pendingExternalRefresh) {
            pendingExternalRefresh = false
            // 从外部播放器回来：重扫当前目录，但滚动位置不动（§11.5 / §8）
            reloadKeepingPosition { viewModel.reload() }
            return
        }
        if (!reopenedFromViewer) return
        reopenedFromViewer = false
        // 查看器进场时清掉了缩略图 L1，这里从 L2 重新绑回来（毫秒级，位置不动）
        binding.recycler.doOnLayout { rebindVisibleItems() }
    }

    /** 记下当前位置再执行一次重载：重载会清空 Adapter，位置必须由 GridActivity 兜住 */
    private fun reloadKeepingPosition(action: () -> Unit) {
        val first = layoutManager.findFirstVisibleItemPosition()
        if (first != RecyclerView.NO_POSITION) {
            pendingScrollPosition = first
            pendingScrollOffset = layoutManager.findViewByPosition(first)?.top ?: 0
        }
        action()
    }

    private fun rebindVisibleItems() {
        if (adapter.itemCount == 0) return
        val range = visibleRange()
        adapter.notifyRangeChanged(range.first, range.second)
        adapter.prefetchAround(range.first, range.second, spanCount)
    }

    override fun onDestroy() {
        idleJob?.cancel()
        binding.recycler.removeOnScrollListener(scrollListener)
        adapter.cancel()
        val stats = ServiceLocator.thumbnailLoader.statsLine()
        Lg.i(stats)
        // SD5：release 包 Lg.i 是静默的（SD3 §4.1），验收要的缓存体积/命中率/路径占比走 Perf
        if (Perf.enabled) Perf.mark("thumb.stats", "detail" to stats)
        super.onDestroy()
    }

    // ------------------------------------------------------------------ 渲染

    private fun render(state: GridViewModel.UiState) {
        val known = adapter.itemCount
        when {
            state.items.size < known -> adapter.submit(state.items, reset = true)
            state.items.size > known -> adapter.submit(state.items.subList(known, state.items.size), reset = false)
        }

        // SD1：第一页刚落地时记下可见范围，等它们全部铺满就打 thumb.firstOnScreen
        if (known == 0 && adapter.itemCount > 0) {
            trackFirstScreenWhenLaidOut()
            probeFirstScreenFill(gridOpenAtMs)
            // SD5：进目录预热前 2 屏 phase1（2 并发），可见格绑定时就是命中
            warmFirstScreensWhenLaidOut()
        }

        if (pendingScrollPosition >= 0) {
            if (adapter.itemCount > pendingScrollPosition) {
                // 恢复位置：不重载、不回顶（§11.5 返回保留滚动位置）
                layoutManager.scrollToPositionWithOffset(pendingScrollPosition, pendingScrollOffset)
                pendingScrollPosition = -1
            } else {
                viewModel.ensureLoadedUntil(pendingScrollPosition)
            }
        }

        val hasData = adapter.itemCount > 0
        binding.progress.visibility = if (state.loading && !hasData) View.VISIBLE else View.GONE
        binding.emptyState.visibility = if (!state.loading && !hasData) View.VISIBLE else View.GONE
        binding.emptyText.text = getString(R.string.grid_empty)

        if (hasData && state.loading) {
            // 翻页时把下一屏预取拉起来，落地更平滑
            val range = visibleRange()
            adapter.prefetchAround(range.first, range.second, spanCount)
        }
        syncSelectionUi()
    }

    private fun syncSelectionUi() {
        if (adapter.selectionMode) {
            binding.toolbar.title = getString(R.string.grid_selected, adapter.selectedCount())
            binding.toolbar.subtitle = ""
            binding.selectAll.visibility = View.VISIBLE
            binding.selectAll.text = if (adapter.selectedCount() >= adapter.itemCount && adapter.itemCount > 0) {
                getString(R.string.grid_select_none)
            } else {
                getString(R.string.grid_select_all)
            }
            // 多选态下把溢出菜单收起来，否则和"全选"挤在同一个角落
            binding.toolbar.menu.findItem(R.id.action_show_videos)?.isVisible = false
            binding.toolbar.menu.findItem(R.id.action_trash)?.isVisible = false
            binding.toolbar.menu.findItem(R.id.action_sort)?.isVisible = false
            // 删除按钮放在下半屏，单手够得到（§11.5）
            binding.deleteBar.visibility = View.VISIBLE
            binding.deleteSelected.isEnabled = adapter.selectedCount() > 0 && !deleting
        } else {
            binding.toolbar.title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
                .ifBlank { getString(R.string.grid_title) }
            binding.toolbar.subtitle = subtitleText()
            binding.selectAll.visibility = View.GONE
            binding.toolbar.menu.findItem(R.id.action_show_videos)?.isVisible = true
            binding.toolbar.menu.findItem(R.id.action_trash)?.isVisible = true
            binding.toolbar.menu.findItem(R.id.action_sort)?.isVisible = true
            binding.deleteBar.visibility = View.GONE
        }
    }

    // ------------------------------------------------------------------ 交互

    private fun onItemTap(position: Int) {
        if (removingAnim) return
        if (adapter.selectionMode) {
            adapter.toggle(position)
            syncSelectionUi()
            return
        }
        val item = adapter.itemOrNull(position) ?: return
        // §17.5：视频不在本 App 内播，直接交给外部播放器；回来时重扫当前目录
        if (item.isVideo) {
            if (VideoLauncher.open(this, item)) pendingExternalRefresh = true
            return
        }
        // 数据源口径跟网格页一致：带"全部照片"标记和当前卷/目录，查看器自己再开一条同样的分页源
        reopenedFromViewer = true
        viewerLauncher.launch(
            ViewerActivity.intent(
                context = this,
                volumeId = intent.getStringExtra(EXTRA_VOLUME_ID).orEmpty(),
                folderPath = intent.getStringExtra(EXTRA_FOLDER_PATH).orEmpty(),
                allPhotos = intent.getBooleanExtra(EXTRA_ALL_PHOTOS, false),
                position = position,
                total = if (totalCount > 0) {
                    totalCount + if (viewModel.showVideos) totalVideoCount else 0
                } else {
                    adapter.itemCount
                },
            ),
        )
    }

    private fun toggleSelectAll() {
        if (selectAllLoading) return
        // 再按一次取消全选（选够了就退回"未选"）
        if (adapter.selectedCount() >= adapter.itemCount && adapter.itemCount > 0) {
            adapter.clearSelection()
            syncSelectionUi()
            return
        }
        if (viewModel.state.value.endReached) {
            adapter.toggleSelectAll()
            syncSelectionUi()
            return
        }
        // R-01：还没翻到底就先把整个目录拉完，再一次性选中（不然只会选到已加载的 200 条）
        selectAllLoading = true
        binding.selectAll.isEnabled = false
        binding.selectAll.text = getString(R.string.grid_select_all_loading)
        lifecycleScope.launch {
            val complete = viewModel.loadAll()
            selectAllLoading = false
            binding.selectAll.isEnabled = true
            adapter.selectAllLoaded()
            syncSelectionUi()
            if (!complete) {
                Toast.makeText(
                    this@GridActivity,
                    getString(R.string.grid_select_all_failed, adapter.selectedCount()),
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    /** R-04：排序对话框。文件夹页与这里共用同一个布局，只换第三个选项的文案（张数 / 大小）。 */
    private fun showSortDialog() {
        val view = layoutInflater.inflate(R.layout.dialog_sort, null)
        val group = view.findViewById<RadioGroup>(R.id.sortGroup)
        val ascSwitch = view.findViewById<MaterialSwitch>(R.id.sortAsc)
        ascSwitch.isChecked = viewModel.sortAscending
        when (viewModel.sortKey) {
            SortKey.NAME -> group.check(R.id.radioName)
            SortKey.SIZE, SortKey.COUNT -> group.check(R.id.radioSize)
            SortKey.TIME -> group.check(R.id.radioTime)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.sort_title)
            .setView(view)
            .setNegativeButton(R.string.delete_cancel, null)
            .setPositiveButton(R.string.sort_apply) { _, _ ->
                val key = when (group.checkedRadioButtonId) {
                    R.id.radioName -> SortKey.NAME
                    R.id.radioSize -> SortKey.SIZE
                    else -> SortKey.TIME
                }
                reloadKeepingPosition { viewModel.setSort(key, ascSwitch.isChecked) }
            }
            .show()
    }

    private fun exitSelection() {
        adapter.exitSelection()
        syncSelectionUi()
    }

    // ------------------------------------------------------------------ P6 删除

    private fun onDeleteClick() {
        if (deleting || removingAnim) return
        val selected = adapter.selectedItems()
        if (selected.isEmpty()) return
        val items = selected.map { it.toDeleteItem() }
        val mode = ServiceLocator.deletePrefs.mode
        if (mode == DeleteMode.CONFIRM) {
            confirmDelete(items, mode)
        } else {
            performDelete(items, mode)
        }
    }

    /** 只弹一次确认框（§9.2 降级路径的验收口径也是"只弹一次"） */
    private fun confirmDelete(items: List<DeleteItem>, mode: DeleteMode) {
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.delete_confirm_title, items.size))
            .setMessage(R.string.delete_confirm_message)
            .setNegativeButton(R.string.delete_cancel, null)
            .setPositiveButton(R.string.delete_confirm_ok) { _, _ -> performDelete(items, mode) }
            .create()
        dialog.show()
        dialog.tintDangerPositive(this)
    }

    private fun performDelete(items: List<DeleteItem>, mode: DeleteMode) {
        if (deleting || items.isEmpty()) return
        deleting = true
        binding.deleteSelected.isEnabled = false

        // 卡上不进回收站：只在回收站模式下提示一次（§9.6）
        val prefs = ServiceLocator.deletePrefs
        if (mode == DeleteMode.TRASH && prefs.skipTrashOnRemovable && !prefs.cardTrashHintShown &&
            items.any { it.isRemovable }
        ) {
            prefs.cardTrashHintShown = true
            Toast.makeText(this, R.string.delete_card_no_trash, Toast.LENGTH_SHORT).show()
        }

        lifecycleScope.launch {
            val outcome = ServiceLocator.deleteEngine.delete(items, mode)
            deleting = false
            binding.deleteSelected.isEnabled = adapter.selectedCount() > 0

            if (outcome.removed.isNotEmpty()) {
                // 先摘项再复查：500 张的手感全靠这一步不等 1 秒
                applyRemoved(outcome.removed.map { it.ref }.toHashSet())
            }
            report(outcome)
            if (outcome.needsConfirm.isNotEmpty()) {
                startSystemDelete(outcome.needsConfirm)
            } else {
                verifyInBackground(outcome.removed)
            }
        }
    }

    /**
     * 删完从列表里摘掉（§9.3 第 4 条）。
     *
     * R-05：先把当前可见的目标项 200ms 渐隐掉，再局部移除 —— 原版就是这个手感，
     * 直接 notifyItemRangeRemoved 会让图"啪"一下跳走，看着像闪屏。
     * 可见目标超过一屏（>60 个）时不做动画：动画只会拖慢收尾。
     */
    private fun applyRemoved(refs: Set<String>) {
        if (refs.isEmpty()) return
        val targets = visibleViewsFor(refs)
        if (targets.isEmpty() || targets.size > MAX_FADE_VIEWS) {
            applyRemovedNow(refs)
            return
        }
        removingAnim = true
        binding.deleteSelected.isEnabled = false
        val animator = ValueAnimator.ofFloat(1f, 0f).setDuration(FADE_MS)
        animator.addUpdateListener { animation ->
            val alpha = animation.animatedValue as Float
            targets.forEach { it.alpha = alpha }
        }
        animator.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                // 目标项马上要被移除，复用前由 Adapter.onBind 复位 alpha；这里先还原以免动画残留
                targets.forEach { it.alpha = 1f }
                removingAnim = false
                applyRemovedNow(refs)
            }
        })
        animator.start()
    }

    private fun visibleViewsFor(refs: Set<String>): List<View> {
        val views = ArrayList<View>(refs.size)
        for (index in 0 until binding.recycler.childCount) {
            val child = binding.recycler.getChildAt(index)
            val position = binding.recycler.getChildAdapterPosition(child)
            if (position == RecyclerView.NO_POSITION) continue
            val item = adapter.itemOrNull(position) ?: continue
            if (refs.contains(item.ref)) views.add(child)
        }
        return views
    }

    private fun applyRemovedNow(refs: Set<String>) {
        val removed = adapter.removeRefs(refs)
        totalCount = (totalCount - removed.images).coerceAtLeast(0)
        totalVideoCount = (totalVideoCount - removed.videos).coerceAtLeast(0)
        // ViewModel 必须同步，否则下一次发状态会被当成"列表变短"整表重载
        viewModel.dropRefs(refs)
        adapter.exitSelection()
        binding.toolbar.subtitle = subtitleText()
        binding.emptyState.visibility = if (adapter.itemCount == 0) View.VISIBLE else View.GONE
        // 目录计数别等 ContentObserver 的 300ms 防抖，这里主动重扫一次
        ServiceLocator.repository.refresh()
        syncSelectionUi()
        // 删掉的正好是已加载的全部：再拉一页回来，否则用户会看到"空文件夹"却其实还有图
        if (adapter.itemCount == 0 && totalCount > 0) {
            reloadKeepingPosition { viewModel.reload() }
        }
    }

    private fun report(outcome: DeleteOutcome) {
        when {
            outcome.trashedIds.isNotEmpty() -> {
                val ids = outcome.trashedIds.toList()
                Snackbar.make(
                    binding.root,
                    getString(R.string.delete_trashed, outcome.removed.size),
                    Snackbar.LENGTH_LONG,
                ).setAction(R.string.delete_undo) { undoTrash(ids) }.show()
            }
            outcome.removed.isNotEmpty() -> Snackbar.make(
                binding.root,
                getString(R.string.delete_done, outcome.removed.size),
                Snackbar.LENGTH_SHORT,
            ).show()
        }

        if (outcome.failures.isNotEmpty()) {
            val failed = outcome.failures.map { it.item }
            val reason = outcome.failures.groupingBy { it.reason }.eachCount()
                .maxByOrNull { it.value }?.key ?: DeleteFailureReason.UNKNOWN
            Snackbar.make(
                binding.root,
                getString(R.string.delete_failed, failed.size, reasonText(reason)),
                Snackbar.LENGTH_LONG,
            ).setAction(R.string.delete_retry) { performDelete(failed, ServiceLocator.deletePrefs.mode) }.show()
        }
    }

    private fun reasonText(reason: DeleteFailureReason): String = getString(
        when (reason) {
            DeleteFailureReason.NO_PERMISSION -> R.string.delete_reason_no_permission
            DeleteFailureReason.READ_ONLY -> R.string.delete_reason_read_only
            DeleteFailureReason.UNMOUNTED -> R.string.delete_reason_unmounted
            DeleteFailureReason.OCCUPIED -> R.string.delete_reason_occupied
            DeleteFailureReason.ROM_BLOCKED -> R.string.delete_reason_rom
            DeleteFailureReason.NO_SOURCE -> R.string.delete_reason_no_source
            DeleteFailureReason.UNVERIFIED -> R.string.delete_reason_unverified
            DeleteFailureReason.UNKNOWN -> R.string.delete_reason_unknown
        },
    )

    /** 没有全盘权限 / 被 ROM 拦：改走系统确认框，每批 200 个 URI */
    private fun startSystemDelete(items: List<DeleteItem>) {
        val senders = ServiceLocator.deleteEngine.systemDeleteRequests(items)
        if (senders.isEmpty()) {
            Snackbar.make(binding.root, R.string.delete_no_system_request, Snackbar.LENGTH_LONG).show()
            return
        }
        val batches = items.filter { it.isContent }.chunked(PermissionHelper.SYSTEM_DELETE_CHUNK)
        systemBatches.clear()
        systemConfirmed.clear()
        systemCancelled = false
        batches.forEachIndexed { index, batch ->
            val sender = senders.getOrNull(index) ?: return@forEachIndexed
            systemBatches.addLast(SystemBatch(IntentSenderRequest.Builder(sender).build(), batch))
        }
        val first = systemBatches.firstOrNull() ?: return
        runCatching { systemDeleteLauncher.launch(first.request) }.onFailure {
            systemBatches.clear()
            Snackbar.make(binding.root, R.string.delete_no_system_request, Snackbar.LENGTH_LONG).show()
        }
    }

    private fun onSystemFlowFinished() {
        val confirmed = systemConfirmed.toList()
        systemConfirmed.clear()
        val cancelled = systemCancelled
        systemCancelled = false
        if (confirmed.isNotEmpty()) {
            applyRemoved(confirmed.map { it.ref }.toHashSet())
            Snackbar.make(
                binding.root,
                getString(R.string.delete_done, confirmed.size),
                Snackbar.LENGTH_SHORT,
            ).show()
            verifyInBackground(confirmed)
        }
        if (cancelled) {
            Snackbar.make(binding.root, R.string.delete_cancelled, Snackbar.LENGTH_SHORT).show()
        }
        syncSelectionUi()
    }

    /** 1 秒后按 id 复查（§9.3）：其实没删掉的再拉回列表，不要给用户"以为删了"的错觉 */
    private fun verifyInBackground(items: List<DeleteItem>) {
        if (items.isEmpty()) return
        lifecycleScope.launch {
            val survivors = ServiceLocator.deleteEngine.verify(items)
            if (survivors.isEmpty()) return@launch
            reloadKeepingPosition { viewModel.reload() }
            Snackbar.make(
                binding.root,
                getString(R.string.delete_unverified, survivors.size),
                Snackbar.LENGTH_LONG,
            ).show()
        }
    }

    private fun undoTrash(ids: List<Long>) {
        lifecycleScope.launch {
            val restored = ServiceLocator.deleteEngine.restore(ids)
            if (restored > 0) {
                reloadKeepingPosition { viewModel.reload() }
                ServiceLocator.repository.refresh()
                Snackbar.make(
                    binding.root,
                    getString(R.string.trash_restored, restored),
                    Snackbar.LENGTH_SHORT,
                ).show()
            }
        }
    }

    private fun MediaItem.toDeleteItem(): DeleteItem =
        DeleteItem(ref = ref, name = name, volumeId = volumeId, isRemovable = isRemovable, isVideo = isVideo)

    // ------------------------------------------------------------------ 列数 / 尺寸

    private fun applySpan(span: Int) {
        val clamped = span.coerceIn(GridTouchController.MIN_SPAN, GridTouchController.MAX_SPAN)
        if (clamped == layoutManager.spanCount) return
        layoutManager.spanCount = clamped
        spanCount = clamped
        spanPrefs.edit().putInt(KEY_SPAN, clamped).apply()
        // 只改 spanCount + 重新绑定可见项，不重建 Adapter（§11.3）
        updateCellSize()
        val range = visibleRange()
        adapter.notifyRangeChanged(range.first, range.second)
    }

    private fun updateCellSize() {
        val width = binding.recycler.width
        if (width <= 0) return
        val gap = dp(ITEM_GAP_DP).toFloat()
        adapter.cellPx = (width / spanCount - gap * 2).toInt().coerceAtLeast(24)
        Lg.i("P3Perf cellPx=${adapter.cellPx} span=$spanCount width=$width")
        updateViewCache()
    }

    /**
     * R2：视图缓存放大到「一屏的格子数」，回滑时少一次重绑。
     * 上限 [MAX_CACHE_VIEWS] 个，避免把缩略图内存顶回去（P7 刚把 L1 收到 64MB）。
     */
    private fun updateViewCache() {
        val height = binding.recycler.height
        if (height <= 0 || adapter.cellPx <= 0) return
        val rows = height / adapter.cellPx + 1
        val size = (spanCount * rows).coerceIn(spanCount * 2, MAX_CACHE_VIEWS)
        binding.recycler.setItemViewCacheSize(size)
        Lg.i("R2Perf itemViewCache=$size span=$spanCount rows=$rows")
    }

    private fun visibleRange(): Pair<Int, Int> {
        val first = layoutManager.findFirstVisibleItemPosition()
        val last = layoutManager.findLastVisibleItemPosition()
        if (first == RecyclerView.NO_POSITION || last == RecyclerView.NO_POSITION) return 0 to 0
        return first to last
    }

    /**
     * SD1 埋点：等列表真正布局出来再取可见范围（首帧后 recycler 还没有子项时重试 3 次）。
     * 只读状态、不改布局，也不触发任何预取。
     */
    private fun trackFirstScreenWhenLaidOut(attempt: Int = 0) {
        if (!Perf.enabled) return
        binding.recycler.post {
            if (binding.recycler.childCount > 0) {
                val range = visibleRange()
                adapter.trackFirstScreen(range.first, range.second, gridOpenAtMs)
            } else if (attempt < TRACK_FIRST_SCREEN_RETRY) {
                trackFirstScreenWhenLaidOut(attempt + 1)
            }
        }
    }

    /**
     * SD5：等列表真正布局出来后，对可见的这两屏发 phase1（≤160px、2 并发）。
     *
     * 和 `trackFirstScreenWhenLaidOut` 分开：那个是 Perf 关掉就什么都不做的打点，
     * 预热是产品行为，release 包也不能跳过。
     */
    private fun warmFirstScreensWhenLaidOut(attempt: Int = 0) {
        binding.recycler.post {
            if (binding.recycler.childCount > 0) {
                val range = visibleRange()
                adapter.warmAround(range.first, range.second, spanCount, screens = 2)
                pinVisibleWindow()
            } else if (attempt < TRACK_FIRST_SCREEN_RETRY) {
                warmFirstScreensWhenLaidOut(attempt + 1)
            }
        }
    }

    /**
     * SD5：首屏"真的贴满图"的独立探针（不依赖 Adapter 内部回调）。
     *
     * 为什么另开一个：热 L2 时格子常在 `trackFirstScreen` 注册之前就贴好了，
     * Adapter 那条链路等不到回调、`thumb.firstOnScreen` 就静默了。这里每 60ms 直接看
     * RecyclerView 的子 View：tag 对得上、而且真挂上 drawable，才算这一格有图。
     * 纯打点，`Perf` 关掉就什么都不做，不碰布局、不碰请求。
     */
    private fun probeFirstScreenFill(sinceMs: Long) {
        if (!Perf.enabled) return
        val deadline = SystemClock.elapsedRealtime() + 3000
        var lastShown = -1
        var stalled = 0
        val tick = object : Runnable {
            override fun run() {
                val first = layoutManager.findFirstVisibleItemPosition()
                val last = layoutManager.findLastVisibleItemPosition()
                if (first == RecyclerView.NO_POSITION || last < first) {
                    binding.recycler.postDelayed(this, 60)
                    return
                }
                var cells = 0
                var shown = 0
                var wrongTag = 0
                for (i in 0 until binding.recycler.childCount) {
                    val child = binding.recycler.getChildAt(i)
                    val pos = binding.recycler.getChildAdapterPosition(child)
                    if (pos < first || pos > last) continue
                    cells++
                    val image = child.findViewById<ImageView>(R.id.image)
                    val item = adapter.itemOrNull(pos) ?: continue
                    val has = image?.drawable != null
                    when {
                        has && image?.tag == item.ref -> shown++
                        has -> wrongTag++
                    }
                }
                val now = SystemClock.elapsedRealtime()
                // "铺满"的定义：可见格全都有图。但只要库里有解不出来的文件（如 10bit AVIF），
                // 就永远等不到 100%，所以再加一条"180ms 没新增就视为到顶"，
                // 否则 ms 会被 3s 超时吃掉，不再代表"首屏铺图时间"。
                stalled = if (shown == lastShown) stalled + 1 else 0
                lastShown = shown
                val full = cells > 0 && shown >= cells
                val settled = cells > 0 && shown > 0 && stalled >= 3
                if (full || settled || now >= deadline) {
                    Perf.mark(
                        "thumb.firstOnScreen",
                        "ms" to (now - sinceMs),
                        "cells" to cells,
                        "shown" to shown,
                        "wrongTag" to wrongTag,
                        "cellPx" to adapter.cellPx,
                    )
                } else {
                    binding.recycler.postDelayed(this, 60)
                }
            }
        }
        binding.recycler.post(tick)
    }

    /** SD5：把当前窗口起的前 200 条（精解图）钉在 L2，避免"刚看过的一屏被 LRU 先淘汰" */
    private fun pinVisibleWindow() {
        if (adapter.itemCount == 0 || adapter.cellPx <= 0) return
        val first = layoutManager.findFirstVisibleItemPosition()
        if (first == RecyclerView.NO_POSITION) return
        val requests = adapter.requestsFrom(first, ThumbnailLoader.MAX_PINNED)
        if (requests.isEmpty()) return
        ServiceLocator.thumbnailLoader.setPinnedFolder(requests, adapter.cellPx)
    }

    /** 副标题：有视频且开关打开时是"x 张 · y 视频"，否则保持原来的"x 张" */
    private fun subtitleText(): String {
        val videos = if (viewModel.showVideos) totalVideoCount else 0
        return if (videos > 0) {
            getString(R.string.grid_subtitle_videos, totalCount, videos)
        } else {
            getString(R.string.grid_subtitle, totalCount)
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_VOLUME_ID = "volume_id"
        const val EXTRA_FOLDER_PATH = "folder_path"
        const val EXTRA_TITLE = "title"
        const val EXTRA_ALL_PHOTOS = "all_photos"
        const val EXTRA_COUNT = "count"

        /** P5：该目录的视频数（只用于副标题"x 张 · y 视频"，视频开关关掉时不显示） */
        const val EXTRA_VIDEO_COUNT = "video_count"

        // 列数偏好：Settings 也要读写同一个文件，所以这三个不再是 private（P0 补救 R-07）
        const val PREFS_NAME = "grid_prefs"
        const val KEY_SPAN = "span"
        const val DEFAULT_SPAN = 4
        private const val PAGE_TRIGGER = 20
        private const val IDLE_RELOAD_MS = 150L

        /** R-05：删除前渐隐时长；超过这么多可见项就不做动画 */
        private const val FADE_MS = 200L
        private const val MAX_FADE_VIEWS = 60
        private const val ITEM_GAP_DP = 1

        /** R2：RecyclerView 视图缓存上限（= 一屏的格子数，约 6–8 行；再多就吃内存） */
        private const val MAX_CACHE_VIEWS = 24
        private const val STATE_FIRST_POSITION = "state_first_position"
        private const val STATE_FIRST_OFFSET = "state_first_offset"

        /** SD1：首屏还没布局出来时，`thumb.firstOnScreen` 的取范围重试次数 */
        private const val TRACK_FIRST_SCREEN_RETRY = 3

        fun intent(
            context: Context,
            volumeId: String,
            folderPath: String,
            title: String,
            allPhotos: Boolean,
            count: Int,
            videoCount: Int = 0,
        ): Intent = Intent(context, GridActivity::class.java).apply {
            putExtra(EXTRA_VOLUME_ID, volumeId)
            putExtra(EXTRA_FOLDER_PATH, folderPath)
            putExtra(EXTRA_TITLE, title)
            putExtra(EXTRA_ALL_PHOTOS, allPhotos)
            putExtra(EXTRA_COUNT, count)
            putExtra(EXTRA_VIDEO_COUNT, videoCount)
        }
    }
}
