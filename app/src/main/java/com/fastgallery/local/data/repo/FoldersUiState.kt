package com.fastgallery.local.data.repo

import com.fastgallery.local.data.db.FolderIndexEntity
import com.fastgallery.local.data.db.VolumeEntity
import com.fastgallery.local.data.prefs.SortKey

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
)
