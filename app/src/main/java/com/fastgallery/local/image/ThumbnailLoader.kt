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
import com.fastgallery.local.core.perf.Perf
import com.fastgallery.local.data.media.CardIo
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
    /** SD4：卡卷统一 IO 配额（内置卷 / 纯内存调用不占名额） */
    private val cardIo: CardIo? = null,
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

    /**
     * P7：预取单独一条 1 并发的慢车道。
     *
     * 原来预取和可见项共用 4 并发，一次停手会往队列里塞 ±1 屏（6 列时 100+ 个请求），
     * 用户再滑时可见项排在预取后面 —— 实测"滑停再滑"的掉帧率 17%、连续滑 8.6%，
     * 差的就是这条队列。预取本来就允许慢，不能挤占可见项。
     */
    private val prefetchDispatcher = Dispatchers.IO.limitedParallelism(PREFETCH_PARALLELISM)

    private val memoryHits = AtomicInteger()
    private val diskHits = AtomicInteger()
    private val misses = AtomicInteger()

    /** SD1：in-flight 峰值（`thumb.peak`），用来佐证"一次滑动把几百个解码压到卡上" */
    private val inFlightPeak = AtomicInteger(0)

    suspend fun load(request: ThumbRequest, targetPx: Int): Bitmap? =
        load(request, targetPx, lowPriority = false)

    private suspend fun load(request: ThumbRequest, targetPx: Int, lowPriority: Boolean): Bitmap? {
        if (targetPx <= 0 || request.ref.isBlank()) return null
        val memoryKey = ThumbKeys.memoryKey(request.ref, targetPx, request.modified)
        memory.get(memoryKey)?.let {
            memoryHits.incrementAndGet()
            return it
        }
        val work = inFlight[memoryKey] ?: synchronized(inFlight) {
            inFlight[memoryKey] ?: scope.async { decodeAndCache(request, targetPx, memoryKey, lowPriority) }
                .also {
                    inFlight[memoryKey] = it
                    if (Perf.enabled) noteInFlightPeak(inFlight.size, request.isRemovable)
                }
        }
        val bitmap = work.await()
        if (bitmap != null && memory.get(memoryKey) == null) memory.put(memoryKey, bitmap)
        return bitmap
    }

    /** 预取：只往缓存里填，不关心结果。前后各一屏用这个，走独立慢车道不抢可见项。 */
    fun prefetch(requests: List<ThumbRequest>, targetPx: Int) {
        if (requests.isEmpty() || targetPx <= 0) return
        for (request in requests) {
            if (request.ref.isBlank()) continue
            val memoryKey = ThumbKeys.memoryKey(request.ref, targetPx, request.modified)
            if (memory.get(memoryKey) != null) continue
            if (inFlight.containsKey(memoryKey)) continue
            scope.launch { runCatching { load(request, targetPx, lowPriority = true) } }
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

    /**
     * SD1：in-flight 峰值只记"创新高"那几次，别每次请求都打。
     * 这个数字就是 §1.3 H7 说的"并发无上限"的直接证据。
     */
    private fun noteInFlightPeak(size: Int, removable: Boolean) {
        var previous = inFlightPeak.get()
        while (size > previous && !inFlightPeak.compareAndSet(previous, size)) {
            previous = inFlightPeak.get()
        }
        if (size > previous) {
            Perf.mark("thumb.peak", "inFlight" to size, "removable" to removable)
        }
    }

    private suspend fun decodeAndCache(
        request: ThumbRequest,
        targetPx: Int,
        memoryKey: String,
        lowPriority: Boolean,
    ): Bitmap? {
        val started = SystemClock.elapsedRealtime()
        val diskName = ThumbKeys.diskName(request.ref, targetPx, request.modified)
        disk.read(diskName)?.let {
            val hits = diskHits.incrementAndGet()
            // SD1：每 25 次命中打一行，凑出 L2 命中率（单条太吵，一次也不打又算不出率）
            if (Perf.enabled && hits % L2_HIT_LOG_STEP == 0) {
                Perf.mark(
                    "thumb.l2hit",
                    "hits" to hits,
                    "mem" to memoryHits.get(),
                    "miss" to misses.get(),
                    "px" to targetPx,
                )
            }
            return it
        }
        misses.incrementAndGet()
        val dispatcher = when {
            lowPriority -> prefetchDispatcher
            request.isRemovable -> removableDispatcher
            else -> primaryDispatcher
        }
        val bitmap = withContext(dispatcher) {
            val decode: suspend () -> Bitmap? = {
                runCatching { decodeSource(request, targetPx) }.onFailure { t ->
                    Lg.w("thumb decode failed ref=${request.ref} ${t.message}")
                }.getOrNull()
            }
            // SD4：卡上的解码从统一配额取牌（预取独占 1 并发慢车道，见 P7 的说明）
            val kind = when {
                !request.isRemovable -> null
                lowPriority -> CardIo.Kind.PREFETCH
                else -> CardIo.Kind.THUMB
            }
            if (cardIo != null && kind != null) cardIo.with(kind) { decode() } else decode()
        }
        if (bitmap != null) {
            disk.write(diskName, bitmap)
            val cost = SystemClock.elapsedRealtime() - started
            // SD1：原来叫 P3Perf thumbSlow。只记 ≥20ms 的慢解码（快的那部分对"平均 <25ms"没贡献）
            if (cost >= SLOW_DECODE_MS) {
                Perf.mark(
                    "thumb.decode",
                    "ms" to cost,
                    "px" to targetPx,
                    "removable" to request.isRemovable,
                    "video" to request.isVideo,
                )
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

    /**
     * P7 内存治理：L1 从 maxMemory 的 1/4（上限 128MB）收紧到 1/6（上限 64MB）。
     * 实测在 4002 张目录里滑完 PSS 276MB，超过 §6.5 的 200MB 红线；L2 磁盘缓存兜得住回读，
     * L1 少留一半只是让"回滚几屏"多走一次磁盘（<5ms/张），换回 60MB 常驻内存。
     */
    private fun memoryBudgetKb(): Int {
        val budget = (Runtime.getRuntime().maxMemory() / 1024 / 6).toInt()
        return budget.coerceIn(8 * 1024, MAX_MEMORY_KB)
    }

    companion object {
        private const val DIR_NAME = "thumbs"
        private const val PRIMARY_PARALLELISM = 4
        private const val REMOVABLE_PARALLELISM = 2

        /** 预取慢车道：1 并发，慢没关系，别和可见项抢 */
        private const val PREFETCH_PARALLELISM = 1
        private const val MAX_MEMORY_KB = 64 * 1024
        private const val SLOW_DECODE_MS = 20L

        /** SD1：L2 命中每累计这么多次打一行 */
        private const val L2_HIT_LOG_STEP = 25
    }
}
