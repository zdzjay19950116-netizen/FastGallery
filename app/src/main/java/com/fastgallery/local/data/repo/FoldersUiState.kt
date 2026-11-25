package com.fastgallery.local.data.repo

import com.fastgallery.local.data.db.FolderIndexEntity
import com.fastgallery.local.data.db.VolumeEntity

/** 一个卷下面的一组文件夹（文件夹页按卷分组） */
data class VolumeGroup(
    val volume: VolumeEntity,
    val folders: List<FolderIndexEntity>,
)

/**
 * 文件夹页的完整状态。UI 只读这个，不再自己查库。
 * groups 为空且 loading=false 时显示空态；needsAllFilesAccess=true 时显示顶部说明条。
 */
data class FoldersUiState(
    val groups: List<VolumeGroup> = emptyList(),
    val totalImages: Int = 0,
    val allCoverRefs: List<String> = emptyList(),
    val loading: Boolean = true,
    val fromCache: Boolean = false,
    val needsReadPermission: Boolean = false,
    val needsAllFilesAccess: Boolean = false,
    val lastRefreshAt: Long = 0L,
)
