package com.fastgallery.local.data.media

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * 多源合并分页（"全部照片"用）：内置卷 SQL 分页 + 每张卡的内存分页。
 *
 * 做法是 k 路归并：每页从每个源各取最多 limit 条，再按 [MediaOrder] 归并出最新 limit 条。
 * 各源都用"全局游标"过滤，所以丢弃的候选下一轮会被重新取到，不会漏图也不会重复。
 */
class MergedPageSource(private val sources: List<MediaPageSource>) : MediaPageSource {

    override suspend fun loadPage(after: MediaCursor?, limit: Int): List<MediaItem> {
        if (limit <= 0) return emptyList()
        if (sources.isEmpty()) return emptyList()
        if (sources.size == 1) return sources[0].loadPage(after, limit)

        val pages = coroutineScope {
            sources.map { source -> async { source.loadPage(after, limit) } }.awaitAll()
        }
        val cursors = IntArray(pages.size)
        val out = ArrayList<MediaItem>(limit)
        while (out.size < limit) {
            var best = -1
            for (index in pages.indices) {
                if (cursors[index] >= pages[index].size) continue
                if (best == -1) {
                    best = index
                } else {
                    val candidate = pages[index][cursors[index]]
                    val current = pages[best][cursors[best]]
                    if (MediaOrder.compare(candidate, current) < 0) best = index
                }
            }
            if (best == -1) break
            out.add(pages[best][cursors[best]])
            cursors[best]++
        }
        return out
    }

    override fun close() {
        sources.forEach { it.close() }
    }
}
