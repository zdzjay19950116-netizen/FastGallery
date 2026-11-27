package com.fastgallery.local.data.repo

import android.content.Context
import android.os.SystemClock
import androidx.room.withTransaction
import com.fastgallery.local.core.log.Lg
import com.fastgallery.local.core.perf.Perf
import com.fastgallery.local.core.permission.PermissionGate
import com.fastgallery.local.data.db.GalleryDatabase
import com.fastgallery.local.data.media.CardIndexPageSource
import com.fastgallery.local.data.media.DirectScanner
import com.fastgallery.local.data.media.EmptyPageSource
import com.fastgallery.local.data.media.MediaItem
import com.fastgallery.local.data.media.MediaOrder
import com.fastgallery.local.data.media.MediaPageSource
import com.fastgallery.local.data.media.MediaStorePageSource
import com.fastgallery.local.data.media.MergedPageSource
import com.fastgallery.local.data.media.SnapshotPageSource
import com.fastgallery.local.data.media.VolumeEnumerator
import com.fastgallery.local.data.media.VolumeInfo
import com.fastgallery.local.data.media.VolumeScanGate
import com.fastgallery.local.data.prefs.SortKey
import com.fastgallery.local.data.prefs.SortPrefs
import com.fastgallery.local.data.prefs.ViewPrefs
import com.fastgallery.local.delete.DeleteItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 网格页的数据入口：把"某个文件夹"或"全部照片"翻译成一条可分页的媒体源。
 *
 * 数据源的选择（P2 §3.1 / §5.5，SD3 改卡卷分页口径）：
 * - 内置卷 → MediaStore 键集分页（快、有系统索引）；§17.5 起图片与视频各一条源再归并
 * - 可移动卷 → **`media_index` 键集分页**（[CardIndexPageSource]），一页一条 SQL，零扫描
 *
 * SD3 之前卡卷走的是"整卷直扫结果装进内存再分页"（SD2 的 [VolumeScanGate] 60 s 复用），
 * 进目录会被 TTL 过期拖去全卡扫、"全部照片"还要把整卷条目常驻内存；现在两条都改成查表。
 * 索引里**没有这个目录**（新目录 / 增量漏扫 / 刚插卡）时，只扫这一个目录（[DirectScanner.scanFolder]）
 * 写库后再查，**任何情况下都不退化成全卡扫**（计划书 §4.3 第 6 条）。
 *
 * 视频是否混排由 [ViewPrefs.showVideos] 决定：关掉时 SQL 里直接不带视频行，
 * 不是取回来再滤 —— 否则一页 200 个名额会被视频挤掉一部分。
 */
