package com.fastgallery.local.delete

import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import com.fastgallery.local.core.log.Lg
import com.fastgallery.local.data.media.VolumeEnumerator
import java.io.File

/**
 * `content://` → 绝对路径。
 *
 * 为什么要这个：回收站靠 rename 做到"瞬间移动"，rename 必须拿到真实文件。
 * 拿不到时的两条退路（顺序写死，别自由发挥）：
 * 1. `DATA` 列（已有全盘权限时可读，虽然被标记 deprecated，实际仍由 MediaProvider 填值）
 * 2. `RELATIVE_PATH` + `DISPLAY_NAME` + 卷根目录拼出来
 * 3. 都失败 → 返回 null，[TrashStore] 退回"流拷贝"
 */
object MediaPaths {

    fun absolutePath(context: Context, ref: String): File? {
        if (ref.isBlank()) return null
        if (!ref.startsWith("content://")) return File(ref)
        val uri = Uri.parse(ref)
        readData(context, uri)?.let { path ->
            val file = File(path)
            if (file.isFile) return file
        }
        return reconstruct(context, uri)
    }

    @Suppress("DEPRECATION")
    private fun readData(context: Context, uri: Uri): String? {
        var path: String? = null
        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.DATA),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) path = cursor.getString(0)
            }
        }.onFailure { Lg.w("MediaPaths DATA failed ref=$uri ${it.message}") }
        return path?.takeIf { it.isNotBlank() }
    }

    /** DATA 为空的 ROM：按 RELATIVE_PATH + DISPLAY_NAME 拼回卷内路径 */
    private fun reconstruct(context: Context, uri: Uri): File? {
        var relative: String? = null
        var name: String? = null
        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    relative = cursor.getString(0)
                    name = cursor.getString(1)
                }
            }
        }
        val displayName = name?.takeIf { it.isNotBlank() } ?: return null
        val volumeName = uri.pathSegments.firstOrNull().orEmpty()
        val volumes = runCatching { VolumeEnumerator(context).enumerate() }.getOrDefault(emptyList())
        val volume = volumes.firstOrNull { it.mediaStoreName.equals(volumeName, ignoreCase = true) }
            ?: volumes.firstOrNull { !it.isRemovable }
            ?: return null
        val folder = relative.orEmpty().trim('/')
        val candidate = if (folder.isEmpty()) {
            File(volume.rootPath, displayName)
        } else {
            File(File(volume.rootPath, folder), displayName)
        }
        return candidate.takeIf { it.isFile }
    }
}
