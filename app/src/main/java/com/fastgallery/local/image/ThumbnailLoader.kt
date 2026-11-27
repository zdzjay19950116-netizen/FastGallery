package com.fastgallery.local.image

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.LruCache
import com.fastgallery.local.core.log.Lg
import com.fastgallery.local.core.perf.Perf
import com.fastgallery.local.data.media.CardIo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 网格缩略图的三级缓存（§6.1）：
 *
 * - L1 内存：精解图 64MB + 小图 16MB（两个 LruCache，键带 phase，见 [ThumbKeys]）
 * - L2 磁盘：精解图 `cacheDir/thumbs`（512MB，SD5 从 300MB 上调）、小图 `cacheDir/thumbs_small`（30MB）
 * - L3 解码：统一走 [ThumbSource] 的 ①系统缩略图 → ②JPEG 内嵌 → ③ImageDecoder → ④BitmapFactory
 *
 * SD5 的两段式（计划书 §4.5 第 2 条）：
 * - [loadSmall] = phase1：≤160px、两并发，先让每一格有图（目标 ≤150ms）；
 * - [loadExact] = phase2：列宽精解、**空闲道 1 并发**，到位后由 Adapter 直接替换。
 *
 * 并发：内置卷 4、可移动卷 2（§6.1：FAT32 小卡随机读差，并发高了互相抢 IO）；
 * 卡上再叠一层 SD4 的 [CardIo] 配额（缩略图 2 张牌），phase2 额外自限 1 并发；
 * 视频抽帧（MediaMetadataRetriever）另加 1 并发，只给可见格。
 *
 * 同一张图并发请求会合并成一次解码（in-flight 去重，键含 phase），避免预取和绑定重复解码。
 */
