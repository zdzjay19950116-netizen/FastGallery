package com.fastgallery.local.image

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.LruCache
import coil3.SingletonImageLoader
import coil3.asDrawable
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.size.Precision
import coil3.toBitmap
import com.fastgallery.local.core.log.Lg
import com.fastgallery.local.data.media.MediaItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max

/**
 * 查看器的看图解码（§6.2 / §7.2 / §7.3）。
 *
 * 跟网格缩略图是两套东西，别混：
 * - 网格走 [ThumbnailLoader]（尺寸=列宽、L2 磁盘缓存、并发 4/2）；
 * - 查看器走这里：**大图、按屏幕尺寸降采样、内存 LRU 只留 4 张（当前 + 前后各 1）**，
 *   Coil 的 memory/disk cache 全部关掉——那两层是"原始流缓存"，对几十 MB 的原图没意义，反而吃内存。
 *
 * 格式统一交给 P1 验证过的全局 `ImageLoader`（`SingletonImageLoader`），
 * 解码顺序就是 `AnimatedAvifDecoder → HeifDecoder → GifDecoder → AnimatedImageDecoder → 系统`，
 * 所以 AVIF/HEIC 在 Android 12–16 上行为一致，不靠系统碰运气。
 *
 * 大图保护（§7.3）：
 * 1. 先读 bounds（BitmapFactory；AVIF/HEIC 用 [IsoBmff] 解析 `ispe`）；
 * 2. [ViewerDecodePlan] 算出目标尺寸，永远不按原图解；
 * 3. 单独 catch `OutOfMemoryError`，每次减半重试，最多 3 次。
 */
class ViewerImageLoader(context: Context) {

    private val appContext = context.applicationContext
    private val resolver = appContext.contentResolver
    private val imageLoader = SingletonImageLoader.get(appContext)
    private val screenWidth = appContext.resources.displayMetrics.widthPixels
    private val screenHeight = appContext.resources.displayMetrics.heightPixels

