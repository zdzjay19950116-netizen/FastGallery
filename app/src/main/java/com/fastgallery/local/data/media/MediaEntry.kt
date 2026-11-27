package com.fastgallery.local.data.media

/**
 * 索引层用的最小媒体项。刻意不出现 Uri / File 这类 Android 类型，方便纯 JVM 单测。
 *
 * ref 两种形态：
 * - "content://media/xxx/images/media/123"  内置卷，走 loadThumbnail 取封面
 * - "/storage/1234-ABCD/DCIM/Camera/a.jpg"  可移动卷，走文件解码取封面（卡上不调 loadThumbnail，见 §5.5）
 *
 * modified 统一用"秒"，与 MediaStore.DATE_MODIFIED 对齐；文件直扫时 lastModified()/1000。
 *
 * durationMs：视频时长（毫秒），图片恒为 0。P5 只在内置卷填它——卡上直扫时逐个文件开
 * MediaMetadataRetriever 会把扫卡拖慢几倍（§5.5 的 0.3–0.6s 预算就没了），卡上视频不填。
 *
 * SD2 新增两个可空字段（都有默认值，老的构造点不用改）：
 * - [path]：文件的绝对路径。卡卷 MediaStore 行的 `ref` 是 DATA 绝对路径，直扫行本来也是；
 *   双源合并时用它做小写全路径去重键（`ref` 在内置卷上是 content URI，不能当键）。
 * - [thumbUri]：卡卷 MediaStore 行对应的 content URI，SD5 的 `loadThumbnail` 快路径要用它。
 */
data class MediaEntry(
    val volumeId: String,
    val folderPath: String,
    val ref: String,
    val modified: Long,
    val size: Long,
    val mimeType: String?,
    val isVideo: Boolean = false,
    val durationMs: Long = 0L,
    val path: String? = null,
    val thumbUri: String? = null,
)
