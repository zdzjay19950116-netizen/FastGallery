package com.fastgallery.local.data.media

import android.content.ContentUris
import android.content.Context
import android.os.Build
import android.provider.MediaStore
import com.fastgallery.local.core.log.Lg

/**
 * 内置卷的 MediaStore 查询（§5.1 / §5.2）。
 *
 * 约定：
 * - 只按 RELATIVE_PATH 取目录，不用 BUCKET_ID 做条件（部分 ROM 上它不稳定）
 * - 逐卷查询：getExternalVolumeNames 拿到 primary + 每张卡的 uuid
 * - 不在这里做分页：P2 只做文件夹聚合，一次读完图片路径列即可（万张图是百毫秒级）
 */
class MediaStoreSource(private val context: Context) {

    private val projection = arrayOf(
        MediaStore.Images.Media._ID,
        MediaStore.Images.Media.DISPLAY_NAME,
        MediaStore.Images.Media.MIME_TYPE,
        MediaStore.Images.Media.DATE_MODIFIED,
        MediaStore.Images.Media.SIZE,
        MediaStore.Images.Media.RELATIVE_PATH,
    )

    fun queryImages(volume: VolumeInfo): List<MediaEntry> {
        val collection = MediaStore.Images.Media.getContentUri(volume.mediaStoreName)
        val result = ArrayList<MediaEntry>(1024)
        try {
            context.contentResolver.query(
                collection,
                projection,
                null,
                null,
                "${MediaStore.Images.Media.DATE_MODIFIED} DESC",
            )?.use { cursor ->
                val idIndex = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val nameIndex = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                val mimeIndex = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.MIME_TYPE)
                val modifiedIndex = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_MODIFIED)
                val sizeIndex = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE)
                val pathIndex = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.RELATIVE_PATH)
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idIndex)
                    val size = cursor.getLong(sizeIndex)
                    // 0 字节的占位文件（下载中断、拷贝中断）系统也会入库，不能当图片计数、更不能当封面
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
                        ),
                    )
                }
            }
        } catch (t: Throwable) {
            Lg.e("MediaStore query failed volume=${volume.mediaStoreName}", t)
        }
        Lg.i("P2Perf mediaStore volume=${volume.id} images=${result.size} api=${Build.VERSION.SDK_INT}")
        return result
    }
}
