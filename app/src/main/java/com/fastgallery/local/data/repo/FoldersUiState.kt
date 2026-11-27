package com.fastgallery.local.data.repo

import com.fastgallery.local.data.db.FolderIndexEntity
import com.fastgallery.local.data.db.VolumeEntity
import com.fastgallery.local.data.prefs.SortKey
import com.fastgallery.local.delete.DeleteFailureReason

/** 一个卷下面的一组文件夹（文件夹页按卷分组） */
data class VolumeGroup(
    val volume: VolumeEntity,
    val folders: List<FolderIndexEntity>,
)

/**
 * 文件夹页的完整状态。UI 只读这个，不再自己查库。
 * groups 为空且 loading=false 时显示空态；needsAllFilesAccess=true 时显示顶部说明条。
 *
 * P5 新增：totalVideos（"全部照片"卡要显示"x 张 · y 视频"）与两个视频开关的当前值，
 * UI 不再自己去读 SharedPreferences，口径全在 Repository 里统一过滤。
 */
data class FoldersUiState(
    val groups: List<VolumeGroup> = emptyList(),
    val totalImages: Int = 0,
    val totalVideos: Int = 0,
    val allCoverRefs: List<String> = emptyList(),
    val loading: Boolean = true,
    val fromCache: Boolean = false,
    val needsReadPermission: Boolean = false,
    val needsAllFilesAccess: Boolean = false,
    val lastRefreshAt: Long = 0L,
    val showVideos: Boolean = true,
    val showVideoFolders: Boolean = false,
    /** P0 补救 R-02：是否正在显示隐藏目录；hiddenCount 是隐藏总数（设置页要显示） */
    val showHidden: Boolean = false,
    val hiddenCount: Int = 0,
    /** P0 补救 R-04：当前文件夹排序口径，菜单勾选状态从这里取 */
    val folderSort: SortKey = SortKey.TIME,
    val folderAsc: Boolean = false,
    /** 当前被隐藏的 (volumeId/path) 集合：卡片要据此显示"已隐藏"标签 */
    val hiddenKeys: Set<String> = emptySet(),

    // ------------------------------------------------------------ R1：多选与批量删除

    /** 多选态下被选中的文件夹（"volumeId/path"）；为空表示不在多选态 */
    val selectedKeys: Set<String> = emptySet(),

    /**
     * 正在删除的文件夹：确认删除的那一刻就进这个集合，列表立刻不再渲染它们，
     * 直到删除结束（成功或失败）才移除。后台刷新期间也靠它挡住，卡片不会闪回来。
     */
    val deletingKeys: Set<String> = emptySet(),

    /** 删除进度（已处理的项数 / 预计总项数）。只在 deletingKeys 非空时显示 */
    val deleteDone: Int = 0,
    val deleteTotal: Int = 0,

    /** 这一轮删除里没删掉的文件夹：卡片已回到列表，UI 提示原因并提供"重试" */
    val deleteFailures: List<FolderDeleteFailure> = emptyList(),

    // ------------------------------------------------------------ SD4：扫描进度

    /**
     * 正在扫描卡时的进度；null = 没在扫。
     *
     * 只在扫描期间非空，扫完 / 失败 / 拔卡立刻清掉。UI 只据此显示"顶部一条细进度条 +
     * 正在扫描 SD 卡 · 已发现 N 个文件夹"，不改列表版式（SD4 红线）。
     */
    val scanProgress: ScanProgress? = null,
)

/**
 * SD4：扫描进度。[dirs] 是已发现的目录数，[files] 是已处理的文件数（都只用于展示）。
 * 卡的名字由 UI 按 [removable] 拼（`volume_removable` / `volume_internal`），
 * 这样 `strings.xml` 之外不出现中文。
 */
data class ScanProgress(
    val volumeId: String,
    val removable: Boolean,
    val dirs: Int,
    val files: Int,
)

/** 没删掉的文件夹。[key] 与 [FoldersUiState.deletingKeys] 同一口径 */
data class FolderDeleteFailure(
    val key: String,
    val volumeId: String,
    val path: String,
    val reason: DeleteFailureReason,
    val detail: String? = null,
)
