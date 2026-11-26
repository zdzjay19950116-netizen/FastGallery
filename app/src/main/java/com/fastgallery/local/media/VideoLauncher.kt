package com.fastgallery.local.media

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.core.content.FileProvider
import com.fastgallery.local.R
import com.fastgallery.local.core.log.Lg
import com.fastgallery.local.data.media.MediaItem
import java.io.File

/**
 * 视频外部播放（§8 / §17.5）。
 *
 * 三条硬规矩：
 * 1. 内置卷的 content:// 直通，带 FLAG_GRANT_READ_URI_PERMISSION
 * 2. 卡上的文件绝不拼 file: 形式的 URI（Android 7+ 直接抛 FileUriExposedException，国产 ROM 还会额外拦），
 *    统一走 FileProvider 换成 content:// 再授权给播放器
 * 3. 没有处理器 / chooser 拉不起来时给明确提示，不静默失败
 *
 * 返回 true 表示播放器已被拉起，调用方据此决定"回来之后要不要刷新目录"。
 */
object VideoLauncher {

    fun open(context: Context, item: MediaItem): Boolean {
        val uri = uriFor(context, item)
        if (uri == null) {
            Lg.w("video uri failed ref=${item.ref}")
            toast(context, R.string.video_no_handler)
            return false
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeOf(item))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        // <queries> 已在 Manifest 声明 video/*，这里能正确判空（不会误判"有处理器"）
        if (intent.resolveActivity(context.packageManager) == null) {
            toast(context, R.string.video_no_handler)
            return false
        }
        val chooser = Intent.createChooser(intent, context.getString(R.string.video_open_with))
        return runCatching {
            context.startActivity(chooser)
            true
        }.onFailure { t ->
            Lg.w("video open failed ref=${item.ref} ${t.message}")
            toast(context, R.string.video_no_handler)
        }.getOrDefault(false)
    }

    /** content:// 原样返回；绝对路径转 FileProvider 的 content:// */
    fun uriFor(context: Context, item: MediaItem): Uri? =
        if (item.ref.startsWith("content://")) {
            runCatching { Uri.parse(item.ref) }.getOrNull()
        } else {
            runCatching {
                FileProvider.getUriForFile(context, authorityOf(context), File(item.ref))
            }.onFailure { Lg.w("FileProvider uri failed ref=${item.ref} ${it.message}") }.getOrNull()
        }

    private fun authorityOf(context: Context): String = "${context.packageName}.video"

    /** MediaStore 的 MIME 不一定可靠（国产 ROM 常给 application/octet-stream），按扩展名兜一层 */
    private fun mimeOf(item: MediaItem): String {
        val byMime = item.mimeType
        if (byMime != null && byMime.startsWith("video/")) return byMime
        val extension = item.name.substringAfterLast('.', "").lowercase()
        return when (extension) {
            "mp4", "m4v" -> "video/mp4"
            "mov" -> "video/quicktime"
            "3gp", "3g2" -> "video/3gpp"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "avi" -> "video/x-msvideo"
            "ts", "m2ts", "mts" -> "video/mp2t"
            else -> "video/*"
        }
    }

    private fun toast(context: Context, resId: Int) {
        Toast.makeText(context, resId, Toast.LENGTH_LONG).show()
    }
}