class GridRepository(
    private val context: Context,
    private val volumeEnumerator: VolumeEnumerator,
    private val directScanner: DirectScanner,
    private val scanGate: VolumeScanGate,
    private val prefs: ViewPrefs,
    private val sortPrefs: SortPrefs,
    /** SD3：卡卷分页读 `media_index`、单目录兜底写库要用 */
    private val db: GalleryDatabase,
) {

    private val mediaIndexDao get() = db.mediaIndexDao()

    private val dirIndexDao get() = db.dirIndexDao()

    /** 打开某个文件夹（volumeId + 相对路径）；目录已不存在时返回空源，由 UI 显示空态 */
    suspend fun folderSource(
        volumeId: String,
        folderPath: String,
        sort: SortKey = SortKey.TIME,
        ascending: Boolean = false,
    ): MediaPageSource = withContext(Dispatchers.IO) {
        val volume = mountedVolume(volumeId) ?: return@withContext EmptyPageSource
        val sources = ArrayList<MediaPageSource>(2)
        if (!volume.isRemovable) {
            sources.add(MediaStorePageSource(context, volume, folderPath))
            if (prefs.showVideos) {
                sources.add(MediaStorePageSource(context, volume, folderPath, isVideo = true))
            }
        } else {
            sources.add(cardFolderSource(volume, folderPath))
        }
        order(sources, sort, ascending)
    }

    /** "全部照片"：内置卷全部图片（+视频）+ 每张卡上的全部，按时间合并 */
    suspend fun allPhotosSource(
        sort: SortKey = SortKey.TIME,
        ascending: Boolean = false,
    ): MediaPageSource = withContext(Dispatchers.IO) {
        val volumes = enumerateVolumes()
        if (volumes.isEmpty()) return@withContext EmptyPageSource
        val sources = ArrayList<MediaPageSource>(volumes.size * 2)
        for (volume in volumes) {
            if (volume.isRemovable) {
                if (!canReadAllFiles()) {
                    Perf.mark("grid.cardIndex", "volume" to volume.id, "reason" to "noAllFiles")
                    continue
                }
                // SD3：整卷键集分页（T8），不再把卡上全部条目读进内存
                sources.add(
                    CardIndexPageSource(
                        dao = mediaIndexDao,
                        volumeId = volume.id,
                        folderPath = null,
                        includeVideos = prefs.showVideos,
                    ),
                )
            } else {
                sources.add(MediaStorePageSource(context, volume, folderPath = null))
                if (prefs.showVideos) {
                    sources.add(MediaStorePageSource(context, volume, folderPath = null, isVideo = true))
                }
            }
        }
        order(sources, sort, ascending)
    }

    /**
     * 某个目录下的全部媒体项（删除整个文件夹用，P0 补救 R-02）。
     *
     * 这里刻意一次性读全：删目录是低频重操作，先把清单定下来，再交给 [DeleteEngine]
     * 分批走系统确认框，比边删边查安全（删到一半目录没了会漏项）。
     */
    suspend fun collectFolderItems(volumeId: String, folderPath: String): List<DeleteItem> =
        withContext(Dispatchers.IO) {
            val volume = mountedVolume(volumeId) ?: return@withContext emptyList()
            if (volume.isRemovable) {
                if (!canReadAllFiles()) return@withContext emptyList()
                var rows = mediaIndexDao.rowsByFolder(volumeId, folderPath, prefs.showVideos)
                if (rows.isEmpty() && dirIndexDao.row(volumeId, folderPath) == null) {
                    // 这个目录还没进索引：只扫它自己，再读一遍
                    scanSingleFolder(volume, folderPath)
                    rows = mediaIndexDao.rowsByFolder(volumeId, folderPath, prefs.showVideos)
                }
                rows.map {
                    DeleteItem(
                        ref = it.path,
                        name = it.name,
                        volumeId = volumeId,
                        isRemovable = true,
                        isVideo = it.isVideo,
                    )
                }
            } else {
                val out = ArrayList<DeleteItem>()
                MediaStorePageSource(context, volume, folderPath)
                    .loadPage(null, Int.MAX_VALUE)
                    .mapTo(out) { DeleteItem(it.ref, it.name, it.volumeId, false, false) }
                if (prefs.showVideos) {
                    MediaStorePageSource(context, volume, folderPath, isVideo = true)
                        .loadPage(null, Int.MAX_VALUE)
                        .mapTo(out) { DeleteItem(it.ref, it.name, it.volumeId, false, true) }
                }
                out
            }
        }

    /**
     * SD3：卡上某个目录的分页源。
     *
     * 只有"这个目录确实没进过索引"（`dir_index` 里没有它的指纹行）才做一次单目录扫描：
     * 有指纹行说明它上次被扫过，查不到行就是"这个目录里没有媒体"，不该每次进目录都去 readdir。
     */
    private suspend fun cardFolderSource(volume: VolumeInfo, folderPath: String): MediaPageSource {
        if (!canReadAllFiles()) {
            Perf.mark(
                "grid.cardIndex",
                "volume" to volume.id,
                "folder" to folderPath,
                "reason" to "noAllFiles",
            )
            return EmptyPageSource
        }
        val started = Perf.nowMs()
        var scanned = false
        if (dirIndexDao.row(volume.id, folderPath) == null) {
            scanned = scanSingleFolder(volume, folderPath)
        }
        Perf.mark(
            "grid.cardIndex",
            "volume" to volume.id,
            "folder" to folderPath,
            "scanned" to scanned,
            "ms" to (Perf.nowMs() - started),
        )
        return CardIndexPageSource(
            dao = mediaIndexDao,
            volumeId = volume.id,
            folderPath = folderPath,
            includeVideos = prefs.showVideos,
        )
    }

    /**
     * SD3：单目录兜底扫描并落库。返回 true 表示这个目录的指纹/行已经写进库（哪怕是"目录是空的"）。
     *
     * 写库顺序与整卷扫描一致：先删这个目录的旧行、再插新行、最后写指纹 —— 一个事务里做完，
     * 下次增量扫描对这个目录的判定才不会被半份数据带偏。
     */
    private suspend fun scanSingleFolder(volume: VolumeInfo, folderPath: String): Boolean {
        val result = runCatching { directScanner.scanFolder(volume, folderPath) }
            .onFailure { Lg.e("SD3 scanFolder failed volume=${volume.id} path=$folderPath", it) }
            .getOrNull() ?: return false
        val dirRow = result.dirUpsert ?: return false
        if (result.aborted) return false
        db.withTransaction {
            mediaIndexDao.deleteByFolders(volume.id, listOf(folderPath))
            result.mediaUpserts.chunked(ROW_CHUNK).forEach { chunk -> mediaIndexDao.upsert(chunk) }
            dirIndexDao.upsert(listOf(dirRow))
        }
        Lg.i("SD3 indexFolder volume=${volume.id} path=$folderPath rows=${result.mediaUpserts.size}")
        return true
    }

    /**
     * 排序分流（R-04）：
     * - 默认"时间/降序"继续走流式键集分页，首屏不变慢；
     * - 其余组合（名称、大小、升序）一次性把目录读成快照再排，牺牲一次加载时间换取任意排序。
     *
     * P7 实测（15000 张"全部照片"切名称排序）整表读入 + 排序 597ms，已在 S1 验收线（<1s）内，
     * 所以**没有**改成"SQL 键集分页"：SQLite 的 COLLATE NOCASE 与内存比较器的折叠规则
     * 不可能逐字节一致，一旦不一致就是漏图/重复（红线缺陷），不值得为 0.5 秒冒这个险。
     * 这一轮只把 drain 从"每 1000 条一次游标"改成"一次查询取满"，并打点留数据。
     */
    private suspend fun order(
        sources: List<MediaPageSource>,
        sort: SortKey,
        ascending: Boolean,
    ): MediaPageSource {
        if (sort == SortKey.TIME && !ascending) return merge(sources)
        val all = drain(sources)
        return SnapshotPageSource(all, comparatorFor(sort, ascending))
    }

    private suspend fun drain(sources: List<MediaPageSource>): List<MediaItem> {
        val started = SystemClock.elapsedRealtime()
        val merged = merge(sources)
        // 一次查询取满：原来的 1000/批要来回 15 次游标，纯往返开销就有上百毫秒
        val all = merged.loadPage(null, DRAIN_CAP)
        merged.close()
        Lg.i(
            "P7Perf sortDrain ms=${SystemClock.elapsedRealtime() - started} " +
                "items=${all.size} sources=${sources.size}",
        )
        return all
    }

    private fun comparatorFor(sort: SortKey, ascending: Boolean): Comparator<MediaItem> {
        val base: Comparator<MediaItem> = when (sort) {
            SortKey.TIME -> MediaOrder.NEWEST_FIRST
            SortKey.NAME -> Comparator { a, b ->
                val byName = a.name.compareTo(b.name, ignoreCase = true)
                if (byName != 0) byName else a.ref.compareTo(b.ref)
            }
            // 张数只对文件夹有意义；网格里"按张数"落到大小上没有意义，直接按大小处理
            SortKey.SIZE, SortKey.COUNT -> Comparator { a, b -> b.sizeBytes.compareTo(a.sizeBytes) }
        }
        return if (ascending) base.reversed() else base
    }

    /** 插拔卡 / 从设置返回后调用，强制下次重新读卡 */
    fun invalidate() {
        // 卡扫描结果已经搬到 VolumeScanGate（和文件夹页共用），这里一并清掉
        scanGate.invalidate()
        Lg.i("grid card scan cache invalidated")
    }

    private fun merge(sources: List<MediaPageSource>): MediaPageSource = when (sources.size) {
        0 -> EmptyPageSource
        1 -> sources[0]
        else -> MergedPageSource(sources)
    }

    private suspend fun mountedVolume(volumeId: String): VolumeInfo? =
        enumerateVolumes().firstOrNull { it.id == volumeId }

    private fun enumerateVolumes(): List<VolumeInfo> =
        runCatching { volumeEnumerator.enumerate() }.getOrDefault(emptyList())

    private fun canReadAllFiles(): Boolean = PermissionGate.hasAllFilesAccess()

    companion object {
        /** 安全阀：任何情况下不把超过 4 万条读进内存（快速排序的整表读入用） */
        private const val DRAIN_CAP = 40_000

        /** 批量 upsert 的行数（单事务内多批） */
        private const val ROW_CHUNK = 1000
    }
}
