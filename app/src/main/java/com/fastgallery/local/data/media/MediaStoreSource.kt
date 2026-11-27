package com.fastgallery.local.data.media

import android.content.ContentUris
import android.content.Context
import android.os.Build
import android.provider.MediaStore
import com.fastgallery.local.core.log.Lg
import com.fastgallery.local.core.perf.Perf

/**
 * 内置卷与卡卷的 MediaStore 查询（§5.1 / §5.2 / §17.5）。
 *
 * 约定：
 * - 只按 RELATIVE_PATH 取目录，不用 BUCKET_ID 做条件（部分 ROM 上它不稳定）
 * - 逐卷查询：集合 URI 用 [VolumeInfo.mediaStoreVolumeName]（**小写**卷名），不能用大写的 uuid
 * - 不在这里做分页：P2 只做文件夹聚合，一次读完路径列即可（万张图是百毫秒级）
 * - P5 起图片与视频各查一次（Video 集合多取 DURATION），聚合层把两份结果合成一个目录列表
 *
 * SD2：查询扩到可移动卷，成为"卡卷快源"。
 * - 卡卷行的 `ref` 取 `DATA` 绝对路径（删除、FileProvider、查看器全按绝对路径走，一行不改），
 *   `thumbUri` 取 content URI（SD5 的系统缩略图快路径要用）
 * - `DATA` 拿不到的行跳过（Android 11+ 少数 ROM 会这样），跳过数写日志，供交接单算覆盖率
 */
class MediaStoreSource(private val context: Context) {

    fun queryImages(volume: VolumeInfo): List<MediaEntry> = query(volume, isVideo = false)

    fun queryVideos(volume: VolumeInfo): List<MediaEntry> = query(volume, isVideo = true)

    private fun query(volume: VolumeInfo, isVideo: Boolean): List<MediaEntry> {
        if (volume.mediaStoreVolumeName.isBlank()) return emptyList()
        val collection = if (isVideo) {
            MediaStore.Video.Media.getContentUri(volume.mediaStoreVolumeName)
        } else {
            MediaStore.Images.Media.getContentUri(volume.mediaStoreVolumeName)
        }
        val projection = buildList {
            add(MediaStore.MediaColumns._ID)
            add(MediaStore.MediaColumns.DISPLAY_NAME)
            add(MediaStore.MediaColumns.MIME_TYPE)
            add(MediaStore.MediaColumns.DATE_MODIFIED)
            add(MediaStore.MediaColumns.SIZE)
            add(MediaStore.MediaColumns.RELATIVE_PATH)
            // SD2：卡卷要绝对路径（ref）与 content URI（thumbUri）两手准备
            add(MediaStore.MediaColumns.DATA)
            if (isVideo) add(MediaStore.Video.VideoColumns.DURATION)
        }.toTypedArray()

        val result = ArrayList<MediaEntry>(1024)
        var skippedNoPath = 0
        var nullSize = 0
        var dataColumnIndex = -1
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
                val dataIndex = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                dataColumnIndex = dataIndex
                val durationIndex = if (isVideo) {
                    cursor.getColumnIndexOrThrow(MediaStore.Video.VideoColumns.DURATION)
                } else {
                    -1
                }
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idIndex)
                    val sizeIndexNull = cursor.isNull(sizeIndex)
                    val size = cursor.getLong(sizeIndex)
                    // 0 字节的占位文件（下载中断、拷贝中断）系统也会入库，不能计数、更不能当封面。
                    // SD2：卡卷上 adb/电脑拷进去的文件 SIZE 可能整列是 NULL（实测 4 万行全 NULL），
                    // 这时不能按"0 字节"丢掉 —— 只丢弃**明确为 0**的那些，NULL 当"未知"放行
                    if (size <= 0L && !sizeIndexNull) continue
                    if (sizeIndexNull) {
                        nullSize++
                    }
                    // RELATIVE_PATH 形如 "DCIM/Camera/"，个别 ROM 上可能为 null，按根目录处理
                    val relative = cursor.getString(pathIndex).orEmpty()
                    val folder = relative.trim('/')
                    val contentUri = ContentUris.withAppendedId(collection, id).toString()
                    val dataPath = if (dataIndex >= 0) cursor.getString(dataIndex) else null
                    // 卡卷必须拿到绝对路径才能当 ref：删除链路、FileProvider、查看器只认绝对路径
                    if (volume.isRemovable && dataPath.isNullOrBlank()) {
                        skippedNoPath++
                        continue
                    }
                    result.add(
                        MediaEntry(
                            volumeId = volume.id,
                            folderPath = folder,
                            ref = if (volume.isRemovable) dataPath!! else contentUri,
                            modified = cursor.getLong(modifiedIndex),
                            size = size,
                            mimeType = cursor.getString(mimeIndex),
                            isVideo = isVideo,
                            durationMs = if (durationIndex >= 0) cursor.getLong(durationIndex) else 0L,
                            path = dataPath,
                            thumbUri = contentUri,
                        ),
                    )
                }
            }
        } catch (t: Throwable) {
            Lg.e("MediaStore query failed volume=${volume.mediaStoreName} video=$isVideo", t)
        }
        Lg.i(
            "P2Perf mediaStore volume=${volume.id} video=$isVideo rows=${result.size} " +
                "noPath=$skippedNoPath nullSize=$nullSize api=${Build.VERSION.SDK_INT}",
        )
        // SD2：release 包也能看见"用的哪个卷名、拿到多少行、DATA 列在不在"，
        // 卡卷快源覆盖率出问题时不用再出包排查
        Perf.mark(
            "ms.query",
            "volume" to volume.id,
            "volumeName" to volume.mediaStoreVolumeName,
            "video" to isVideo,
            "rows" to result.size,
            "noPath" to skippedNoPath,
            "nullSize" to nullSize,
            "dataIdx" to dataColumnIndex,
            "uri" to collection,
            "env" to runCatching { MediaStore.getExternalVolumeNames(context) }.getOrNull(),
        )
        return result
    }
}
