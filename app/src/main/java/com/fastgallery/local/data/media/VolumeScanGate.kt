package com.fastgallery.local.data.media

import android.os.SystemClock
import com.fastgallery.local.core.log.Lg
import com.fastgallery.local.core.perf.Perf
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * SD2：可移动卷的直扫闸门 —— 同一张卡同一时刻只扫一次，扫完的结果能被下一条读路径直接拿走。
 *
 * 为什么必须要有它：SD1 实测（`docs/reports/SD1-基线.md` §3）两条路径同时扫同一张卡，
 * 单次扫描会从 18.7s 放大到 103–135s（5.5–7.2 倍）。文件夹页的 `refreshAll` 与网格页的
 * `cardItems` 都在扫卡，不串起来的话 SD2 的 A/B 会自相矛盾（改完反而更慢）。
 *
 * 语义：
 * - `scan(reuseTtlMs = 0)`：必定真扫（文件夹页刷新走这条），但拿锁+落结果；
 * - `scan(reuseTtlMs = 60s)`：卡上刚扫完 60 秒内直接复用（网格页进目录走这条）。
 *   重试读缓存放**锁内**做二次判断：排队等锁的那一方醒来时若前一方刚扫完，直接吃结果，不重复扫。
 *
 * 只管"打开次数"，不管线程池；真正的并发配额留给 SD4 的 CardIo。
 */
class VolumeScanGate {

    private data class Cached(val entries: List<MediaEntry>, val atMs: Long)

    private val locks = ConcurrentHashMap<String, Mutex>()
    private val results = ConcurrentHashMap<String, Cached>()

    /** 最近一次扫完且没超过 [ttlMs] 的结果；没有或过期返回 null */
    fun cachedWithin(volumeId: String, ttlMs: Long): List<MediaEntry>? {
        if (ttlMs <= 0L) return null
        val cached = results[volumeId] ?: return null
        val age = SystemClock.elapsedRealtime() - cached.atMs
        return if (age in 0..ttlMs) cached.entries else null
    }

    /**
     * 在该卷的锁内执行 [block]（真扫）。[reuseTtlMs] > 0 且锁内发现有足够新的结果时直接返回它。
     * [block] 抛异常不缓存，异常照旧往上抛（由调用方决定怎么降级）。
     */
    suspend fun scan(
        volumeId: String,
        reuseTtlMs: Long = 0L,
        block: suspend () -> List<MediaEntry>,
    ): List<MediaEntry> {
        val mutex = locks.getOrPut(volumeId) { Mutex() }
        val lockRequestedAt = SystemClock.elapsedRealtime()
        return mutex.withLock {
            // 排队等锁的时间单独记：这条数据能证明"串行"是真发生了，而不是各扫各的
            val waitMs = SystemClock.elapsedRealtime() - lockRequestedAt
            cachedWithin(volumeId, reuseTtlMs)?.let { cached ->
                Perf.mark("scan.gate", "volume" to volumeId, "reuse" to true, "items" to cached.size)
                Lg.i("SD2 scanGate volume=$volumeId reuse=true waitMs=$waitMs items=${cached.size}")
                return@withLock cached
            }
            val started = Perf.nowMs()
            val entries = block()
            val ms = Perf.nowMs() - started
            results[volumeId] = Cached(entries, SystemClock.elapsedRealtime())
            Perf.mark(
                "scan.gate",
                "volume" to volumeId,
                "reuse" to false,
                "ms" to ms,
                "waitMs" to waitMs,
                "items" to entries.size,
            )
            Lg.i("SD2 scanGate volume=$volumeId reuse=false items=${entries.size} ms=$ms waitMs=$waitMs")
            entries
        }
    }

    /** 插拔卡 / 设置里"重建索引"后调用；不传卷 = 全部清掉 */
    fun invalidate(volumeId: String? = null) {
        if (volumeId == null) results.clear() else results.remove(volumeId)
        Lg.i("SD2 scanGate invalidated volume=${volumeId ?: "all"}")
    }
}