    private val memory = object : LruCache<String, Bitmap>(MEMORY_BUDGET_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = ConcurrentHashMap<String, Deferred<Bitmap?>>()

    private val hits = AtomicInteger()
    private val misses = AtomicInteger()

    /** 当前页与相邻页的解码目标长边（APNG 降采样也用它） */
    fun targetLongSide(scaleFactor: Float): Int {
        val factor = if (scaleFactor > 0f) scaleFactor else 1f
        val box = (max(screenWidth, screenHeight) * factor).toInt()
        // APNG 是一帧一个整屏位图，长边压到像素预算对应的 2828，别让它比静图还吃内存
        return box.coerceAtMost(APNG_MAX_EDGE)
    }

    /**
     * 静图解码。返回 null 表示解不出来（调用方给"该格式无法解码"占位，**不许崩**）。
     */
    suspend fun loadStatic(item: MediaItem, scaleFactor: Float): Bitmap? {
        val key = cacheKey(item, scaleFactor)
        memory.get(key)?.let {
            hits.incrementAndGet()
            return it
        }
        val work = inFlight[key] ?: synchronized(inFlight) {
            inFlight[key] ?: scope.async { decodeWithRetry(item, scaleFactor, key) }
                .also { inFlight[key] = it }
        }
        return try {
            val bitmap = work.await()
            if (bitmap != null && memory.get(key) == null) memory.put(key, bitmap)
            bitmap
        } finally {
            inFlight.remove(key)
        }
    }

    /**
     * 动图（非 APNG）的 Drawable：GIF / 动图 WebP / 动图 AVIF。
     * 拿回来不是 `Animatable` 说明解码器没认出来，返回 null 让调用方退回静图。
     */
    suspend fun loadAnimatedDrawable(item: MediaItem, scaleFactor: Float): Drawable? =
        withContext(Dispatchers.IO) {
            val target = planTarget(item, scaleFactor)
            val result = runCatching { imageLoader.execute(request(item, target)) }.getOrNull()
            val drawable = (result as? SuccessResult)?.image?.asDrawable(appContext.resources)
            if (drawable is Animatable) drawable else null
        }

    /** 预取相邻页：只填缓存，不关心结果。动图跳过（它要的是 Drawable，不是 Bitmap） */
    fun preload(items: List<MediaItem>, scaleFactor: Float) {
        for (item in items) {
            if (item.name.substringAfterLast('.', "").lowercase() in ANIMATED_EXTENSIONS) continue
            val key = cacheKey(item, scaleFactor)
            if (memory.get(key) != null || inFlight.containsKey(key)) continue
            scope.launch { runCatching { loadStatic(item, scaleFactor) } }
        }
    }

    fun clear() {
        memory.evictAll()
    }

    fun statsLine(): String =
        "P4Perf viewerImage mem=${hits.get()} miss=${misses.get()} " +
            "mb=${memory.size() / 1024 / 1024}/${memory.maxSize() / 1024 / 1024}"

    // ------------------------------------------------------------------ 解码

    private suspend fun decodeWithRetry(item: MediaItem, scaleFactor: Float, key: String): Bitmap? {
        var target = planTarget(item, scaleFactor)
        while (true) {
            val started = SystemClock.elapsedRealtime()
            try {
                val bitmap = decodeOnce(item, target)
                if (bitmap == null) {
                    Lg.w("viewer decode null ref=${item.ref}")
                    return null
                }
                val cost = SystemClock.elapsedRealtime() - started
                if (cost >= SLOW_DECODE_MS) {
                    Lg.i(
                        "P4Perf viewerDecodeSlow ms=$cost ref=${item.ref} " +
                            "${target.width}x${target.height} guarded=${target.guarded}",
                    )
                }
                misses.incrementAndGet()
                return bitmap
            } catch (oom: OutOfMemoryError) {
                // 必须是 OutcomeMemoryError，不是 Exception —— 单独 catch（§9.2 / §7.3）
                val next = target.downscaled()
                Lg.e(
                    "viewer OOM ref=${item.ref} ${target.width}x${target.height} " +
                        "attempt=${target.attempt} next=${next?.width}x${next?.height}",
                )
                if (next == null) return null
                target = next
            } catch (t: Throwable) {
                Lg.w("viewer decode failed ref=${item.ref} ${t.javaClass.simpleName}: ${t.message}")
                return null
            }
        }
    }

    private suspend fun decodeOnce(item: MediaItem, target: ViewerDecodePlan.Target): Bitmap? {
        val result = imageLoader.execute(request(item, target))
        return (result as? SuccessResult)?.image?.toBitmap()
    }

    private fun request(item: MediaItem, target: ViewerDecodePlan.Target): ImageRequest {
        val data: Any = if (item.ref.startsWith("content://")) Uri.parse(item.ref) else File(item.ref)
        return ImageRequest.Builder(appContext)
            .data(data)
            .size(target.width, target.height)
            .precision(Precision.INEXACT)
            .memoryCachePolicy(CachePolicy.DISABLED)
            .diskCachePolicy(CachePolicy.DISABLED)
            .networkCachePolicy(CachePolicy.DISABLED)
            .allowHardware(false)
            .build()
    }

    private fun planTarget(item: MediaItem, scaleFactor: Float): ViewerDecodePlan.Target {
        val bounds = readBounds(item)
        val target = ViewerDecodePlan.plan(
            sourceWidth = bounds?.first ?: 0,
            sourceHeight = bounds?.second ?: 0,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            scaleFactor = scaleFactor,
        )
        if (target.guarded) {
            Lg.i(
                "P4Perf hugeImage ref=${item.ref} src=${bounds?.first}x${bounds?.second} " +
                    "-> ${target.width}x${target.height}",
            )
        }
        return target
    }

    /** 读源图尺寸。BitmapFactory 读不出的 AVIF/HEIC 再走 ISOBMFF 的 ispe */
    private fun readBounds(item: MediaItem): Pair<Int, Int>? {
        readBitmapFactoryBounds(item)?.let { return it }
        val head = readMediaHead(appContext, item, HEAD_BYTES) ?: return null
        return IsoBmff.findImageSize(head)
    }

    private fun readBitmapFactoryBounds(item: MediaItem): Pair<Int, Int>? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        return runCatching {
            if (item.ref.startsWith("content://")) {
                openDescriptor(item.ref)?.use { pfd ->
                    BitmapFactory.decodeFileDescriptor(pfd.fileDescriptor, null, options)
                }
            } else {
                BitmapFactory.decodeFile(item.ref, options)
            }
            if (options.outWidth > 0 && options.outHeight > 0) {
                options.outWidth to options.outHeight
            } else {
                null
            }
        }.getOrNull()
    }

    private fun openDescriptor(ref: String): ParcelFileDescriptor? =
        runCatching { resolver.openFileDescriptor(Uri.parse(ref), "r") }.getOrNull()

    // ------------------------------------------------------------------ 工具

    private fun cacheKey(item: MediaItem, scaleFactor: Float): String =
        "${item.ref}|$scaleFactor|${item.modified}"

    companion object {
        /**
         * 查看器内存上限：当前页（屏幕×2，≤8MP≈32MB）+ 前后各 1 张（屏幕×1，各约 6MB）。
         * 进场时网格缩略图的 L1 已让位，所以 48MB 是安全的。
         */
        private const val MEMORY_BUDGET_BYTES = 48 * 1024 * 1024
        private const val HEAD_BYTES = 128 * 1024
        private const val SLOW_DECODE_MS = 40L
        private const val APNG_MAX_EDGE = 2828

        private val ANIMATED_EXTENSIONS = setOf("gif", "webp", "avif", "apng")
    }
}
