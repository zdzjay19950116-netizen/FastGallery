package com.fastgallery.local.data.media

/**
 * 已经排好序的内存快照分页（P0 补救 R-04）。
 *
 * 为什么要单独一套：内置卷的键集分页只认"时间 + _ID"这一个顺序（§5.2），
 * 按名称/大小排的时候没法再用它 —— 键集条件会算错。这里的做法是
 * "一次把整个目录读进内存、按用户选的键排好、再按位置切片"：
 *
 * - 只在用户选了非默认排序时才会走到这里，默认"时间/降序"仍然走原来的流式 SQL；
 * - 万级目录 ≈ 几 MB，[Companion.DRAIN_PAGE] 条一批地读，不会一次性把游标撑爆；
 * - 快照是静态的，位置分页天然安全（列表不会在翻页途中变），删除时由上层整体重载。
 */
class SnapshotPageSource(
    private val snapshot: List<MediaItem>,
    private val comparator: Comparator<MediaItem>,
) : MediaPageSource {

    private val sorted: List<MediaItem> = snapshot.sortedWith(comparator)
    private var served = 0

    override suspend fun loadPage(after: MediaCursor?, limit: Int): List<MediaItem> {
        if (limit <= 0 || served >= sorted.size) return emptyList()
        val end = (served + limit).coerceAtMost(sorted.size)
        val page = ArrayList(sorted.subList(served, end))
        served = end
        return page
    }
}
