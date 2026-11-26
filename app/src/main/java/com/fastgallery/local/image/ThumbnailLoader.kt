package com.fastgallery.local.image

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.SystemClock
import android.util.LruCache
import android.util.Size
import com.fastgallery.local.core.log.Lg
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

/**
 * 网格缩略图的三级缓存（§6.1）：
 *
 * - L1 内存：LRU，键 `ref:w×h:modified`
 * - L2 磁盘：见 [ThumbDiskCache]（自建、300MB、LRU）
 * - L3 系统/原图：内置卷 `loadThumbnail`，可移动卷 `ImageDecoder` → `BitmapFactory` 降采样
 *
 * 并发：内置卷 4、可移动卷 2（§6.1：FAT32 小卡随机读差，并发高了互相抢 IO）。
 * 同一张图并发请求会合并成一次解码（in-flight 去重），避免预取和绑定重复解码。
 *
 * 解码尺寸永远等于网格列宽（由调用方按 cellPx 传入），绝不按原图尺寸解。
 */
class ThumbnailLoader(
    context: Context,
    private val disk: ThumbDiskCache = ThumbDiskCache(File(context.cacheDir, DIR_NAME)),
) {

    private val appContext = context.applicationContext
    private val resolver = appContext.contentResolver

    private val memory = object : LruCache<String, Bitmap>(memoryBudgetKb()) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = ConcurrentHashMap<String, Deferred<Bitmap?>>()

    /** 内置卷/卡上分开限流，避免一张慢卡拖住整屏 */
    private val primaryDispatcher = Dispatchers.IO.limitedParallelism(PRIMARY_PARALLELISM)
    private val removableDispatcher = Dispatchers.IO.limitedParallelism(REMOVABLE_PARALLELISM)

    private val memoryHits = AtomicInteger()
    private val diskHits = AtomicInteger()
    private val misses = AtomicInteger()

    suspend fun load(request: ThumbRequest, targetPx: Int): Bitmap? {
        if (targetPx <= 0 || request.ref.isBlank()) return null
        val memoryKey = ThumbKeys.memoryKey(request.ref, targetPx, request.modified)
        memory.get(memoryKey)?.let {
            memoryHits.incrementAndGet()
            return it
        }
        val work = inFlight[memoryKey] ?: synchronized(inFlight) {
            inFlight[memoryKey] ?: scope.async { decodeAndCache(request, targetPx, memoryKey) }
                .also { inFlight[memoryKey] = it }
        }
        val bitmap = work.await()
        if (bitmap != null && memory.get(memoryKey) == null) memory.put(memoryKey, bitmap)
        return bitmap
    }

    /** 预取：只往缓存里填，不关心结果。前后各一屏用这个。 */
    fun prefetch(requests: List<ThumbRequest>, targetPx: Int) {
        if (requests.isEmpty() || targetPx <= 0) return
        for (request in requests) {
            if (request.ref.isBlank()) continue
            val memoryKey = ThumbKeys.memoryKey(request.ref, targetPx, request.modified)
            if (memory.get(memoryKey) != null) continue
            if (inFlight.containsKey(memoryKey)) continue
            scope.launch { runCatching { load(request, targetPx) } }
        }
    }

    fun clearMemory() {
        memory.evictAll()
    }

    fun clearAll() {
        memory.evictAll()
        disk.clear()
    }

    /** 命中率打点，验收时写进 docs */
    fun statsLine(): String =
        "P3Perf thumbStats mem=${memoryHits.get()} disk=${diskHits.get()} miss=${misses.get()} " +
            "l2Mb=${disk.sizeBytes() / 1024 / 1024}"

    private suspend fun decodeAndCache(
        request: ThumbRequest,
        targetPx: Int,
        memoryKey: String,
    ): Bitmap? {
        val started = SystemClock.elapsedRealtime()
        val diskName = ThumbKeys.diskName(request.ref, targetPx, request.modified)
        disk.read(diskName)?.let {
            diskHits.incrementAndGet()
            return it
        }
        misses.incrementAndGet()
        val bitmap = withContext(if (request.isRemovable) removableDispatcher else primaryDispatcher) {
            runCatching { decodeSource(request, targetPx) }.onFailure { t ->
                Lg.w("thumb decode failed ref=${request.ref} ${t.message}")
            }.getOrNull()
        }
        if (bitmap != null) {
            disk.write(diskName, bitmap)
            val cost = SystemClock.elapsedRealtime() - started
            if (cost >= SLOW_DECODE_MS) {
                Lg.i("P3Perf thumbSlow ms=$cost ref=${request.ref} px=$targetPx")
            }
        }
        if (bitmap == null) memory.remove(memoryKey)
        return bitmap
    }

    private fun decodeSource(request: ThumbRequest, targetPx: Int): Bitmap? {
        val target = Size(targetPx, targetPx)
        if (request.isVideo) {
            // 视频封面：内置卷走系统缩略图，卡上文件走抽帧（[VideoFrames] 内部已分好）
            return VideoFrames.cover(appContext, request.ref, targetPx)
        }
        val raw = if (request.ref.startsWith("content://")) {
            resolver.loadThumbnail(Uri.parse(request.ref), target, null)
        } else {
            decodeFromFile(request.ref, targetPx)
        } ?: return null
        // loadThumbnail 可能返回 HARDWARE 位图，后续写 L2 需要能读像素
        return if (raw.config == Bitmap.Config.HARDWARE) raw.copy(Bitmap.Config.ARGB_8888, false) else raw
    }

    /**
     * 卡上的文件：先 ImageDecoder（顺带处理 EXIF 方向、AVIF/HEIC），
     * 不行再 BitmapFactory 降采样（老卡上的 BMP / 超大图兜底）。
     */
    private fun decodeFromFile(path: String, targetPx: Int): Bitmap? {
        val file = File(path)
        if (!file.isFile) return null
        decodeWithImageDecoder(file, targetPx)?.let { return it }
        return decodeWithBitmapFactory(file, targetPx)
    }

    private fun decodeWithImageDecoder(file: File, targetPx: Int): Bitmap? = try {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
            val width = info.size.width.coerceAtLeast(1)
            val height = info.size.height.coerceAtLeast(1)
            val scale = targetPx.toFloat() / minOf(width, height).toFloat()
            decoder.setTargetSize(
                (width * scale).toInt().coerceAtLeast(1),
                (height * scale).toInt().coerceAtLeast(1),
            )
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.isMutableRequired = false
        }
    } catch (t: Throwable) {
        null
    }

    private fun decodeWithBitmapFactory(file: File, targetPx: Int): Bitmap? = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            null
        } else {
            var sample = 1
            while (minOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= targetPx) {
                sample *= 2
            }
            BitmapFactory.decodeFile(
                file.absolutePath,
                BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                },
            )
        }
    } catch (oom: OutOfMemoryError) {
        Lg.e("thumb OOM path=${file.absolutePath} px=$targetPx")
        null
    }

    private fun memoryBudgetKb(): Int {
        val budget = (Runtime.getRuntime().maxMemory() / 1024 / 4).toInt()
        return budget.coerceIn(8 * 1024, MAX_MEMORY_KB)
    }

    companion object {
        private const val DIR_NAME = "thumbs"
        private const val PRIMARY_PARALLELISM = 4
        private const val REMOVABLE_PARALLELISM = 2
        private const val MAX_MEMORY_KB = 128 * 1024
        private const val SLOW_DECODE_MS = 20L
    }
}
