package com.fastgallery.local.ui.folders

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.PopupMenu
import android.widget.RadioGroup
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import com.fastgallery.local.R
import com.fastgallery.local.core.ServiceLocator
import com.fastgallery.local.core.log.Lg
import com.fastgallery.local.core.permission.PermissionGate
import com.fastgallery.local.core.permission.PermissionHelper
import com.fastgallery.local.core.ui.applySystemBarInsets
import com.fastgallery.local.data.db.VolumeEntity
import com.fastgallery.local.data.db.coverRefList
import com.fastgallery.local.data.prefs.SortKey
import com.fastgallery.local.data.repo.FoldersUiState
import com.fastgallery.local.databinding.ActivityFoldersBinding
import com.fastgallery.local.delete.DeleteItem
import com.fastgallery.local.ui.grid.GridActivity
import com.fastgallery.local.ui.settings.SettingsActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * 首屏文件夹页：只列"有图片的文件夹"，按卷分组，四宫格拼贴封面。
 *
 * P6 只加了两个入口：溢出菜单的「设置」、以及 Android 14「仅选择部分照片」的说明条（§9.4）。
 * 文件夹卡片本身的交互一行没改。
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
        // 文件夹卡片不需要 item 动画，省一帧也不会有视觉损失
        binding.recycler.itemAnimator = null

        adapter = FoldersAdapter(
            coverLoader = ServiceLocator.coverLoader,
            coverCellSize = coverCellSize(spanCount),
            allPhotosCellSize = dp(ALL_PHOTOS_COVER_DP) / 2,
            onCardClick = { card -> openGrid(card) },
            onCardLongClick = { card, anchor -> showFolderMenu(card, anchor) },
        )
        binding.recycler.adapter = adapter

        // P6：设置页（删除方式 / 权限状态 / 最近删除入口）
        binding.toolbar.inflateMenu(R.menu.menu_folders)
        binding.toolbar.menu.findItem(R.id.action_show_video_folders).isChecked =
            ServiceLocator.viewPrefs.showVideoFolders
        binding.toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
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
                else -> false
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collectLatest { render(it) }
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
    }

    override fun onDestroy() {
        adapter.cancel()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ 渲染

    private fun render(state: FoldersUiState) {
        val rows = buildRows(state)
        adapter.submit(rows)

        binding.toolbar.menu.findItem(R.id.action_show_hidden)?.isChecked = state.showHidden

        val hasRows = rows.isNotEmpty()
        binding.progress.visibility = if (state.loading && !hasRows) View.VISIBLE else View.GONE
        binding.emptyState.visibility = if (!state.loading && !hasRows) View.VISIBLE else View.GONE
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
                Lg.i(
                    "P2Perf firstFrameDrawn fromCache=${state.fromCache} rows=${rows.size} " +
                        "folders=${state.groups.sumOf { it.folders.size }} images=${state.totalImages}",
                )
            }
        }
    }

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
        rows.add(
            FolderListItem.Card(
                key = ALL_PHOTOS_KEY,
                title = getString(R.string.all_photos),
                // "全部照片"的张数与网格口径一致：关掉视频混排时不把视频算进去
                count = state.totalImages,
                videoCount = if (state.showVideos) state.totalVideos else 0,
                refs = state.allCoverRefs,
                allPhotos = true,
            ),
        )
        state.groups.forEach { group ->
            val groupImages = group.folders.sumOf { it.imageCount }
            val groupVideos = if (state.showVideos) group.folders.sumOf { it.videoCount } else 0
            rows.add(
                FolderListItem.Header(
                    title = if (groupVideos > 0) {
                        getString(R.string.volume_header_videos, volumeName(group.volume), groupImages, groupVideos)
                    } else {
                        getString(R.string.volume_header, volumeName(group.volume), groupImages)
                    },
                    count = groupImages,
                ),
            )
            group.folders.forEach { folder ->
                val key = "${folder.volumeId}/${folder.path}"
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
                    ),
                )
            }
        }
        return rows
    }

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

    // ------------------------------------------------------------------ P0 补救：文件夹长按菜单

    /**
     * R-02 / F7：长按文件夹的菜单。
     *
     * 三个动作都只改"展示口径"或走统一的删除引擎：
     * - 隐藏：写 hidden_folder，默认立刻从列表消失（原版就是这个行为）
     * - 置顶：写 SortPrefs，排在同卷最前
     * - 删除整个文件夹：先确认，再把整个目录的项交给 DeleteEngine（走设置的删除方式）
     */
    private fun showFolderMenu(card: FolderListItem.Card, anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, MENU_HIDE, 0, if (card.hidden) R.string.folder_unhide else R.string.folder_hide)
        popup.menu.add(0, MENU_PIN, 1, if (card.pinned) R.string.folder_unpin else R.string.folder_pin)
        popup.menu.add(0, MENU_DELETE, 2, R.string.folder_delete)
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MENU_HIDE -> viewModel.setFolderHidden(card.volumeId, card.path, !card.hidden)
                MENU_PIN -> viewModel.setPinned(card.volumeId, card.path, !card.pinned)
                MENU_DELETE -> confirmDeleteFolder(card)
            }
            true
        }
        popup.show()
    }

    private fun confirmDeleteFolder(card: FolderListItem.Card) {
        val total = card.count + if (ServiceLocator.viewPrefs.showVideos) card.videoCount else 0
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.folder_delete_title, card.title))
            .setMessage(getString(R.string.folder_delete_message, total))
            .setNegativeButton(R.string.delete_cancel, null)
            .setPositiveButton(R.string.delete_confirm_ok) { _, _ -> deleteFolder(card) }
            .create()
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(
            ContextCompat.getColor(this, R.color.delete_red),
        )
    }

    private fun deleteFolder(card: FolderListItem.Card) {
        lifecycleScope.launch {
            val items = ServiceLocator.gridRepository.collectFolderItems(card.volumeId, card.path)
            if (items.isEmpty()) {
                Toast.makeText(this@FoldersActivity, R.string.folder_delete_empty, Toast.LENGTH_SHORT).show()
                return@launch
            }
            val outcome = ServiceLocator.deleteEngine.delete(items, ServiceLocator.deletePrefs.mode)
            if (outcome.removed.isNotEmpty()) {
                ServiceLocator.repository.refresh()
                Snackbar.make(
                    binding.root,
                    getString(R.string.delete_done, outcome.removed.size),
                    Snackbar.LENGTH_SHORT,
                ).show()
            }
            if (outcome.needsConfirm.isNotEmpty()) startSystemDelete(outcome.needsConfirm)
            if (outcome.failures.isNotEmpty()) {
                Snackbar.make(
                    binding.root,
                    getString(R.string.delete_failed, outcome.failures.size, ""),
                    Snackbar.LENGTH_LONG,
                ).show()
            }
        }
    }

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

        // PopupMenu 自造 item id：不建 menu XML，三个动作不值得单开资源
        private const val MENU_HIDE = 1
        private const val MENU_PIN = 2
        private const val MENU_DELETE = 3
    }
}
