package com.fastgallery.local.data.media

/**
 * 索引层用的最小媒体项。刻意不出现 Uri / File 这类 Android 类型，方便纯 JVM 单测。
 *
 * ref 两种形态：
 * - "content://media/xxx/images/media/123"  内置卷，走 loadThumbnail 取封面
 * - "/storage/1234-ABCD/DCIM/Camera/a.jpg"  可移动卷，走文件解码取封面（卡上不调 loadThumbnail，见 §5.5）
 *
 * modified 统一用"秒"，与 MediaStore.DATE_MODIFIED 对齐；文件直扫时 lastModified()/1000。
 */
data class MediaEntry(
    val volumeId: String,
    val folderPath: String,
    val ref: String,
    val modified: Long,
    val size: Long,
    val mimeType: String?,
    val isVideo: Boolean = false,
)
