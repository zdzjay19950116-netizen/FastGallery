package com.fastgallery.local.data.media

import com.fastgallery.local.data.db.MediaIndexDao
import com.fastgallery.local.data.db.toMediaItem

/**
 * SD3：卡卷的键集分页源 —— 一页一条 SQL，**一次磁盘遍历都不做**（T4 / T8 的实现）。
 *
 * 取代 SD2 的"整卷直扫结果装进内存再 [FilePageSource] 分页"：
 * - 进 1 万张的目录不再是"扫全卡 + 全表 filter"，而是 `media_index` 的一条键集查询（≤300ms）；
 * - "全部照片"也不再随卡上张数吃掉内存（原来 4 万条 `MediaItem` 常驻）。
 *
 * 游标口径（必须与 [MediaOrder.compare] 等价，否则同秒并列会漏图/重图）：
 * - 卡行的 `sortId` 恒为 0；
 * - 游标来自卡（`sortId = 0`）→ `modified DESC, path DESC`，同秒按 `path` 续页；
 * - 游标来自内置卷（`sortId = _ID > 0`）→ 同一秒的卡行在 [MediaOrder] 里都比它旧，
 *   所以整秒的卡行都算下一页，**不能**再用 `path` 比较（"全部照片"跨卷合并的边界）。
 *
 * SQL 侧在同一条语句里写完这个谓词（[MediaIndexDao.pageByFolder] / [MediaIndexDao.pageByVolume]），
 * [afterCursor] 是它的 Kotlin 镜像，只给单测钉语义，生产代码不调用。
 */
class CardIndexPageSource(
    private val dao: MediaIndexDao,
    private val volumeId: String,
    /** null = 该卷全部目录（"全部照片"用） */
    private val folderPath: String?,
    /** 关掉"显示视频"时连行都不取（不是取回来再滤），页大小才不会被视频挤掉 */
    private val includeVideos: Boolean,
) : MediaPageSource {

    override suspend fun loadPage(after: MediaCursor?, limit: Int): List<MediaItem> {
        if (limit <= 0) return emptyList()
        val afterModified = after?.modified
        val afterSortId = after?.sortId ?: 0L
        val afterPath = after?.ref ?: ""
        val rows = if (folderPath == null) {
            dao.pageByVolume(
                volumeId = volumeId,
                includeVideos = includeVideos,
                afterModified = afterModified,
                afterSortId = afterSortId,
                afterPath = afterPath,
                limit = limit,
            )
        } else {
            dao.pageByFolder(
                volumeId = volumeId,
                folderPath = folderPath,
                includeVideos = includeVideos,
                afterModified = afterModified,
                afterSortId = afterSortId,
                afterPath = afterPath,
                limit = limit,
            )
        }
        return rows.map { it.toMediaItem() }
    }

    companion object {

        /**
         * SQL 里那段游标谓词的 Kotlin 镜像（单测用）：返回 true 表示该行属于游标之后的一页。
         *
         * 与 `MediaOrder.compare(modified, 0L, path, cursor...) > 0` 必须完全等价 ——
         * `CardIndexPagingTest` 用随机同秒语料对跑这两套实现。
         */
        fun afterCursor(modified: Long, path: String, cursor: MediaCursor?): Boolean {
            if (cursor == null) return true
            if (modified != cursor.modified) return modified < cursor.modified
            // 同一秒：游标来自内置卷时卡行一律更旧；游标也来自卡时按 path 倒序续页
            return cursor.sortId > 0L || path < cursor.ref
        }
    }
}
