package com.fastgallery.local.data.media

/**
 * 网格页直接消费的媒体项（图片 + 视频，P5 起混排）。
 *
 * sortId 只用于"同秒多张"的稳定排序与分页游标：
 * - 内置卷 = MediaStore._ID
 * - 可移动卷上的文件没有 _ID，固定 0，靠 ref 兜底
 *
 * durationMs：视频时长（毫秒），图片恒 0；卡上视频因直扫不读时长也为 0。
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
    val durationMs: Long = 0L,
) {
    /** 网格右下角角标：视频显示时长（未知时长时不标），图片显示格式（§7.4） */
    val badge: String? get() = if (isVideo) MediaBadges.durationLabel(durationMs) else MediaBadges.of(name, mimeType)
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

    /**
     * 视频时长文案（mm:ss，满 1 小时 h:mm:ss）；≤0 表示未知（卡上直扫的视频），返回 null。
     * 抽成纯函数好做单测，也免得多处重复格式化。
     */
    fun durationLabel(durationMs: Long): String? {
        if (durationMs <= 0L) return null
        val totalSeconds = durationMs / 1000L
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0L) {
            "%d:%02d:%02d".format(hours, minutes, seconds)
        } else {
            "%02d:%02d".format(minutes, seconds)
        }
    }
}
