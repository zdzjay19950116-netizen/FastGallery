package com.fastgallery.local.ui.folders

/**
 * 文件夹页的列表项。用同一个 RecyclerView 承载"卷分组标题 + 文件夹卡片"，
 * 标题项由 SpanSizeLookup 拉满整行（2 列 / 平板 3 列）。
 */
sealed interface FolderListItem {

    data class Header(val title: String, val count: Int) : FolderListItem

    data class Card(
        val key: String,
        val title: String,
        val count: Int,
        val refs: List<String>,
        val allPhotos: Boolean = false,
        val volumeId: String = "",
        val path: String = "",
        val isRemovable: Boolean = false,
    ) : FolderListItem
}
