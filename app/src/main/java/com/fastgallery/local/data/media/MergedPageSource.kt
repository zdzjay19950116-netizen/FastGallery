package com.fastgallery.local.data.media

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * 多源合并分页（"全部照片"、以及 P5 起"图片 + 视频混排"用）：内置卷 SQL 分页 + 每张卡的内存分页。
 *
 * 做法是 k 路归并：每页从每个源各取最多 limit 条，再按 [MediaOrder] 归并出最新 limit 条。
 * 各源都用"全局游标"过滤，所以丢弃的候选下一轮会被重新取到，不会漏图。
 *
 * P5 补一致性：图片与视频是两个 _ID 空间（同一秒里同时有照片和视频时，sortId 互相没有意义），
 * 边界那一秒可能被两个源各返回一次。这里保留上一页的 ref 集合并跳过，重复项不会进列表；
 * 跳过后继续往下取，页大小照样能填满，不会少项。
 */
class MergedPageSource(private val sources: List<MediaPageSource>) : MediaPageSource {

    /** 上一页返回过的 ref：只为挡住"同秒跨集合"的边界重复，不用于去重整表 */
    private var previousRefs: Set<String> = emptySet()

    override suspend fun loadPage(after: MediaCursor?, limit: Int): List<MediaItem> {
        if (limit <= 0) return emptyList()
        if (sources.isEmpty()) return emptyList()
        if (sources.size == 1) {
            val page = sources[0].loadPage(after, limit)
            previousRefs = page.mapTo(HashSet(page.size)) { it.ref }
            return page
        }

        val pages = coroutineScope {
            sources.map { source -> async { source.loadPage(after, limit) } }.awaitAll()
        }
        val cursors = IntArray(pages.size)
        val out = ArrayList<MediaItem>(preallocCapacity(limit))
        // 上限同时挡住 limit * 2 的整数溢出（Int.MAX_VALUE * 2 是负数，HashSet 会直接抛异常）
        val emitted = HashSet<String>(preallocCapacity(limit) * 2)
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
            val item = pages[best][cursors[best]]
            cursors[best]++
            if (item.ref in previousRefs || !emitted.add(item.ref)) continue
            out.add(item)
        }
        previousRefs = out.mapTo(HashSet(out.size)) { it.ref }
        return out
    }

    override fun close() {
        sources.forEach { it.close() }
    }
}
