package com.fastgallery.local.ui.folders

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Process as AndroidProcess
import android.os.SystemClock
import android.view.View
import android.widget.RadioGroup
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DefaultItemAnimator
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.fastgallery.local.R
import com.fastgallery.local.core.ServiceLocator
import com.fastgallery.local.core.log.Lg
import com.fastgallery.local.core.perf.Perf
import com.fastgallery.local.core.permission.PermissionGate
import com.fastgallery.local.core.permission.PermissionHelper
import com.fastgallery.local.core.ui.applySystemBarInsets
import com.fastgallery.local.data.db.FolderIndexEntity
import com.fastgallery.local.data.db.VolumeEntity
import com.fastgallery.local.data.db.coverRefList
import com.fastgallery.local.data.prefs.SortKey
import com.fastgallery.local.data.repo.FolderDeleteFailure
import com.fastgallery.local.data.repo.FoldersUiState
import com.fastgallery.local.data.repo.VolumeGroup
import com.fastgallery.local.databinding.ActivityFoldersBinding
import com.fastgallery.local.delete.DeleteFailureReason
import com.fastgallery.local.delete.DeleteItem
import com.fastgallery.local.delete.DeleteMode
import com.fastgallery.local.ui.common.SwipeSelectController
import com.fastgallery.local.ui.common.tintDangerPositive
import com.fastgallery.local.ui.grid.GridActivity
import com.fastgallery.local.ui.settings.SettingsActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * 首屏文件夹页：只列"有图片的文件夹"，按卷分组，四宫格拼贴封面。
 *
 * P6 加了两个入口：溢出菜单的「设置」、以及 Android 14「仅选择部分照片」的说明条（§9.4）。
 *
 * R1 起长按进入多选：顶部操作栏可批量删除 / 隐藏 / 置顶，返回键或「完成」退出。
 * 原来的单个长按菜单（隐藏 / 置顶 / 删除一个）被它取代。删除流程本身在 [FoldersViewModel]。
 */
class FoldersActivity : AppCompatActivity() {

    private lateinit var binding: ActivityFoldersBinding
    private lateinit var adapter: FoldersAdapter

    private val viewModel: FoldersViewModel by viewModels { FoldersViewModel.Factory }

    /** R-02：整目录删除走系统确认框时的批次队列（没有全盘权限才用） */
    private val systemQueue = ArrayDeque<Pair<IntentSenderRequest, Int>>()
    private var systemConfirmed = 0
    private var currentBatchSize = 0