class ThumbnailLoader(
    context: Context,
    private val disk: ThumbDiskCache = ThumbDiskCache(File(context.cacheDir, DIR_NAME)),
    /** SD4：卡卷统一 IO 配额（内置卷 / 纯内存调用不占名额） */
    private val cardIo: CardIo? = null,
    /** SD5：解码顺序写死在 ThumbSource 里，Loader 只负责缓存与并发 */
    private val thumbSource: ThumbSource = ThumbSource(context),
    private val smallDisk: ThumbDiskCache = ThumbDiskCache(File(context.cacheDir, SMALL_DIR_NAME), SMALL_MAX_BYTES),
) {

    private val memory = object : LruCache<String, Bitmap>(memoryBudgetKb()) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }

    /** phase1 单独一份 L1：小图不能把精解图挤出去（两个键空间本来也不重叠） */
    private val smallMemory = object : LruCache<String, Bitmap>(SMALL_MEMORY_KB) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = ConcurrentHashMap<String, Deferred<Bitmap?>>()

    /** 内置卷/卡上分开限流，避免一张慢卡拖住整屏 */
    private val primaryDispatcher = Dispatchers.IO.limitedParallelism(PRIMARY_PARALLELISM)
    private val removableDispatcher = Dispatchers.IO.limitedParallelism(REMOVABLE_PARALLELISM)

    /** phase1：2 并发（计划书 §4.5 第 4 条"预热以 2 并发发 phase1"） */
    private val smallDispatcher = Dispatchers.IO.limitedParallelism(SMALL_PARALLELISM)

    /** phase2：空闲道 1 并发，不和 phase1 抢 */
    private val exactDispatcher = Dispatchers.IO.limitedParallelism(EXACT_PARALLELISM)

    /**
     * P7：预取单独一条 1 并发的慢车道。
     *
     * 原来预取和可见项共用 4 并发，一次停手会往队列里塞 ±1 屏（6 列时 100+ 个请求），
     * 用户再滑时可见项排在预取后面 —— 实测"滑停再滑"的掉帧率 17%、连续滑 8.6%，
     * 差的就是这条队列。预取本来就允许慢，不能挤占可见项。
     */
    private val prefetchDispatcher = Dispatchers.IO.limitedParallelism(PREFETCH_PARALLELISM)

    /** phase2 的自限闸（Dispatcher 只管线程，这里管"同时几个在解"） */
    private val exactGate = Semaphore(EXACT_PARALLELISM)

    /** 视频抽帧 1 并发（MediaMetadataRetriever 每个实例都吃 fd，开多了会把卡拖死） */
    private val videoGate = Semaphore(1)

    private val memoryHits = AtomicInteger()
    private val diskHits = AtomicInteger()
    private val misses = AtomicInteger()

    /** SD5：解码路径占比（① 系统 / ② 内嵌 / ③ ImageDecoder / ④ BitmapFactory / 视频） */
    private val pathCounts = ConcurrentHashMap<ThumbSource.Path, AtomicInteger>()
    private val decodedTotal = AtomicInteger()

    /** SD1：in-flight 峰值（`thumb.peak`），用来佐证"一次滑动把几百个解码压到卡上" */
    private val inFlightPeak = AtomicInteger(0)

    /** 网格可见项 / 回收站：精解图（phase2） */
    suspend fun load(request: ThumbRequest, targetPx: Int): Bitmap? =
        loadPhase(request, targetPx, ThumbKeys.Phase.EXACT, lowPriority = false)

    /** SD5 phase2：列宽精解、空闲道 1 并发；Adapter 停手 150ms 后才该调它 */
    suspend fun loadExact(request: ThumbRequest, targetPx: Int): Bitmap? =
        loadPhase(request, targetPx, ThumbKeys.Phase.EXACT, lowPriority = false)

    /** SD5 phase1：≤160px 先顶上，两并发；命中 L1/L2 时是毫秒级 */
    suspend fun loadSmall(request: ThumbRequest, targetPx: Int = SMALL_PX): Bitmap? =
        loadPhase(request, targetPx, ThumbKeys.Phase.SMALL, lowPriority = false)

    private suspend fun loadPhase(
        request: ThumbRequest,
        targetPx: Int,
        phase: ThumbKeys.Phase,
        lowPriority: Boolean,
    ): Bitmap? {
        if (targetPx <= 0 || request.ref.isBlank()) return null
        val memoryKey = ThumbKeys.memoryKey(request.ref, targetPx, request.modified, phase)
        val l1 = if (phase == ThumbKeys.Phase.SMALL) smallMemory else memory
        l1.get(memoryKey)?.let {
            val hits = memoryHits.incrementAndGet()
            if (Perf.enabled && hits % L2_HIT_LOG_STEP == 0) {
                Perf.mark("thumb.memhit", "hits" to hits, "px" to targetPx, "phase" to phase.name.lowercase())
            }
            return it
        }
        val work = inFlight[memoryKey] ?: synchronized(inFlight) {
            inFlight[memoryKey] ?: scope.async { decodeAndCache(request, targetPx, memoryKey, phase, lowPriority) }
                .also {
                    inFlight[memoryKey] = it
                    if (Perf.enabled) noteInFlightPeak(inFlight.size, request.isRemovable)
                }
        }
        val bitmap = work.await()
        if (bitmap != null && l1.get(memoryKey) == null) l1.put(memoryKey, bitmap)
        return bitmap
    }

    /** 预取：只往缓存里填，不关心结果。前后各一屏用这个，走独立慢车道不抢可见项。 */
    fun prefetch(requests: List<ThumbRequest>, targetPx: Int) {
        if (requests.isEmpty() || targetPx <= 0) return
        for (request in requests) {
            if (request.ref.isBlank()) continue
            val memoryKey = ThumbKeys.memoryKey(request.ref, targetPx, request.modified, ThumbKeys.Phase.EXACT)
            if (memory.get(memoryKey) != null) continue
            if (inFlight.containsKey(memoryKey)) continue
            scope.launch { runCatching { loadPhase(request, targetPx, ThumbKeys.Phase.EXACT, lowPriority = true) } }
        }
    }

    /**
     * SD5：进目录预热前 2 屏的 phase1。优先级高于普通预取、低于可见项：
     * 它跑在 [smallDispatcher]（2 并发，不是预取那条 1 并发慢车道），但排在任何可见格之后。
     */
    fun prefetchSmall(requests: List<ThumbRequest>, targetPx: Int = SMALL_PX) {
        if (requests.isEmpty() || targetPx <= 0) return
        for (request in requests) {
            if (request.ref.isBlank()) continue
            val memoryKey = ThumbKeys.memoryKey(request.ref, targetPx, request.modified, ThumbKeys.Phase.SMALL)
            if (smallMemory.get(memoryKey) != null) continue
            if (inFlight.containsKey(memoryKey)) continue
            scope.launch { runCatching { loadPhase(request, targetPx, ThumbKeys.Phase.SMALL, lowPriority = false) } }
        }
    }

    /** SD5：把当前目录的前若干条钉在 L2（trim 跳过），最多 [MAX_PINNED] 条 */
    fun setPinnedFolder(requests: List<ThumbRequest>, targetPx: Int) {
        if (targetPx <= 0) return
        val names = requests.asSequence()
            .filter { it.ref.isNotBlank() }
            .take(MAX_PINNED)
            .map { ThumbKeys.diskName(it.ref, targetPx, it.modified, ThumbKeys.Phase.EXACT) }
            .toList()
        disk.setPinned(names)
        if (Perf.enabled) Perf.mark("thumb.pin", "count" to names.size, "px" to targetPx)
    }

    fun clearMemory() {
        memory.evictAll()
        smallMemory.evictAll()
    }

    fun clearAll() {
        clearMemory()
        disk.clear()
        smallDisk.clear()
    }

    /** 命中率 + 解码路径占比，验收时写进 docs */
    fun statsLine(): String = buildString {
        append("P3Perf thumbStats mem=").append(memoryHits.get())
        append(" disk=").append(diskHits.get())
        append(" miss=").append(misses.get())
        append(" l2Kb=").append(disk.sizeBytes() / 1024)
        append(" l2Files=").append(disk.entryCount())
        append(" smallKb=").append(smallDisk.sizeBytes() / 1024)
        append(" smallFiles=").append(smallDisk.entryCount())
        append(" pinned=").append(disk.pinnedCount())
        append(" paths=").append(pathSummary())
    }

    fun pathSummary(): String = ThumbSource.Path.entries
        .filter { it != ThumbSource.Path.NONE }
        .joinToString(separator = "/") { "${it.label}:${pathCounts[it]?.get() ?: 0}" }

    /**
     * SD1：in-flight 峰值只记"创新高"那几次，别每次请求都打。
     * 这个数字就是 §1.3 H7 说的"并发无上限"的直接证据。
     */
    private fun noteInFlightPeak(size: Int, removable: Boolean) {
        var previous = inFlightPeak.get()
        while (size > previous && !inFlightPeak.compareAndSet(previous, size)) {
            previous = inFlightPeak.get()
        }
        // 只在 1/2/4/8/16… 这种翻倍点打一行：一屏几十个请求，每次都打会把真正有用的行淹掉
        if (size > previous && (size and (size - 1)) == 0) {
            Perf.mark("thumb.peak", "inFlight" to size, "removable" to removable)
        }
    }

    private suspend fun decodeAndCache(
        request: ThumbRequest,
        targetPx: Int,
        memoryKey: String,
        phase: ThumbKeys.Phase,
        lowPriority: Boolean,
    ): Bitmap? {
        val started = SystemClock.elapsedRealtime()
        val cache = if (phase == ThumbKeys.Phase.SMALL) smallDisk else disk
        val diskName = ThumbKeys.diskName(request.ref, targetPx, request.modified, phase)
        cache.read(diskName)?.let {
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

        val decoded = decodeWithGates(request, targetPx, phase, lowPriority)
        val bitmap = decoded.bitmap
        if (bitmap != null) {
            cache.write(diskName, bitmap)
            val cost = SystemClock.elapsedRealtime() - started
            // SD5：**每张都记**（验收要"平均解码 <25ms"，只记慢的那部分算不出均值）；
            // ms 是含排队/等牌的总耗时，decodeMs 才是解码本身
            if (Perf.enabled) {
                Perf.mark(
                    "thumb.decode",
                    "ms" to cost,
                    "decodeMs" to decoded.decodeMs,
                    "px" to targetPx,
                    "phase" to phase.name.lowercase(),
                    "path" to decoded.path.label,
                    "removable" to request.isRemovable,
                    "video" to request.isVideo,
                )
            }
        }
        if (bitmap == null) {
            // 解码失败 / 解不出来：网格上就是一格空白。release 包看不出 Lg.w，得靠 Perf 抓 ref
            if (Perf.enabled) {
                Perf.mark(
                    "thumb.fail",
                    "px" to targetPx,
                    "phase" to phase.name.lowercase(),
                    "path" to decoded.path.label,
                    "ref" to request.ref.substringAfterLast('/'),
                )
            }
            val l1 = if (phase == ThumbKeys.Phase.SMALL) smallMemory else memory
            l1.remove(memoryKey)
        }
        return bitmap
    }

    private data class Decoded(val bitmap: Bitmap?, val path: ThumbSource.Path, val decodeMs: Long)

    /** 线程道 + 配额牌 + phase2/视频自限闸，一次性套好 */
    private suspend fun decodeWithGates(
        request: ThumbRequest,
        targetPx: Int,
        phase: ThumbKeys.Phase,
        lowPriority: Boolean,
    ): Decoded = withContext(laneOf(request, phase, lowPriority)) {
        val kind = when {
            !request.isRemovable -> null
            lowPriority -> CardIo.Kind.PREFETCH
            else -> CardIo.Kind.THUMB
        }
        val needVideoGate = request.isVideo && !request.ref.startsWith("content://") && request.thumbUri.isNullOrBlank()
        val needExactGate = phase == ThumbKeys.Phase.EXACT && !lowPriority

        val decode: suspend () -> Decoded = {
            var path = ThumbSource.Path.NONE
            val startedAt = SystemClock.elapsedRealtime()
            val bitmap = runCatching {
                thumbSource.decode(request, targetPx).also { path = it.path }.bitmap
            }.onFailure { t ->
                Lg.w("thumb decode failed ref=${request.ref} ${t.message}")
            }.getOrNull()
            Decoded(bitmap, path, SystemClock.elapsedRealtime() - startedAt)
        }
        val body: suspend () -> Decoded = if (kind != null && cardIo != null) {
            suspend { cardIo.with(kind) { decode() } }
        } else {
            decode
        }
        when {
            needVideoGate && needExactGate -> videoGate.withPermit { exactGate.withPermit { body() } }
            needVideoGate -> videoGate.withPermit { body() }
            needExactGate -> exactGate.withPermit { body() }
            else -> body()
        }
    }.also { decoded ->
        val path = decoded.path
        if (path != ThumbSource.Path.NONE) {
            pathCounts.getOrPut(path) { AtomicInteger() }.incrementAndGet()
            val total = decodedTotal.incrementAndGet()
            if (Perf.enabled && total % PATH_LOG_STEP == 0) {
                Perf.mark("thumb.path", "decoded" to total, "detail" to pathSummary())
            }
        }
    }

    private fun laneOf(request: ThumbRequest, phase: ThumbKeys.Phase, lowPriority: Boolean) = when {
        lowPriority -> prefetchDispatcher
        phase == ThumbKeys.Phase.SMALL -> smallDispatcher
        request.isRemovable -> exactDispatcher
        else -> primaryDispatcher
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
        private const val SMALL_DIR_NAME = "thumbs_small"
        private const val PRIMARY_PARALLELISM = 4
        private const val REMOVABLE_PARALLELISM = 2

        /** 预取慢车道：1 并发，慢没关系，别和可见项抢 */
        private const val PREFETCH_PARALLELISM = 1

        /** phase1 预热 / 铺格：2 并发 */
        private const val SMALL_PARALLELISM = 2

        /** phase2 空闲道：1 并发（计划书 §4.5 第 2 条） */
        private const val EXACT_PARALLELISM = 1

        private const val MAX_MEMORY_KB = 64 * 1024

        /** phase1 的 L1：160px 小图约 100KB 一张，留够两屏来回 */
        private const val SMALL_MEMORY_KB = 16 * 1024

        /** phase1 的 L2 目录上限（计划书 §4.5 第 3 条：30MB） */
        const val SMALL_MAX_BYTES = 30L * 1024 * 1024

        /** phase1 的目标边长 */
        const val SMALL_PX = 160

        /** 当前目录最多钉多少条（计划书 §4.5 第 3 条） */
        const val MAX_PINNED = 200

        /** SD1：L2 命中每累计这么多次打一行 */
        private const val L2_HIT_LOG_STEP = 25

        /** SD5：路径占比每累计这么多次解码打一行 */
        private const val PATH_LOG_STEP = 25
    }
}
