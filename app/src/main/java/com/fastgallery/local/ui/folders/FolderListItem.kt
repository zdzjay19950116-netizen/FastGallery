package com.fastgallery.local.ui.folders

/**
 * 文件夹页的列表项。用同一个 RecyclerView 承载"卷分组标题 + 文件夹卡片"，
 * 标题项由 SpanSizeLookup 拉满整行（2 列 / 平板 3 列）。
 */
sealed interface FolderListItem {

    /** [key] = 所属卷的 id，列表做增量刷新时用它识别"同一条标题"（张数变了也还是它） */
    data class Header(val title: String, val count: Int, val key: String = "") : FolderListItem

    data class Card(
        val key: String,
        val title: String,
        val count: Int,
        val refs: List<String>,
        val allPhotos: Boolean = false,
        val volumeId: String = "",
        val path: String = "",
        val isRemovable: Boolean = false,
        /** P5：该目录的视频数，>0 时计数文案变"x 张 · y 视频" */
        val videoCount: Int = 0,
        /** P0 补救 R-02：是否被隐藏（只在"显示隐藏文件夹"打开时才会出现） */
        val hidden: Boolean = false,
        /** P0 补救 R-02：是否置顶 */
        val pinned: Boolean = false,
        /**
         * SD6：目录最新修改时间，进封面缓存键（`cellSize#refs hash#maxModified`）。
         * 目录里换了图这个值就变，磁盘/内存里的旧封面自然失效，不用等 LRU 淘汰。
         */
        val coverModified: Long = 0L,
    ) : FolderListItem
}
