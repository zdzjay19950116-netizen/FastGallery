package com.fastgallery.local.data.media

import android.content.ContentUris
import android.content.Context
import android.provider.MediaStore
import com.fastgallery.local.core.log.Lg
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 列表预分配容量。
 *
 * `limit` 的语义是"最多读多少行"，不等于"一开始就占多少格"。R1 的闪退就是把它直接传给了
 * `ArrayList(capacity)`：删整个文件夹时传的是 Int.MAX_VALUE，于是先去申请 2147483647 个引用
 * （约 8GB），在 256MB 堆上限的手机上当场 OOM。所以预分配单独设上限，真正装多少条不受影响。
 */
internal fun preallocCapacity(limit: Int): Int = limit.coerceIn(0, PREALLOC_CAP)

/** 预分配上限：一页远用不到这么多，只是避免小页反复扩容 */
private const val PREALLOC_CAP = 1024

/**
 * 内置卷的分页查询（§5.2）：按目录条件 + `_ID` 键集分页。
 *
 * 要点：
 * - 目录条件只用 `RELATIVE_PATH`（不用 BUCKET_ID，部分 ROM 不稳定）
 * - 排序 `DATE_MODIFIED DESC, _ID DESC`，与 [MediaOrder] 完全一致
 * - 一次最多读 limit 行就停，不把整个目录搬进内存（万张图也不卡）
 * - P5 起同一套实现服务图片与视频两条源（[isVideo]），视频多读 DURATION 用于角标
 */
class MediaStorePageSource(
    private val context: Context,
    private val volume: VolumeInfo,
    /** null = 该卷全部目录（"全部照片"用） */
    private val folderPath: String?,
    private val isVideo: Boolean = false,
) : MediaPageSource {

    private val collection = if (isVideo) {
        MediaStore.Video.Media.getContentUri(volume.mediaStoreName)
    } else {
        MediaStore.Images.Media.getContentUri(volume.mediaStoreName)
    }

    private val projection = buildList {
        add(MediaStore.MediaColumns._ID)
        add(MediaStore.MediaColumns.DISPLAY_NAME)
        add(MediaStore.MediaColumns.MIME_TYPE)
        add(MediaStore.MediaColumns.DATE_MODIFIED)
        add(MediaStore.MediaColumns.SIZE)
        add(MediaStore.MediaColumns.RELATIVE_PATH)
        if (isVideo) add(MediaStore.Video.VideoColumns.DURATION)
    }.toTypedArray()

    override suspend fun loadPage(after: MediaCursor?, limit: Int): List<MediaItem> =
        withContext(Dispatchers.IO) {
            if (limit <= 0) return@withContext emptyList()
            val clauses = ArrayList<String>(3)
            val args = ArrayList<String>(5)
            buildFolderClause(clauses, args)
            if (after != null) {
                clauses.add(
                    "(${MediaStore.MediaColumns.DATE_MODIFIED} < ? OR " +
                        "(${MediaStore.MediaColumns.DATE_MODIFIED} = ? AND " +
                        "${MediaStore.MediaColumns._ID} < ?))",
                )
                args.add(after.modified.toString())
                args.add(after.modified.toString())
                args.add(after.sortId.toString())
            }
            val selection = if (clauses.isEmpty()) null else clauses.joinToString(" AND ")
            val sortOrder = "${MediaStore.MediaColumns.DATE_MODIFIED} DESC, ${MediaStore.MediaColumns._ID} DESC"
            val result = ArrayList<MediaItem>(preallocCapacity(limit))
            try {
                context.contentResolver.query(
                    collection,
                    projection,
                    selection,
                    if (args.isEmpty()) null else args.toTypedArray(),
                    sortOrder,
                )?.use { cursor ->
                    val idIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                    val nameIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                    val mimeIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
                    val modifiedIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
                    val sizeIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                    val durationIndex = if (isVideo) {
                        cursor.getColumnIndexOrThrow(MediaStore.Video.VideoColumns.DURATION)
                    } else {
                        -1
                    }
                    while (cursor.moveToNext() && result.size < limit) {
                        val size = cursor.getLong(sizeIndex)
                        // 0 字节占位（下载/拷贝中断）不参与展示，与 P2 的聚合口径一致
                        if (size <= 0L) continue
                        val id = cursor.getLong(idIndex)
                        result.add(
                            MediaItem(
                                ref = ContentUris.withAppendedId(collection, id).toString(),
                                name = cursor.getString(nameIndex) ?: id.toString(),
                                modified = cursor.getLong(modifiedIndex),
                                sizeBytes = size,
                                volumeId = volume.id,
                                isRemovable = false,
                                sortId = id,
                                mimeType = cursor.getString(mimeIndex),
                                isVideo = isVideo,
                                durationMs = if (durationIndex >= 0) cursor.getLong(durationIndex) else 0L,
                            ),
                        )
                    }
                }
            } catch (t: Throwable) {
                Lg.e(
                    "grid query failed volume=${volume.mediaStoreName} folder=$folderPath video=$isVideo",
                    t,
                )
            }
            result
        }

    private fun buildFolderClause(clauses: MutableList<String>, args: MutableList<String>) {
        val folder = folderPath ?: return
        if (folder.isEmpty()) {
            // 根目录：RELATIVE_PATH 可能是 null / "" / "/" 三种形态
            clauses.add(
                "(${MediaStore.MediaColumns.RELATIVE_PATH} IS NULL OR " +
                    "${MediaStore.MediaColumns.RELATIVE_PATH} = '' OR " +
                    "${MediaStore.MediaColumns.RELATIVE_PATH} = '/')",
            )
        } else {
            clauses.add("${MediaStore.MediaColumns.RELATIVE_PATH} = ?")
            args.add("$folder/")
        }
    }
}
