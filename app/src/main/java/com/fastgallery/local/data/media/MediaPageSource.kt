package com.fastgallery.local.data.media

/**
 * 分页游标：`(modified, sortId, ref)`。
 *
 * 为什么不用 LIMIT/OFFSET：分页期间相册被删/被加，OFFSET 会漏图或重复（§5.2）。
 * 键集分页只记"最后一条是谁"，下一批严格取"比它更旧的"，天然免疫数据变动。
 *
 * 为什么排序键要三元组：相机连拍、批量拷贝会产生大量同秒文件，只按时间排序会错位/漏图。
 */
data class MediaCursor(
    val modified: Long,
    val sortId: Long,
    val ref: String,
) {
    companion object {
        fun of(item: MediaItem): MediaCursor = MediaCursor(item.modified, item.sortId, item.ref)
    }
}

/** 全 App 统一的"最新在前"比较器与比较函数 */
object MediaOrder {

    /**
     * 负数 = a 排在 b 前面（更新）。
     * 与 MediaStore 的 `DATE_MODIFIED DESC, _ID DESC` 严格一致，才能在 SQL 与内存分页之间来回切。
     */
    fun compare(
        modifiedA: Long,
        sortIdA: Long,
        refA: String,
        modifiedB: Long,
        sortIdB: Long,
        refB: String,
    ): Int {
        if (modifiedA != modifiedB) return modifiedB.compareTo(modifiedA)
        if (sortIdA != sortIdB) return sortIdB.compareTo(sortIdA)
        return refB.compareTo(refA)
    }

    fun compare(a: MediaItem, b: MediaItem): Int =
        compare(a.modified, a.sortId, a.ref, b.modified, b.sortId, b.ref)

    fun compare(item: MediaItem, cursor: MediaCursor): Int =
        compare(item.modified, item.sortId, item.ref, cursor.modified, cursor.sortId, cursor.ref)

    val NEWEST_FIRST: Comparator<MediaItem> = Comparator { a, b -> compare(a, b) }
}

/** 一个可按游标翻页的媒体源（内置卷 SQL 分页 / 卡上内存分页 / 多源合并） */
interface MediaPageSource {

    /** after = null 表示第一页；返回不足 limit 条即视为到底 */
    suspend fun loadPage(after: MediaCursor?, limit: Int): List<MediaItem>

    fun close() = Unit
}

/** 没有可用数据时的空实现（卷被拔掉 / 无权限 / 目录不存在） */
object EmptyPageSource : MediaPageSource {
    override suspend fun loadPage(after: MediaCursor?, limit: Int): List<MediaItem> = emptyList()
}
