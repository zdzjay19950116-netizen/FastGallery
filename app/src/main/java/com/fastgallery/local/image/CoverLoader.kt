package com.fastgallery.local.image

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.util.LruCache
import com.fastgallery.local.core.log.Lg
import com.fastgallery.local.core.perf.Perf
import com.fastgallery.local.data.media.CardIo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 文件夹页的封面（四宫格拼贴 + "先单图铺满"的粗版）。
 *
 * 这只是"文件夹卡片封面"，不是 P3 的缩略图三级缓存。SD6 起改成三层：
 *
 * 1. 内存 LRU 24MB（键带"粗版/四宫格"两档，见 [coverKey]）；
 * 2. 磁盘 `cacheDir/covers`（150MB，复用 [ThumbDiskCache] 的 LRU + trim，只写成品拼贴图）；
 * 3. 解码统一走 [ThumbSource]：卡上文件 ②EXIF 内嵌 → ③ImageDecoder → ④BitmapFactory，
 *    **不再 `decodeFile()` 解整图**（原来 1500 个目录就是 6000 次 3.5MB 全图解码，≈21GB）。
 *
 * 并发（§4.6 第 3 条）：卡 2 / 内置 4，卡上再从 SD4 的 [CardIo] 取 `COVER` 牌（与扫描、缩略图共用总数 ≤4）。
 *
 * 两段式（§4.6 第 5 条，D1 的四宫格设计不变，只是分两步出现）：
 * - [loadSingle]：refs[0] 铺满整卡，目标 2×格子宽，只读内嵌缩略图（允许粗），目标 ≤50ms；
 * - [load]：四宫格拼贴，每格目标 = 格子宽，停手后由 Adapter 替换。
 *
 * 缓存键里带 `maxModified`（目录最新修改时间）：目录里换了图，键就变，旧封面自然失效。
 */
