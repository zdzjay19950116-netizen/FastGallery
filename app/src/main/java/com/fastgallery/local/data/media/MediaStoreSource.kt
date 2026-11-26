package com.fastgallery.local.data.media

import android.content.ContentUris
import android.content.Context
import android.os.Build
import android.provider.MediaStore
import com.fastgallery.local.core.log.Lg

/**
 * 内置卷的 MediaStore 查询（§5.1 / §5.2 / §17.5）。
 *
 * 约定：
 * - 只按 RELATIVE_PATH 取目录，不用 BUCKET_ID 做条件（部分 ROM 上它不稳定）
 * - 逐卷查询：getExternalVolumeNames 拿到 primary + 每张卡的 uuid
 * - 不在这里做分页：P2 只做文件夹聚合，一次读完路径列即可（万张图是百毫秒级）
 * - P5 起图片与视频各查一次（Video 集合多取 DURATION），聚合层把两份结果合成一个目录列表
 */
class MediaStoreSource(private val context: Context) {

    fun queryImages(volume: VolumeInfo): List<MediaEntry> = query(volume, isVideo = false)

    fun queryVideos(volume: VolumeInfo): List<MediaEntry> = query(volume, isVideo = true)

    private fun query(volume: VolumeInfo, isVideo: Boolean): List<MediaEntry> {
        val collection = if (isVideo) {
            MediaStore.Video.Media.getContentUri(volume.mediaStoreName)
        } else {
            MediaStore.Images.Media.getContentUri(volume.mediaStoreName)
        }
        val projection = buildList {
            add(MediaStore.MediaColumns._ID)
            add(MediaStore.MediaColumns.DISPLAY_NAME)
            add(MediaStore.MediaColumns.MIME_TYPE)
            add(MediaStore.MediaColumns.DATE_MODIFIED)
            add(MediaStore.MediaColumns.SIZE)
            add(MediaStore.MediaColumns.RELATIVE_PATH)
            if (isVideo) add(MediaStore.Video.VideoColumns.DURATION)
        }.toTypedArray()

        val result = ArrayList<MediaEntry>(1024)
        try {
            context.contentResolver.query(
                collection,
                projection,
                null,
                null,
                "${MediaStore.MediaColumns.DATE_MODIFIED} DESC",
            )?.use { cursor ->
                val idIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                val mimeIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
                val modifiedIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
                val sizeIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                val pathIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)
                val durationIndex = if (isVideo) {
                    cursor.getColumnIndexOrThrow(MediaStore.Video.VideoColumns.DURATION)
                } else {
                    -1
                }
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idIndex)
                    val size = cursor.getLong(sizeIndex)
                    // 0 字节的占位文件（下载中断、拷贝中断）系统也会入库，不能计数、更不能当封面
                    if (size <= 0L) continue
                    // RELATIVE_PATH 形如 "DCIM/Camera/"，个别 ROM 上可能为 null，按根目录处理
                    val relative = cursor.getString(pathIndex).orEmpty()
                    val folder = relative.trim('/')
                    result.add(
                        MediaEntry(
                            volumeId = volume.id,
                            folderPath = folder,
                            ref = ContentUris.withAppendedId(collection, id).toString(),
                            modified = cursor.getLong(modifiedIndex),
                            size = size,
                            mimeType = cursor.getString(mimeIndex),
                            isVideo = isVideo,
                            durationMs = if (durationIndex >= 0) cursor.getLong(durationIndex) else 0L,
                        ),
                    )
                }
            }
        } catch (t: Throwable) {
            Lg.e("MediaStore query failed volume=${volume.mediaStoreName} video=$isVideo", t)
        }
        Lg.i(
            "P2Perf mediaStore volume=${volume.id} video=$isVideo rows=${result.size} " +
                "api=${Build.VERSION.SDK_INT}",
        )
        return result
    }
}
