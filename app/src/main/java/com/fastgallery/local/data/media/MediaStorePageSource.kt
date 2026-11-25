package com.fastgallery.local.data.media

import android.content.ContentUris
import android.content.Context
import android.provider.MediaStore
import com.fastgallery.local.core.log.Lg
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 内置卷的分页查询（§5.2）：按目录条件 + `_ID` 键集分页。
 *
 * 要点：
 * - 目录条件只用 `RELATIVE_PATH`（不用 BUCKET_ID，部分 ROM 不稳定）
 * - 排序 `DATE_MODIFIED DESC, _ID DESC`，与 [MediaOrder] 完全一致
 * - 一次最多读 limit 行就停，不把整个目录搬进内存（万张图也不卡）
 */
class MediaStorePageSource(
    private val context: Context,
    private val volume: VolumeInfo,
    /** null = 该卷全部目录（"全部照片"用） */
    private val folderPath: String?,
) : MediaPageSource {

    private val collection = MediaStore.Images.Media.getContentUri(volume.mediaStoreName)

    private val projection = arrayOf(
        MediaStore.Images.Media._ID,
        MediaStore.Images.Media.DISPLAY_NAME,
        MediaStore.Images.Media.MIME_TYPE,
        MediaStore.Images.Media.DATE_MODIFIED,
        MediaStore.Images.Media.SIZE,
        MediaStore.Images.Media.RELATIVE_PATH,
    )

    override suspend fun loadPage(after: MediaCursor?, limit: Int): List<MediaItem> =
        withContext(Dispatchers.IO) {
            if (limit <= 0) return@withContext emptyList()
            val clauses = ArrayList<String>(3)
            val args = ArrayList<String>(5)
            buildFolderClause(clauses, args)
            if (after != null) {
                clauses.add(
                    "(${MediaStore.Images.Media.DATE_MODIFIED} < ? OR " +
                        "(${MediaStore.Images.Media.DATE_MODIFIED} = ? AND ${MediaStore.Images.Media._ID} < ?))",
                )
                args.add(after.modified.toString())
                args.add(after.modified.toString())
                args.add(after.sortId.toString())
            }
            val selection = if (clauses.isEmpty()) null else clauses.joinToString(" AND ")
            val sortOrder = "${MediaStore.Images.Media.DATE_MODIFIED} DESC, ${MediaStore.Images.Media._ID} DESC"
            val result = ArrayList<MediaItem>(limit)
            try {
                context.contentResolver.query(
                    collection,
                    projection,
                    selection,
                    if (args.isEmpty()) null else args.toTypedArray(),
                    sortOrder,
                )?.use { cursor ->
                    val idIndex = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                    val nameIndex = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                    val mimeIndex = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.MIME_TYPE)
                    val modifiedIndex = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_MODIFIED)
                    val sizeIndex = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE)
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
                            ),
                        )
                    }
                }
            } catch (t: Throwable) {
                Lg.e("grid query failed volume=${volume.mediaStoreName} folder=$folderPath", t)
            }
            result
        }

    private fun buildFolderClause(clauses: MutableList<String>, args: MutableList<String>) {
        val folder = folderPath ?: return
        if (folder.isEmpty()) {
            // 根目录：RELATIVE_PATH 可能是 null / "" / "/" 三种形态
            clauses.add(
                "(${MediaStore.Images.Media.RELATIVE_PATH} IS NULL OR " +
                    "${MediaStore.Images.Media.RELATIVE_PATH} = '' OR " +
                    "${MediaStore.Images.Media.RELATIVE_PATH} = '/')",
            )
        } else {
            clauses.add("${MediaStore.Images.Media.RELATIVE_PATH} = ?")
            args.add("$folder/")
        }
    }
}
