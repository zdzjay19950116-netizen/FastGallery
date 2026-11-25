package com.fastgallery.local.data.media

/**
 * 卡上文件的分页（内存版）：直扫结果已经在内存里，分页只需按游标找起点。
 *
 * 为什么可以整个放进内存：卡上一个目录通常几百到几千张，MediaItem 是纯数据对象，
 * 一万条也就几 MB。真正的大头（缩略图）在 [com.fastgallery.local.image.ThumbnailLoader] 里管。
 */
class FilePageSource(items: List<MediaItem>) : MediaPageSource {

    private val sorted: List<MediaItem> = items.sortedWith(MediaOrder.NEWEST_FIRST)

    override suspend fun loadPage(after: MediaCursor?, limit: Int): List<MediaItem> {
        if (limit <= 0 || sorted.isEmpty()) return emptyList()
        val start = if (after == null) {
            0
        } else {
            // 第一条"比游标更旧"的位置（等于游标的那条要跳过，避免重复）
            sorted.indexOfFirst { MediaOrder.compare(it, after) > 0 }
        }
        if (start < 0) return emptyList()
        val end = (start + limit).coerceAtMost(sorted.size)
        return sorted.subList(start, end)
    }
}
