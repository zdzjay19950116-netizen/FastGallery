package com.fastgallery.local.data.repo

import android.content.Context
import com.fastgallery.local.core.log.Lg
import com.fastgallery.local.core.permission.PermissionGate
import com.fastgallery.local.data.media.DirectScanner
import com.fastgallery.local.data.media.EmptyPageSource
import com.fastgallery.local.data.media.FilePageSource
import com.fastgallery.local.data.media.MediaEntry
import com.fastgallery.local.data.media.MediaItem
import com.fastgallery.local.data.media.MediaPageSource
import com.fastgallery.local.data.media.MediaStorePageSource
import com.fastgallery.local.data.media.MergedPageSource
import com.fastgallery.local.data.media.VolumeEnumerator
import com.fastgallery.local.data.media.VolumeInfo
import com.fastgallery.local.data.prefs.ViewPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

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
 * 卡上的直扫结果在内存里放 [CARD_SCAN_TTL_MS]，避免翻页/进出目录时反复扫卡。
 */
class GridRepository(
    private val context: Context,
    private val volumeEnumerator: VolumeEnumerator,
    private val directScanner: DirectScanner,
    private val prefs: ViewPrefs,
) {

    private data class CardScan(val entries: List<MediaEntry>, val at: Long)

    private val cardScans = ConcurrentHashMap<String, CardScan>()

    /** 打开某个文件夹（volumeId + 相对路径）；目录已不存在时返回空源，由 UI 显示空态 */
    suspend fun folderSource(volumeId: String, folderPath: String): MediaPageSource =
        withContext(Dispatchers.IO) {
            val volume = mountedVolume(volumeId) ?: return@withContext EmptyPageSource
            if (!volume.isRemovable) {
                val sources = ArrayList<MediaPageSource>(2)
                sources.add(MediaStorePageSource(context, volume, folderPath))
                if (prefs.showVideos) {
                    sources.add(MediaStorePageSource(context, volume, folderPath, isVideo = true))
                }
                merge(sources)
            } else {
                val items = cardItems(volume)
                    .filter { FolderAggregator.normalizePath(it.folderPath) == folderPath }
                    .filter { prefs.showVideos || !it.isVideo }
                    .map { it.toMediaItem(removable = true) }
                FilePageSource(items)
            }
        }

    /** "全部照片"：内置卷全部图片（+视频）+ 每张卡上的全部，按时间合并 */
    suspend fun allPhotosSource(): MediaPageSource = withContext(Dispatchers.IO) {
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
        merge(sources)
    }

    /** 插拔卡 / 从设置返回后调用，强制下次重新读卡 */
    fun invalidate() {
        cardScans.clear()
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

    /** 卡上的直扫结果（带 TTL）。没有全盘权限时返回空表，由 UI 的空态/说明条引导去授权 */
    private fun cardItems(volume: VolumeInfo): List<MediaEntry> {
        val cached = cardScans[volume.id]
        val now = System.currentTimeMillis()
        if (cached != null && now - cached.at < CARD_SCAN_TTL_MS) return cached.entries
        if (!canReadAllFiles()) return emptyList()
        val entries = runCatching { directScanner.scan(volume) }.getOrDefault(emptyList())
        cardScans[volume.id] = CardScan(entries, now)
        Lg.i("P3Perf grid cardScan volume=${volume.id} items=${entries.size}")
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
    )

    companion object {
        private const val CARD_SCAN_TTL_MS = 60_000L
    }
}
