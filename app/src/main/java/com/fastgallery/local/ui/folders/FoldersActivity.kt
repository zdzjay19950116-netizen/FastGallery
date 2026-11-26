package com.fastgallery.local.ui.folders

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import com.fastgallery.local.R
import com.fastgallery.local.core.ServiceLocator
import com.fastgallery.local.core.log.Lg
import com.fastgallery.local.core.permission.PermissionGate
import com.fastgallery.local.core.permission.PermissionHelper
import com.fastgallery.local.data.db.VolumeEntity
import com.fastgallery.local.data.db.coverRefList
import com.fastgallery.local.data.repo.FoldersUiState
import com.fastgallery.local.databinding.ActivityFoldersBinding
import com.fastgallery.local.ui.grid.GridActivity
import com.fastgallery.local.ui.settings.SettingsActivity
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
                rows.add(
                    FolderListItem.Card(
                        key = "${folder.volumeId}/${folder.path}",
                        title = folder.displayName.ifBlank { getString(R.string.folder_root) },
                        count = folder.imageCount,
                        videoCount = if (state.showVideos) folder.videoCount else 0,
                        refs = folder.coverRefList(),
                        volumeId = folder.volumeId,
                        path = folder.path,
                        isRemovable = group.volume.isRemovable,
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
    }
}