    private val systemDeleteLauncher: ActivityResultLauncher<IntentSenderRequest> =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
            onSystemBatchFinished(result.resultCode == Activity.RESULT_OK)
        }

    private var firstRenderLogged = false

    /** SD4：上一次渲染用的列表快照，用来跳过"只改了扫描进度"的重复重建 */
    private var renderedRows: List<FolderListItem>? = null
    private var renderedGroups: List<VolumeGroup>? = null
    private var renderedSelection: Set<String> = emptySet()
    private var renderedDeleting: Set<String> = emptySet()
    private var renderedShowVideos = true

    /** 首屏顶部「全部照片」卡片是否显示，来自 [com.fastgallery.local.data.prefs.ViewPrefs.showAllPhotosCard] */
    private var showAllPhotosCard = true
    private var renderedShowAllPhotosCard = true

    /** 上一帧是否处于"删除中"，用来在删除结束时提示一次结果 */
    private var wasDeleting = false

    /** SD6：停手后等这么久再批量发封面（§4.6 第 4 条"IDLE 后 120ms 批量发起"） */
    private var coverFlushJob: Job? = null

    /**
     * SD6 滚动门控：`DRAGGING/SETTLING` 期间一个封面解码都不发（卡上只有 2 个封面名额，
     * 快滑时几百个任务一起压上去，缩略图和扫描全被拖死）；停手 120ms 后才批量补齐。
     */
    private val coverScrollListener = object : RecyclerView.OnScrollListener() {
        override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
            if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                adapter.setScrollIdle(true)
                coverFlushJob?.cancel()
                coverFlushJob = lifecycleScope.launch {
                    delay(COVER_IDLE_DELAY_MS)
                    adapter.flushCovers()
                }
            } else {
                coverFlushJob?.cancel()
                coverFlushJob = null
                adapter.setScrollIdle(false)
            }
        }
    }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
            Lg.i("read permission result=$grants")
            if (grants.values.any { it }) viewModel.refresh()
            refreshEmptyAction()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityFoldersBinding.inflate(layoutInflater)
        setContentView(binding.root)
        // P7：targetSdk 36 在 Android 15+ 强制 edge-to-edge，补系统栏内边距（否则首屏标题压状态栏）
        applySystemBarInsets(binding.root)

        val spanCount = if (resources.configuration.screenWidthDp >= 600) 3 else 2
        val layoutManager = GridLayoutManager(this, spanCount).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int): Int =
                    if (FoldersAdapter.isFullSpan(adapter.getItemViewType(position))) spanCount else 1
            }
        }
        binding.recycler.layoutManager = layoutManager
        // R1：只为"删除"打开动画 —— 被删的卡片 200ms 渐隐、后面的卡片补位。
        // 内容变化（changeDuration）保持关闭，封面重取不会闪
        binding.recycler.itemAnimator = DefaultItemAnimator().apply {
            addDuration = REMOVE_ANIM_MS
            moveDuration = REMOVE_ANIM_MS
            removeDuration = REMOVE_ANIM_MS
            changeDuration = 0L
        }

        adapter = FoldersAdapter(
            coverLoader = ServiceLocator.coverLoader,
            coverCellSize = coverCellSize(spanCount),
            allPhotosCellSize = dp(ALL_PHOTOS_COVER_DP) / 2,
            onCardClick = { card -> onCardClicked(card) },
        )
        binding.recycler.adapter = adapter
        // SD6：滚动门控要能遍历"当前挂在屏幕上的卡片"，所以把 RecyclerView 交给适配器
        adapter.attachRecycler(binding.recycler)
        binding.recycler.addOnScrollListener(coverScrollListener)

        // R2：长按 / 滑动选择 / 边缘自动滚动交给通用控制器（与网格页同一套）。
        // 长按不再由卡片的 OnLongClickListener 处理，否则会和拖选抢触摸。
        binding.recycler.addOnItemTouchListener(
            SwipeSelectController(
                context = this,
                recycler = binding.recycler,
                isSelectionMode = { viewModel.state.value.selectedKeys.isNotEmpty() },
                isSelectable = { position -> adapter.keyAt(position) != null },
                onEnterSelection = { position -> enterSelectionAt(position) },
                onSelectRange = { anchor, position -> addRangeSelection(anchor, position) },
                onSelectionChanged = { syncSelectionBar() },
            ),
        )

        // P6：设置页（删除方式 / 权限状态 / 最近删除入口）
        binding.toolbar.inflateMenu(R.menu.menu_folders)
        binding.toolbar.menu.findItem(R.id.action_show_video_folders).isChecked =
            ServiceLocator.viewPrefs.showVideoFolders
        // 顶部「全部照片」卡片可在菜单里关掉（纯展示口径，不重扫）
        showAllPhotosCard = ServiceLocator.viewPrefs.showAllPhotosCard
        binding.toolbar.menu.findItem(R.id.action_show_all_photos).isChecked = showAllPhotosCard
        binding.toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_show_all_photos -> {
                    item.isChecked = !item.isChecked
                    showAllPhotosCard = item.isChecked
                    ServiceLocator.viewPrefs.showAllPhotosCard = item.isChecked
                    // 列表结构变了，就地重排一次，不用等下一次刷新
                    render(viewModel.state.value)
                    true
                }
                R.id.action_show_video_folders -> {
                    item.isChecked = !item.isChecked
                    viewModel.setShowVideoFolders(item.isChecked)
                    true
                }
                R.id.action_sort -> {
                    showFolderSortDialog()
                    true
                }
                R.id.action_show_hidden -> {
                    item.isChecked = !item.isChecked
                    viewModel.setShowHidden(item.isChecked)
                    true
                }
                R.id.action_settings -> {
                    startActivity(Intent(this, SettingsActivity::class.java))
                    true
                }
                // SD4：索引明显不对 / 卡上长时间没动但显示不对时的手动兜底
                R.id.action_rebuild_index -> {
                    confirmRebuildIndex()
                    true
                }
                else -> false
            }
        }

        // R1：多选操作栏
        binding.selectionBar.actionSelectAll.setOnClickListener {
            val all = adapter.selectableKeys()
            if (viewModel.state.value.selectedKeys.containsAll(all)) {
                viewModel.clearSelection()
            } else {
                viewModel.selectAll(all)
            }
        }
        binding.selectionBar.actionHide.setOnClickListener { applyHideOrUnhide() }
        binding.selectionBar.actionPin.setOnClickListener { applyPinOrUnpin() }
        binding.selectionBar.actionDelete.setOnClickListener { confirmDeleteSelected() }
        binding.selectionBar.actionDone.setOnClickListener { viewModel.clearSelection() }

        // R1：多选态下返回键先退出多选，不离开页面
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (viewModel.state.value.selectedKeys.isNotEmpty()) {
                    viewModel.clearSelection()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            }
        })

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.state.collectLatest { render(it) } }
                // 没有「所有文件访问」时，删除流程把要确认的项交到这里，由页面发起系统确认框
                launch {
                    viewModel.systemConfirm.collectLatest { items ->
                        if (items != null) viewModel.consumeSystemConfirm()?.let { startSystemDelete(it) }
                    }
                }
            }
        }

        if (!PermissionGate.hasReadPermission(this)) {
            permissionLauncher.launch(PermissionGate.readPermissions())
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.onResume()
        refreshEmptyAction()
        syncAllPhotosCardPref()
    }

    /**
     * 设置页里也能改「全部照片」开关，回到首屏要自己对齐一次：
     * 菜单勾选状态 + 列表结构（[renderRows] 用 [showAllPhotosCard] 作为缓存键的一部分）。
     */
    private fun syncAllPhotosCardPref() {
        val pref = ServiceLocator.viewPrefs.showAllPhotosCard
        if (pref == showAllPhotosCard) return
        showAllPhotosCard = pref
        binding.toolbar.menu.findItem(R.id.action_show_all_photos)?.isChecked = pref
        render(viewModel.state.value)
    }

    override fun onDestroy() {
        coverFlushJob?.cancel()
        adapter.cancel()
        // SD6：离开页面打一行命中率/体积（交接单里直接引用这一行）
        Perf.mark("cover.stats", "line" to ServiceLocator.coverLoader.statsLine())
        // SD7：96px 兜底图的存量（证明"每个目录一张、3–5MB"的口径）
        Perf.mark("mini.stats", "line" to ServiceLocator.miniThumbStore.statsLine())
        super.onDestroy()
    }

    // ------------------------------------------------------------------ 渲染

    private fun render(state: FoldersUiState) {
        val rows = renderRows(state)

        // ---- 多选态
        val selectionMode = state.selectedKeys.isNotEmpty()
        adapter.setSelection(selectionMode, state.selectedKeys)
        binding.selectionBar.root.visibility = if (selectionMode) View.VISIBLE else View.GONE
        binding.toolbar.title = if (selectionMode) {
            getString(R.string.folder_selected_count, state.selectedKeys.size)
        } else {
            getString(R.string.folders_title)
        }
        // 多选时标题栏的溢出菜单先收起，避免"一边多选一边改排序"
        binding.toolbar.menu.setGroupVisible(0, !selectionMode)
        binding.toolbar.menu.findItem(R.id.action_show_hidden)?.isChecked = state.showHidden
        if (selectionMode) {
            val selectedCards = rows
                .filterIsInstance<FolderListItem.Card>()
                .filter { it.key in state.selectedKeys }
            val hide = FolderSelection.wantsHide(selectedCards)
            val pin = FolderSelection.wantsPin(selectedCards)
            binding.selectionBar.actionHide.setText(if (hide) R.string.folder_hide else R.string.folder_unhide)
            binding.selectionBar.actionPin.setText(if (pin) R.string.folder_pin else R.string.folder_unpin)
            binding.selectionBar.actionSelectAll.setText(
                if (state.selectedKeys.containsAll(adapter.selectableKeys())) {
                    R.string.grid_select_none
                } else {
                    R.string.grid_select_all
                },
            )
        }

        // ---- 删除进度
        val deleting = state.deletingKeys.isNotEmpty()
        binding.deleteProgressWrap.visibility = if (deleting) View.VISIBLE else View.GONE
        if (deleting) {
            binding.deleteProgressText.text =
                getString(R.string.folder_deleting_progress, state.deleteDone, state.deleteTotal)
            binding.deleteProgress.max = state.deleteTotal
            binding.deleteProgress.progress = state.deleteDone
        } else if (wasDeleting && state.deleteFailures.isEmpty() && !viewModel.handedOffToSystem) {
            // 整轮删除顺利结束：提示一次（数字保留在 state 里，下一轮开始时才清零）。
            // 转交了系统确认框的那一轮不提示 —— 用户可能点拒绝，结果由系统那边的回调负责提示
            Snackbar.make(
                binding.root,
                getString(R.string.delete_done, state.deleteDone),
                Snackbar.LENGTH_SHORT,
            ).show()
        }
        wasDeleting = deleting

        // ---- 没删掉的文件夹：卡片已经回到列表，提示原因并给"重试"
        if (state.deleteFailures.isNotEmpty()) showDeleteFailures(state.deleteFailures)

        val hasRows = rows.isNotEmpty()
        binding.progress.visibility = if (state.loading && !hasRows) View.VISIBLE else View.GONE
        binding.emptyState.visibility = if (!state.loading && !hasRows) View.VISIBLE else View.GONE
        renderScanProgress(state)
        binding.emptyDesc.text = if (PermissionGate.hasReadPermission(this)) {
            getString(R.string.empty_no_images)
        } else {
            getString(R.string.empty_no_permission)
        }
        refreshBanner(state)
        refreshEmptyAction()

        if (!firstRenderLogged && !state.loading) {
            firstRenderLogged = true
            binding.recycler.post {
                // SD1：原来叫 P2Perf firstFrameDrawn，按 §4.1 统一成 folders.firstScreen（T2 采集点）
                Perf.mark(
                    "folders.firstScreen",
                    "ms" to (SystemClock.elapsedRealtime() - AndroidProcess.getStartElapsedRealtime()),
                    "fromCache" to state.fromCache,
                    "rows" to rows.size,
                    "folders" to state.groups.sumOf { it.folders.size },
                    "images" to state.totalImages,
                    "videos" to state.totalVideos,
                )
            }
        }
    }

    /**
     * SD4：列表只在"结构变了"时重建。
     *
     * 结构 = 卷分组快照 / 选中集合 / 删除中集合 / 是否显示视频；扫描进度**不算**结构。
     * 引用比较就够：Repository 只在 publish 新快照时换 `groups` 实例，进度更新走 `copy()` 复用同一个。
     * 1500 个目录的 buildRows + submit 反复跑会把主线程占满，掉帧红线会破。
     */
    private fun renderRows(state: FoldersUiState): List<FolderListItem> {
        val cached = renderedRows
        val structureSame = cached != null &&
            renderedGroups === state.groups &&
            renderedSelection == state.selectedKeys &&
            renderedDeleting == state.deletingKeys &&
            renderedShowVideos == state.showVideos &&
            renderedShowAllPhotosCard == showAllPhotosCard
        if (structureSame) return cached!!
        val rows = buildRows(state)
        renderedRows = rows
        renderedGroups = state.groups
        renderedSelection = state.selectedKeys
        renderedDeleting = state.deletingKeys
        renderedShowVideos = state.showVideos
        renderedShowAllPhotosCard = showAllPhotosCard
        adapter.submit(rows)
        return rows
    }

    /** SD4：扫描进度 —— 顶部一条细进度条 + 一行文字，扫完 / 失败 / 拔卡立刻消失 */
    private fun renderScanProgress(state: FoldersUiState) {
        val scan = state.scanProgress
        if (scan == null) {
            if (binding.scanProgressWrap.visibility != View.GONE) {
                binding.scanProgressWrap.visibility = View.GONE
            }
            return
        }
        binding.scanProgressWrap.visibility = View.VISIBLE
        binding.scanProgressText.text = getString(
            R.string.folder_scanning,
            volumeLabel(scan.volumeId, scan.removable),
            scan.dirs,
        )
    }

    private fun volumeLabel(volumeId: String, removable: Boolean): String =
        if (removable) getString(R.string.volume_removable, volumeId) else getString(R.string.volume_internal)

    /**
     * 一条说明条按优先级复用（避免首屏堆两条横幅）：
     * 1. Android 14 只授权了部分照片 → 点一下重新申请完整权限（§9.4）
     * 2. 有读取权限但缺「所有文件访问」→ 点一下去开启（卡内文件读不到，§5.5）
     */
    private fun refreshBanner(state: FoldersUiState) {
        val hasRead = PermissionGate.hasReadPermission(this)
        when {
            hasRead && PermissionHelper.isPartialPhotoAccess(this) -> {
                binding.permissionBanner.visibility = View.VISIBLE
                binding.permissionBanner.setText(R.string.settings_partial_banner)
                binding.permissionBanner.setOnClickListener {
                    permissionLauncher.launch(PermissionHelper.fullReadPermissions())
                }
            }
            hasRead && state.needsAllFilesAccess -> {
                binding.permissionBanner.visibility = View.VISIBLE
                binding.permissionBanner.setText(R.string.banner_all_files)
                binding.permissionBanner.setOnClickListener { openAllFilesSettings() }
            }
            else -> binding.permissionBanner.visibility = View.GONE
        }
    }

    private fun buildRows(state: FoldersUiState): List<FolderListItem> {
        if (state.groups.isEmpty()) return emptyList()
        val rows = ArrayList<FolderListItem>()
        // 菜单里关掉后就不再插这张卡，第一个文件夹直接顶到最上面
        if (showAllPhotosCard) {
            rows.add(
                FolderListItem.Card(
                    key = ALL_PHOTOS_KEY,
                    title = getString(R.string.all_photos),
                    // "全部照片"的张数与网格口径一致：关掉视频混排时不把视频算进去
                    count = state.totalImages,
                    videoCount = if (state.showVideos) state.totalVideos else 0,
                    refs = state.allCoverRefs,
                    allPhotos = true,
                    // SD6：缓存键要带"最新修改时间"，否则新增了更新的图，封面还挂着旧的
                    coverModified = latestModifiedOf(state),
                ),
            )
        }
        state.groups.forEach { group ->
            // R1：正在删除的文件夹不渲染（确认删除后卡片立刻消失，不等删完）
            val visible = group.folders.filter { keyOf(it) !in state.deletingKeys }
            if (visible.isEmpty()) return@forEach
            val groupImages = visible.sumOf { it.imageCount }
            val groupVideos = if (state.showVideos) visible.sumOf { it.videoCount } else 0
            rows.add(
                FolderListItem.Header(
                    key = group.volume.volumeId,
                    title = if (groupVideos > 0) {
                        getString(R.string.volume_header_videos, volumeName(group.volume), groupImages, groupVideos)
                    } else {
                        getString(R.string.volume_header, volumeName(group.volume), groupImages)
                    },
                    count = groupImages,
                ),
            )
            visible.forEach { folder ->
                val key = keyOf(folder)
                val hidden = state.hiddenKeys.contains(key)
                val pinned = ServiceLocator.sortPrefs.isPinned(key)
                val name = folder.displayName.ifBlank { getString(R.string.folder_root) }
                // 隐藏与置顶各加一个小后缀，避免"这个目录怎么没了/怎么跑到最前了"的疑惑
                val title = buildString {
                    append(name)
                    if (pinned) append(" · ").append(getString(R.string.folder_pinned_tag))
                    if (hidden) append(" · ").append(getString(R.string.folder_hidden_tag))
                }
                rows.add(
                    FolderListItem.Card(
                        key = key,
                        title = title,
                        count = folder.imageCount,
                        videoCount = if (state.showVideos) folder.videoCount else 0,
                        refs = folder.coverRefList(),
                        volumeId = folder.volumeId,
                        path = folder.path,
                        isRemovable = group.volume.isRemovable,
                        hidden = hidden,
                        pinned = pinned,
                        coverModified = folder.latestModified,
                    ),
                )
            }
        }
        return rows
    }

    /** SD6："全部照片"卡片的封面缓存键时间 = 所有目录里最新的那个（有更新的图进来，封面就该重拼） */
    private fun latestModifiedOf(state: FoldersUiState): Long =
        state.groups.maxOfOrNull { group -> group.folders.maxOfOrNull { it.latestModified } ?: 0L } ?: 0L

    private fun keyOf(folder: FolderIndexEntity): String =
        "${folder.volumeId}/${folder.path}"

    private fun volumeName(volume: VolumeEntity): String =
        if (volume.isRemovable) {
            getString(R.string.volume_removable, volume.volumeId)
        } else {
            getString(R.string.volume_internal)
        }

    /**
     * 封面格子尺寸按列宽算：卡片宽 = (屏宽 - RecyclerView 左右 padding - 每个 item 的左右 margin) / 列数。
     * 与布局里的 8dp padding、4dp margin 必须一致，改布局记得改这里。
     */
    private fun coverCellSize(spanCount: Int): Int {
        val density = resources.displayMetrics.density
        val width = resources.displayMetrics.widthPixels
        val padding = (RECYCLER_PADDING_DP * density).toInt()
        val margin = (ITEM_MARGIN_DP * density).toInt()
        val itemWidth = (width - padding * 2 - margin * 2 * spanCount) / spanCount
        return (itemWidth / 2).coerceAtLeast(24)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    // ------------------------------------------------------------------ 跳转

    /** 点卡片进网格页（P3）。"全部照片"不带卷/目录，交给 GridViewModel 走多源合并 */
    private fun openGrid(card: FolderListItem.Card) {
        startActivity(
            GridActivity.intent(
                context = this,
                volumeId = card.volumeId,
                folderPath = card.path,
                title = card.title,
                allPhotos = card.allPhotos,
                count = card.count,
                videoCount = card.videoCount,
            ),
        )
    }

    // ------------------------------------------------------------------ R1：多选

    private fun isSelecting(): Boolean = viewModel.state.value.selectedKeys.isNotEmpty()

    /** 多选态下单击切换选中；平时单击进网格页。"全部照片"在多选态下不可选，点了没反应 */
    private fun onCardClicked(card: FolderListItem.Card) {
        if (!isSelecting()) {
            openGrid(card)
            return
        }
        if (card.allPhotos) return
        viewModel.toggleSelected(card.key, adapter.selectableKeys())
    }

    /** R2：长按进入多选并选中这张（控制器只在"还不是多选态"时调用） */
    private fun enterSelectionAt(position: Int) {
        val key = adapter.keyAt(position) ?: return
        viewModel.toggleSelected(key, adapter.selectableKeys())
        syncSelectionBar()
    }

    /**
     * R2 滑动选择：手指划过的区间整段加进选中（与网格页同一口径：只加不减）。
     * Adapter 已经把勾选样式就地刷新，这里只负责把 key 写回 [FoldersUiState.selectedKeys]。
     */
    private fun addRangeSelection(anchor: Int, position: Int) {
        val added = adapter.selectRange(anchor, position)
        if (added.isEmpty()) return
        viewModel.setSelectedKeys(viewModel.state.value.selectedKeys + added)
        syncSelectionBar()
    }

    /** 拖动时先把顶栏计数与操作栏刷掉，别等下一帧 state 回灌 */
    private fun syncSelectionBar() {
        val count = viewModel.state.value.selectedKeys.size
        binding.toolbar.title = if (count == 0) {
            getString(R.string.folders_title)
        } else {
            getString(R.string.folder_selected_count, count)
        }
        binding.selectionBar.root.visibility = if (count == 0) View.GONE else View.VISIBLE
    }

    private fun selectedCards(): List<FolderListItem.Card> {
        val selected = viewModel.state.value.selectedKeys
        if (selected.isEmpty()) return emptyList()
        return adapter.currentCards().filter { it.key in selected }
    }

    /** 隐藏按钮：所选里有未隐藏的就隐藏，全部已隐藏则取消隐藏 */
    private fun applyHideOrUnhide() {
        val cards = selectedCards()
        if (cards.isEmpty()) return
        viewModel.setFoldersHidden(cards, FolderSelection.wantsHide(cards))
    }

    /** 置顶按钮：逻辑与隐藏相同 */
    private fun applyPinOrUnpin() {
        val cards = selectedCards()
        if (cards.isEmpty()) return
        viewModel.setFoldersPinned(cards, FolderSelection.wantsPin(cards))
    }

    /** 二次确认（危险操作，按钮红色）：N 个文件夹、共 X 张图片、Y 个视频 */
    private fun confirmDeleteSelected() {
        val cards = selectedCards()
        if (cards.isEmpty()) return
        val targets = FolderSelection.targetsOf(viewModel.state.value.selectedKeys, cards)
        val (images, videos) = FolderSelection.deleteTotals(targets, ServiceLocator.viewPrefs.showVideos)

        // 回收站提示只在"开了回收站、且所选全在内置存储"时成立：卡上的文件默认不进回收站
        val recoverable = ServiceLocator.deletePrefs.mode == DeleteMode.TRASH && cards.all { !it.isRemovable }
        val message = getString(R.string.folder_delete_multi_message, targets.size, images, videos) + "\n" +
            getString(if (recoverable) R.string.folder_delete_trash_hint else R.string.folder_delete_irreversible)

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.folder_delete_multi_title, targets.size))
            .setMessage(message)
            .setNegativeButton(R.string.delete_cancel, null)
            .setPositiveButton(R.string.delete_confirm_ok) { _, _ -> viewModel.deleteFolders(targets) }
            .create()
        dialog.show()
        dialog.tintDangerPositive(this)
    }

    /** 没删掉的文件夹：提示原因并提供"重试"（只重试这些，不动别的） */
    private fun showDeleteFailures(failures: List<FolderDeleteFailure>) {
        viewModel.clearDeleteFailures()
        val first = failures.first()
        val text = if (failures.size == 1) {
            getString(R.string.folder_delete_failed, folderLabel(first.key), reasonText(first.reason))
        } else {
            getString(R.string.folder_delete_failed_multi, failures.size, reasonText(first.reason))
        }
        Snackbar.make(binding.root, text, Snackbar.LENGTH_LONG)
            .setAction(R.string.delete_retry) {
                val targets = failures.map { failure ->
                    val card = adapter.findCard(failure.key)
                    FolderTarget(
                        key = failure.key,
                        volumeId = failure.volumeId,
                        path = failure.path,
                        imageCount = card?.count ?: 0,
                        videoCount = card?.videoCount ?: 0,
                    )
                }
                viewModel.deleteFolders(targets)
            }
            .show()
    }

    private fun folderLabel(key: String): String =
        key.substringAfterLast('/').ifBlank { getString(R.string.folder_root) }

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

    // ------------------------------------------------------------------ 系统确认框（没有全盘权限时）

    /** 没有全盘权限：整目录删除会落到系统确认框，每批 200 个 URI 依次弹 */
    private fun startSystemDelete(items: List<DeleteItem>) {
        val senders = ServiceLocator.deleteEngine.systemDeleteRequests(items)
        val batches = items.filter { it.isContent }.chunked(PermissionHelper.SYSTEM_DELETE_CHUNK)
        systemQueue.clear()
        systemConfirmed = 0
        batches.forEachIndexed { index, batch ->
            val sender = senders.getOrNull(index) ?: return@forEachIndexed
            systemQueue.addLast(IntentSenderRequest.Builder(sender).build() to batch.size)
        }
        val first = systemQueue.removeFirstOrNull() ?: return
        launchSystemBatch(first)
    }

    private fun launchSystemBatch(batch: Pair<IntentSenderRequest, Int>) {
        currentBatchSize = batch.second
        runCatching { systemDeleteLauncher.launch(batch.first) }.onFailure {
            systemQueue.clear()
            Snackbar.make(binding.root, R.string.delete_no_system_request, Snackbar.LENGTH_LONG).show()
        }
    }

    /**
     * 每批系统确认框返回。全部批次结束后刷新一次：
     * 用户取消 → 卡片在删除流程里已经放回列表，这里只做刷新；
     * 用户确认 → 按实际删除结果刷新并提示。
     */
    private fun onSystemBatchFinished(confirmed: Boolean) {
        if (confirmed) systemConfirmed += currentBatchSize
        val next = systemQueue.removeFirstOrNull()
        if (next != null) {
            launchSystemBatch(next)
            return
        }
        if (systemConfirmed > 0) {
            ServiceLocator.repository.refresh()
            Snackbar.make(
                binding.root,
                getString(R.string.delete_done, systemConfirmed),
                Snackbar.LENGTH_SHORT,
            ).show()
        }
        systemConfirmed = 0
    }

    /** SD4：「重建索引」二次确认（文案要说清"只动索引、不动文件"） */
    private fun confirmRebuildIndex() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.rebuild_index_title)
            .setMessage(R.string.rebuild_index_message)
            .setNegativeButton(R.string.delete_cancel, null)
            .setPositiveButton(R.string.rebuild_index_confirm) { _, _ ->
                viewModel.rebuildIndex()
                Snackbar.make(binding.root, R.string.rebuild_index_started, Snackbar.LENGTH_SHORT).show()
            }
            .show()
    }

    /** R-04：文件夹排序（时间 / 名称 / 张数，升降序）。对话框与网格页共用，把第三项文案改成"张数" */
    private fun showFolderSortDialog() {
        val state = viewModel.state.value
        val view = layoutInflater.inflate(R.layout.dialog_sort, null)
        val group = view.findViewById<RadioGroup>(R.id.sortGroup)
        val ascSwitch = view.findViewById<MaterialSwitch>(R.id.sortAsc)
        view.findViewById<android.widget.RadioButton>(R.id.radioSize)
            .setText(R.string.sort_count)
        ascSwitch.isChecked = state.folderAsc
        when (state.folderSort) {
            SortKey.NAME -> group.check(R.id.radioName)
            SortKey.COUNT, SortKey.SIZE -> group.check(R.id.radioSize)
            SortKey.TIME -> group.check(R.id.radioTime)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.sort_title)
            .setView(view)
            .setNegativeButton(R.string.delete_cancel, null)
            .setPositiveButton(R.string.sort_apply) { _, _ ->
                val key = when (group.checkedRadioButtonId) {
                    R.id.radioName -> SortKey.NAME
                    R.id.radioSize -> SortKey.COUNT
                    else -> SortKey.TIME
                }
                viewModel.setFolderSort(key, ascSwitch.isChecked)
            }
            .show()
    }

    // ------------------------------------------------------------------ 权限

    private fun refreshEmptyAction() {
        val hasRead = PermissionGate.hasReadPermission(this)
        binding.emptyAction.setText(if (hasRead) R.string.action_rescan else R.string.action_grant_read)
        binding.emptyAction.setOnClickListener {
            if (hasRead) {
                viewModel.refresh()
            } else {
                permissionLauncher.launch(PermissionGate.readPermissions())
            }
        }
    }

    /** 国产 ROM 上"所有文件访问"入口深浅不一，按顺序试，全都跳不过去再给手动路径文案（§10） */
    private fun openAllFilesSettings() {
        for (intent in PermissionGate.allFilesAccessIntents(this)) {
            val launched = runCatching { startActivity(intent) }.isSuccess
            if (launched) return
        }
        Toast.makeText(this, R.string.all_files_manual_hint, Toast.LENGTH_LONG).show()
    }

    companion object {
        private const val ALL_PHOTOS_KEY = "all"
        private const val RECYCLER_PADDING_DP = 8
        private const val ITEM_MARGIN_DP = 4
        private const val ALL_PHOTOS_COVER_DP = 96

        /** R1：被删卡片的渐隐时长 */
        private const val REMOVE_ANIM_MS = 200L

        /** SD6：停手后多久批量发封面（§4.6 第 4 条） */
        private const val COVER_IDLE_DELAY_MS = 120L
    }
}
