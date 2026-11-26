package com.fastgallery.local.image

import android.content.Context
import com.fastgallery.local.data.media.MediaItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * P0 规格表 R20 的补救（R-06）：网格角标只标"真的会动"的图。
 *
 * 为什么不能只看扩展名：静态 WebP / AVIF / HEIC 占了相册的一大半，
 * 全都打角标会让网格看起来很花（P0 对照原版时确认这是偏差）。
 *
 * 做法：只对 webp / avif / png 三种"可能是动图"的扩展名去读文件头（复用
 * [AnimatedSource.kindOf]，64KB 上限），结果按 ref 缓存在内存里；gif 天然会动，
 * 直接标，不走探测。缓存未命中时 UI 先不显示角标，探测回来再补上，不会闪。
 */
class AnimatedBadges(
    private val context: Context,
    private val source: AnimatedSource,
) {

    /** ref -> 角标；"" 表示"查过了，不是动图"；不存在 = 还没查 */
    private val cache = HashMap<String, String>(CACHE_SIZE)

    fun isCandidate(item: MediaItem): Boolean {
        if (item.isVideo) return false
        val extension = item.name.substringAfterLast('.', "").lowercase()
        return extension == "webp" || extension == "avif" || extension == "png" || extension == "apng"
    }

    /** 已经查过的结果；unknown 返回 null（调用方据此决定要不要发起探测） */
    fun cached(item: MediaItem): String? {
        val value = synchronized(cache) { cache[item.ref] } ?: return null
        return value.ifEmpty { null }
    }

    fun isKnown(item: MediaItem): Boolean = synchronized(cache) { cache.containsKey(item.ref) }

    /** 读文件头判定；必须在协程里调，内部走 IO 线程 */
    suspend fun resolve(item: MediaItem): String? = withContext(Dispatchers.IO) {
        val label = runCatching {
            when (source.kindOf(item)) {
                AnimatedSource.Kind.NONE -> ""
                AnimatedSource.Kind.APNG -> "APNG"
                AnimatedSource.Kind.GIF -> "GIF"
                AnimatedSource.Kind.WEBP -> "WEBP"
                AnimatedSource.Kind.AVIF -> "AVIF"
            }
        }.getOrDefault("")
        synchronized(cache) {
            if (cache.size >= CACHE_SIZE) cache.clear()
            cache[item.ref] = label
        }
        label.ifEmpty { null }
    }

    private companion object {
        const val CACHE_SIZE = 512
    }
}
