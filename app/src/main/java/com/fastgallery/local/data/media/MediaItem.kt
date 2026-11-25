package com.fastgallery.local.data.media

/**
 * 网格页直接消费的媒体项（图片；视频 P5 再进来）。
 *
 * sortId 只用于"同秒多张图"的稳定排序与分页游标：
 * - 内置卷 = MediaStore._ID
 * - 可移动卷上的文件没有 _ID，固定 0，靠 ref 兜底
 */
data class MediaItem(
    val ref: String,
    val name: String,
    val modified: Long,
    val sizeBytes: Long,
    val volumeId: String,
    val isRemovable: Boolean,
    val sortId: Long = 0L,
    val mimeType: String? = null,
    val isVideo: Boolean = false,
) {
    /** 网格右上角的格式角标（§7.4：只显示首帧 + 角标） */
    val badge: String? get() = MediaBadges.of(name, mimeType)
}

/**
 * 角标判定。只看扩展名 + MIME，不去嗅探文件头：
 * 网格滚动时每项都读 16 字节会让万张图变成万次 IO，得不偿失。
 * APNG 与普通 PNG 无法只靠名字区分，因此不标（宁可少标，不要错标）。
 */
object MediaBadges {

    fun of(name: String, mimeType: String?): String? {
        val extension = name.substringAfterLast('.', "").lowercase()
        return when {
            extension == "gif" -> "GIF"
            extension == "webp" -> "WEBP"
            extension == "avif" -> "AVIF"
            extension == "heic" || extension == "heif" -> "HEIC"
            mimeType == "image/gif" -> "GIF"
            mimeType == "image/webp" -> "WEBP"
            mimeType == "image/avif" -> "AVIF"
            else -> null
        }
    }
}
