package com.fastgallery.local.image

/**
 * 一次缩略图请求。只带解码必需的三样东西，不带 Android 类型，方便单测与复用。
 *
 * ref 形态同 [com.fastgallery.local.data.media.MediaEntry]：
 * - content:// → 内置卷，走系统 loadThumbnail
 * - 绝对路径 → 可移动卷，走文件解码（§5.5：卡上不调 loadThumbnail）
 *
 * modified 是缓存键的一部分，必须以 MediaStore / 文件系统的修改时间为准。
 */
data class ThumbRequest(
    val ref: String,
    val modified: Long,
    val isRemovable: Boolean,
    val isVideo: Boolean = false,
)
