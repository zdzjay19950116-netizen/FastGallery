package com.fastgallery.local.data.repo

import android.content.Context
import android.os.SystemClock
import com.fastgallery.local.core.log.Lg
import com.fastgallery.local.core.perf.Perf
import com.fastgallery.local.core.permission.PermissionGate
import com.fastgallery.local.data.media.DirectScanner
import com.fastgallery.local.data.media.EmptyPageSource
import com.fastgallery.local.data.media.FilePageSource
import com.fastgallery.local.data.media.MediaEntry
import com.fastgallery.local.data.media.MediaItem
import com.fastgallery.local.data.media.MediaOrder
import com.fastgallery.local.data.media.MediaPageSource
import com.fastgallery.local.data.media.MediaStorePageSource
import com.fastgallery.local.data.media.MergedPageSource
import com.fastgallery.local.data.media.ScanMode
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
 * 数据源的选择与 P2 索引口径一致（§3.1 / §5.5）：
 * - 内置卷 → MediaStore 键集分页（快、有系统索引）；§17.5 起图片与视频各一条源再归并
 * - 可移动卷 → DirectScanner 直扫结果（卡上的文件系统经常压根没被入库）
 *
 * 视频是否混排由 [ViewPrefs.showVideos] 决定（P5 的"设置可关"）：关掉时视频不只是不显示，
 * 而是根本不建那条源，万张视频的机器上也不多花一次游标查询。
 *
 * 卡上的直扫结果在 [VolumeScanGate] 里留 [CARD_SCAN_TTL_MS]，且和文件夹页共用同一把锁。
 */
class GridRepository(
    private val context: Context,
    private val volumeEnumerator: VolumeEnumerator,
    private val directScanner: DirectScanner,
    private val scanGate: VolumeScanGate,
    private val prefs: ViewPrefs,
    private val sortPrefs: SortPrefs,
) {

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
            val items = cardItems(volume)
                .filter { FolderAggregator.normalizePath(it.folderPath) == folderPath }
                .filter { prefs.showVideos || !it.isVideo }
                .map { it.toMediaItem(removable = true) }
            sources.add(FilePageSource(items))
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
                val items = cardItems(volume)
                    .filter { prefs.showVideos || !it.isVideo }
                    .map { it.toMediaItem(removable = true) }
                if (items.isNotEmpty()) sources.add(FilePageSource(items))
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
                cardItems(volume)
                    .filter { FolderAggregator.normalizePath(it.folderPath) == folderPath }
                    .filter { prefs.showVideos || !it.isVideo }
                    .map {
                        DeleteItem(
                            ref = it.ref,
                            name = it.ref.substringAfterLast('/'),
                            volumeId = it.volumeId,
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
        // SD2：卡扫描结果已经搬到 VolumeScanGate（和文件夹页共用），这里一并清掉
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

    /**
     * 卡上的直扫结果（带 TTL）。
     *
     * SD2 起不再自己存一份 [cardScans]：结果放进 [VolumeScanGate]，与文件夹页共用 ——
     * 同一张卡同一时刻只有一次扫（SD1 实测并发会把 18.7s 放大到 103–135s），
     * 刚扫完 60 秒内进目录直接复用，不再各自扫一趟。
     * 没有全盘权限时返回空表，由 UI 的空态/说明条引导去授权。
     */
    private suspend fun cardItems(volume: VolumeInfo): List<MediaEntry> {
        if (!canReadAllFiles()) {
            Perf.mark(
                "grid.cardScan",
                "volume" to volume.id,
                "hit" to false,
                "items" to 0,
                "reason" to "noAllFiles",
            )
            return emptyList()
        }
        scanGate.cachedWithin(volume.id, CARD_SCAN_TTL_MS)?.let { cached ->
            // SD1：命中说明这次进目录没扫盘，和"冷进目录"分开记
            Perf.mark("grid.cardScan", "volume" to volume.id, "hit" to true, "items" to cached.size)
            return cached
        }
        val started = Perf.nowMs()
        val entries = runCatching {
            scanGate.scan(volume.id, reuseTtlMs = CARD_SCAN_TTL_MS) {
                // SD4：索引写入只发生在文件夹页的刷新里（SD3 才换成键集分页），
                // 所以网格页这一路不读索引、走一次完整扫描，结果仍由闸门按 60s 复用
                directScanner.scan(volume, mode = ScanMode.FULL).entries
            }
        }.getOrDefault(emptyList())
        Lg.i("P3Perf grid cardScan volume=${volume.id} items=${entries.size}")
        Perf.mark(
            "grid.cardScan",
            "volume" to volume.id,
            "hit" to false,
            "ms" to (Perf.nowMs() - started),
            "items" to entries.size,
        )
        return entries
    }

    private fun canReadAllFiles(): Boolean = PermissionGate.hasAllFilesAccess()

    private fun MediaEntry.toMediaItem(removable: Boolean): MediaItem = MediaItem(
        ref = ref,
        name = ref.substringAfterLast('/'),
        modified = modified,
        sizeBytes = size,
        volumeId = volumeId,
        isRemovable = removable,
        sortId = 0L,
        mimeType = mimeType,
        isVideo = isVideo,
        durationMs = durationMs,
        // SD2：卡卷 MediaStore 行的 content URI，SD5 的系统缩略图快路径要用
        thumbUri = thumbUri,
    )

    companion object {
        private const val CARD_SCAN_TTL_MS = 60_000L

        /** 安全阀：任何情况下不把超过 4 万条读进内存（快速排序的整表读入用） */
        private const val DRAIN_CAP = 40_000
    }
}