class CoverLoader(
    context: Context,
    private val cardIo: CardIo? = null,
    /** SD6：封面解码与网格缩略图共用同一份"解码顺序"实现 */
    private val thumbSource: ThumbSource = ThumbSource(context),
    /** SD6：磁盘层。写的是拼好的成品图，读回来只是一次 BitmapFactory */
    private val disk: ThumbDiskCache = ThumbDiskCache(File(context.cacheDir, DISK_DIR_NAME), DISK_MAX_BYTES),
    /** SD7：目录级 96px 兜底图（`mini_thumb` 的内存副本）。null = 未启用，行为与 SD6 完全一致 */
    private val miniThumbs: MiniThumbStore? = null,
) {

    private val cache = object : LruCache<String, Bitmap>(cacheSizeKb()) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }

    /**
     * SD7：过渡帧专用小缓存（6MB）。96px/张 ≈ 18KB，能放 300 多张；
     * **绝不放 646px 的放大结果**（那会把 6MB 用 4 张就撑满，且与成品 L1 混淆）。
     */
    private val miniCache = object : LruCache<String, Bitmap>(MINI_CACHE_KB) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }

    /** 拼贴用的画笔只建一次（§4.6 第 6 条），不每张卡 new 一个 */
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply { isAntiAlias = true }

    /**
     * Canvas 也能复用：`setBitmap()` 换目标位图即可，不必每卡 new。
     * 但同一个 Canvas 不能同时被两路解码画，所以按"借出/归还"取用，池上限 = 最大并发 4。
     */
    private val canvasPool = ArrayDeque<Canvas>(CANVAS_POOL_MAX)

    /** 卡 2 / 内置 4：限流口径与 §4.6 第 3 条一致 */
    private val cardLane = Dispatchers.IO.limitedParallelism(CARD_PARALLELISM)
    private val primaryLane = Dispatchers.IO.limitedParallelism(PRIMARY_PARALLELISM)

    /** 写盘单独一条道（1 条就够）：webp 压缩是 CPU 活，不能和解码抢那 2 个卡名额 */
    private val writeLane = Dispatchers.IO.limitedParallelism(WRITE_PARALLELISM)
    private val writeScope = CoroutineScope(SupervisorJob() + writeLane)

    /** SD1 的 `cover.decode` 累计次数（滚动 1500 目录后 ≥5000 印证"6000 次全图解码"的假设） */
    private val decodeCount = AtomicInteger(0)

    private val memHits = AtomicInteger()
    private val diskHits = AtomicInteger()
    private val misses = AtomicInteger()

    /** SD7：过渡帧命中数 / blob 解不开的次数（`cover.stats` 里一眼能看出 MiniThumb 到底有没有用） */
    private val miniHits = AtomicInteger()
    private val miniFails = AtomicInteger()

    /** SD6：每张封面走的是 ①②③④ 哪条路（`cover.paths` 的分母） */
    private val pathCounts = ConcurrentHashMap<ThumbSource.Path, AtomicInteger>()

    /** 供交接/验收直接读：本轮进程内一共解了多少张 */
    fun decodedCount(): Int = decodeCount.get()

    fun clear() {
        cache.evictAll()
        miniCache.evictAll()
        Lg.i("cover cache cleared")
    }

    /**
     * 四宫格拼贴（phase2）。[modified] 是目录的 `latestModified`，进缓存键。
     * 内存命中直接返回（LruCache.get 自己加锁，主线程调用也只是一次查表）。
     */
    suspend fun load(refs: List<String>, cellSize: Int, modified: Long, removable: Boolean): Bitmap? {
        if (cellSize <= 0 || refs.isEmpty()) return null
        val key = coverKey(MODE_GRID, refs, cellSize, modified)
        cache.get(key)?.let {
            noteMemHit()
            return it
        }
        return withContext(laneOf(removable)) {
            cache.get(key)?.let {
                noteMemHit()
                return@withContext it
            }
            val diskName = diskFileName(key)
            disk.read(diskName)?.let {
                noteDiskHit()
                cache.put(key, it)
                return@withContext it
            }
            misses.incrementAndGet()
            val started = Perf.nowMs()
            val composed = compose(refs.take(COVER_COUNT), cellSize, removable)
            Perf.mark(
                "cover.compose",
                "ms" to (Perf.nowMs() - started),
                "refs" to refs.size,
                "cell" to cellSize,
                "ok" to (composed != null),
            )
            if (composed != null) {
                cache.put(key, composed)
                // 写盘不能挡在"上屏"前面：一张 646px 的四宫格压成 webp 在这台机上要 ~100ms，
                // 放在解码道里会让下一批卡片的拼贴晚 100ms 才开始（实测"停手→补齐"从 370ms 掉到 500ms 的元凶）
                scheduleDiskWrite(diskName, composed)
            }
            composed
        }
    }

    /**
     * 单图铺满整卡（phase1）：只解 refs[0]，目标 2×格子宽，允许用不达标的内嵌缩略图。
     * **不写磁盘** —— 它只是"停手后几十毫秒内的过渡帧"，成品是四宫格；写盘会把 150MB 预算吃掉一半。
     *
     * SD7：多一个 [miniBytes]（目录级 96px，来自 `mini_thumb`）。命中顺序是
     * 成品 L1（`s#` 键）→ 过渡帧档（`m#` 键）→ 96px blob → 读卡解码。
     * 96px 只进 [miniCache]、**不进 [cache]、不写盘**，四宫格那条链路一个字没变。
     */
    suspend fun loadSingle(
        ref: String,
        cellSize: Int,
        modified: Long,
        removable: Boolean,
        miniBytes: ByteArray? = null,
    ): Bitmap? {
        if (cellSize <= 0 || ref.isBlank()) return null
        val key = coverKey(MODE_SINGLE, listOf(ref), cellSize, modified)
        cache.get(key)?.let {
            noteMemHit()
            return it
        }
        val miniKey = miniKey(ref, cellSize, modified)
        miniCache.get(miniKey)?.let {
            noteMiniHit()
            return it
        }
        return withContext(laneOf(removable)) {
            cache.get(key)?.let {
                noteMemHit()
                return@withContext it
            }
            miniCache.get(miniKey)?.let {
                noteMiniHit()
                return@withContext it
            }
            // SD7：先试 2KB 的 blob（≈0.2–0.5ms），省掉一次读卡 + 646px 解码
            if (miniBytes != null) {
                val mini = MiniThumb.decode(miniBytes)
                if (mini != null) {
                    miniCache.put(miniKey, mini)
                    noteMiniHit()
                    Perf.mark("cover.mini", "kb" to (miniBytes.size / 1024), "px" to maxOf(mini.width, mini.height))
                    return@withContext mini
                }
                miniFails.incrementAndGet()
            }
            misses.incrementAndGet()
            val bitmap = decodeOne(ref, cellSize * 2, removable, coarse = true)
            if (bitmap != null) cache.put(key, bitmap)
            bitmap
        }
    }

    /** SD7：给 Adapter 用 —— 一次哈希查表，主线程可调用（不查库、不读盘） */
    fun miniBytes(volumeId: String, path: String, modified: Long): ByteArray? =
        miniThumbs?.get(volumeId, path, modified)

    /** 内存里现成的四宫格（滚动中不发起解码，只吃这个） */
    fun peek(refs: List<String>, cellSize: Int, modified: Long): Bitmap? =
        if (cellSize <= 0 || refs.isEmpty()) null else cache.get(coverKey(MODE_GRID, refs, cellSize, modified))

    /** 内存里现成的粗版整卡图（滚动中不发起解码，只吃这个）；SD7 起连 96px 过渡帧档一起查 */
    fun peekSingle(ref: String, cellSize: Int, modified: Long): Bitmap? {
        if (cellSize <= 0 || ref.isBlank()) return null
        val key = coverKey(MODE_SINGLE, listOf(ref), cellSize, modified)
        return cache.get(key) ?: miniCache.get(miniKey(ref, cellSize, modified))
    }

    /** 命中率 + 体积，`onDestroy` 时打一行（验收要写进 docs） */
    fun statsLine(): String = buildString {
        append("coverStats mem=").append(memHits.get())
        append(" disk=").append(diskHits.get())
        append(" miss=").append(misses.get())
        append(" decoded=").append(decodeCount.get())
        append(" mini=").append(miniHits.get())
        append(" miniFail=").append(miniFails.get())
        append(" l1Cnt=").append(cache.size())
        append(" l2Kb=").append(disk.sizeBytes() / 1024)
        append(" l2Files=").append(disk.entryCount())
    }

    private fun noteMiniHit() {
        val hits = miniHits.incrementAndGet()
        if (Perf.enabled && hits % HIT_LOG_STEP == 0) Perf.mark("cover.minihit", "hits" to hits)
    }

    private fun noteMemHit() {
        val hits = memHits.incrementAndGet()
        if (Perf.enabled && hits % HIT_LOG_STEP == 0) Perf.mark("cover.memhit", "hits" to hits)
    }

    private fun noteDiskHit() {
        val hits = diskHits.incrementAndGet()
        if (Perf.enabled && hits % HIT_LOG_STEP == 0) Perf.mark("cover.diskhit", "hits" to hits, "mem" to memHits.get())
    }

    private fun laneOf(removable: Boolean) = if (removable) cardLane else primaryLane

    private fun scheduleDiskWrite(name: String, bitmap: Bitmap) {
        writeScope.launch {
            try {
                disk.write(name, bitmap)
            } catch (t: Throwable) {
                Lg.w("cover disk write failed $name ${t.message}")
            }
        }
    }

    // ------------------------------------------------------------------ 拼贴

    private suspend fun compose(refs: List<String>, cellSize: Int, removable: Boolean): Bitmap? {
        val size = cellSize * 2
        val out = try {
            Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        } catch (t: Throwable) {
            Lg.e("create cover bitmap failed", t)
            return null
        }
        val canvas = borrowCanvas()
        try {
            canvas.setBitmap(out)
            canvas.drawColor(PLACEHOLDER_COLOR)
            refs.forEachIndexed { index, ref ->
                val bitmap = decodeOne(ref, cellSize, removable, coarse = false) ?: return@forEachIndexed
                val left = (index % 2) * cellSize
                val top = (index / 2) * cellSize
                drawCenterCrop(canvas, bitmap, left, top, cellSize)
            }
        } finally {
            canvas.setBitmap(null)
            releaseCanvas(canvas)
        }
        return out
    }

    /**
     * 单张解码。卡上文件从 [CardIo] 取 `COVER` 牌；内置卷的 `content://` 走系统缩略图，不占卡的名额。
     * 视频（纯视频目录的封面）交给 [ThumbSource] 抽帧，行为与 SD5 前的 `VideoFrames.cover` 一致。
     */
    private suspend fun decodeOne(ref: String, target: Int, removable: Boolean, coarse: Boolean): Bitmap? {
        val started = Perf.nowMs()
        val request = ThumbRequest(
            ref = ref,
            modified = 0L,
            isRemovable = removable,
            isVideo = FormatSniffer.looksLikeVideoByName(ref),
            name = ref.substringAfterLast('/'),
        )
        val onCard = removable && !ref.startsWith("content://")
        val decoded = try {
            if (onCard && cardIo != null) {
                cardIo.with(CardIo.Kind.COVER) { thumbSource.decode(request, target, coarse, lastResortFullDecode = false) }
            } else {
                thumbSource.decode(request, target, coarse, lastResortFullDecode = false)
            }
        } catch (oom: OutOfMemoryError) {
            Lg.e("cover decode OOM ref=$ref")
            return null
        } catch (t: Throwable) {
            Lg.w("cover decode failed ref=$ref ${t.message}")
            return null
        }

        // SD1：单张解码耗时。只记 ≥20ms 的，另外每 500 张打一行累计次数（验证 6000 次假设）
        val cost = Perf.nowMs() - started
        val enablePerf = Perf.enabled
        val total = if (enablePerf) decodeCount.incrementAndGet() else 0
        if (enablePerf) {
            val paths = pathCounts[decoded.path] ?: AtomicInteger()
            pathCounts[decoded.path] = paths
            paths.incrementAndGet()
        }
        if (enablePerf && (cost >= SLOW_COVER_DECODE_MS || total % COVER_DECODE_LOG_STEP == 0)) {
            Perf.mark(
                "cover.decode",
                "ms" to cost,
                "total" to total,
                "target" to target,
                "ok" to (decoded.bitmap != null),
                "path" to decoded.path.label,
                "coarse" to coarse,
            )
        }
        // SD6：路径分布。要证明"不再 6000 次全图解码"，必须有分母 —— 只报总耗时会让人以为快在别处
        if (enablePerf && total > 0 && total % PATH_LOG_STEP == 0) {
            Perf.mark("cover.paths", *pathDistribution())
        }
        return decoded.bitmap
    }

    private fun pathDistribution(): Array<Pair<String, Any>> =
        ThumbSource.Path.values().associate { path ->
            path.label to (pathCounts[path]?.get() ?: 0)
        }.toList().toTypedArray()

    private fun drawCenterCrop(canvas: Canvas, bitmap: Bitmap, left: Int, top: Int, cell: Int) {
        val sourceWidth = bitmap.width
        val sourceHeight = bitmap.height
        if (sourceWidth <= 0 || sourceHeight <= 0) return
        val scale = maxOf(cell.toFloat() / sourceWidth, cell.toFloat() / sourceHeight)
        val cropWidth = (cell / scale).toInt().coerceAtLeast(1)
        val cropHeight = (cell / scale).toInt().coerceAtLeast(1)
        val srcLeft = (sourceWidth - cropWidth) / 2
        val srcTop = (sourceHeight - cropHeight) / 2
        canvas.drawBitmap(
            bitmap,
            Rect(srcLeft, srcTop, srcLeft + cropWidth, srcTop + cropHeight),
            Rect(left, top, left + cell, top + cell),
            paint,
        )
    }

    private fun borrowCanvas(): Canvas = synchronized(canvasPool) {
        canvasPool.removeFirstOrNull()
    } ?: Canvas()

    /** 归还前解绑位图，避免池里的 Canvas 拽着一张大图不放 */
    private fun releaseCanvas(canvas: Canvas) {
        synchronized(canvasPool) {
            if (canvasPool.size < CANVAS_POOL_MAX) canvasPool.addLast(canvas)
        }
    }

    private fun cacheSizeKb(): Int {
        val budget = (Runtime.getRuntime().maxMemory() / 1024 / 8).toInt()
        return budget.coerceIn(4 * 1024, 24 * 1024)
    }

    companion object {
        private val PLACEHOLDER_COLOR = Color.parseColor("#22808080")

        /** SD1：单张封面解码 ≥ 这个值才打 `cover.decode` */
        private const val SLOW_COVER_DECODE_MS = 20L

        /** SD1：累计解码次数每涨这么多打一行 `cover.decode` */
        private const val COVER_DECODE_LOG_STEP = 500

        /** 命中率打点节流 */
        private const val HIT_LOG_STEP = 50

        /** SD6：每解这么多张封面打一行 `cover.paths`（①②③④ 分布） */
        private const val PATH_LOG_STEP = 100

        /** §4.6 第 1 条：磁盘 `cacheDir/covers` 150MB */
        const val DISK_MAX_BYTES = 150L * 1024 * 1024
        const val DISK_DIR_NAME = "covers"

        /** 四宫格最多拼 4 张（D1 的设计，不许改） */
        const val COVER_COUNT = 4

        /** 卡 2 / 内置 4 */
        private const val CARD_PARALLELISM = 2
        private const val PRIMARY_PARALLELISM = 4

        /** 封面写盘并发（webp 压缩，1 条道就够，多了只会和解码抢 CPU） */
        private const val WRITE_PARALLELISM = 1

        private const val CANVAS_POOL_MAX = PRIMARY_PARALLELISM

        /** 缓存键的两档形态 */
        const val MODE_GRID = "g"
        const val MODE_SINGLE = "s"

        /** SD7：96px 过渡帧的独立键前缀（SD6 交接 §3.1 点名要求用 `m#`，别和 323px 四宫格串） */
        const val MODE_MINI = "m"

        /** SD7：过渡帧内存档 6MB（96px RGB_565 ≈18KB/张） */
        private const val MINI_CACHE_KB = 6 * 1024

        internal fun miniKey(ref: String, cellSize: Int, modified: Long): String =
            coverKey(MODE_MINI, listOf(ref), cellSize, modified)

        /**
         * 缓存键：`模式#列宽#refs 的 hash#maxModified`（纯函数，单测钉住）。
         *
         * 为什么带列宽：换列数后每格的解码尺寸变了，旧图贴上去要么糊要么被裁掉一块。
         * 为什么带 maxModified：目录里新增/删除/替换文件后 `latestModified` 会变，旧封面必须失效，
         * 不能靠"等内存 LRU 自然淘汰"（1500 个目录根本轮不到）。
         */
        internal fun coverKey(mode: String, refs: List<String>, cellSize: Int, modified: Long): String =
            buildString {
                append(mode).append('#').append(cellSize).append('#')
                // 顺序必须进键：同样 4 张图换个位置，拼出来的四宫格是另一张图
                append(stableHash(refs.take(COVER_COUNT).joinToString("\n")))
                append('#').append(modified)
            }

        /** 磁盘文件名：键再哈希一次，得到定长的 16 位十六进制，绝对不含路径分隔符等非法字符 */
        internal fun diskFileName(key: String): String = stableHash(key) + ".webp"

        /** FNV-1a 64 位（纯函数、跨进程稳定，不能用 `String.hashCode` 这种依赖实现的值） */
        internal fun stableHash(value: String): String {
            var hash = -0x340d631b7bdddcdbL
            for (ch in value) {
                hash = hash xor ch.code.toLong()
                hash *= 0x100000001b3L
            }
            return hash.toULong().toString(16).padStart(16, '0')
        }
    }
}
