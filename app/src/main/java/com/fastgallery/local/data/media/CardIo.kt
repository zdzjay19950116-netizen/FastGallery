package com.fastgallery.local.data.media

import com.fastgallery.local.core.perf.Perf
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * SD4：卡卷统一 IO 配额 —— 三条读路径（扫描 / 缩略图 / 封面 / 预取）不再各自往同一张卡上压任务。
 *
 * 配额按计划书 §4.4 第 4 条：扫描 1 / 缩略图 2 / 封面 2 / 预取 1。
 * 四类相加是 6，所以外面再套一层**总数 ≤4** 的闸门：谁都别想靠"我这路只开 2 个"就绕过总量。
 *
 * 为什么必须有总闸：SD1 实测同一张卡上两路并发扫描会把单次 18.7s 放大到 103–135s；
 * 封面更狠，一次滑动就几百个解码任务。限并发不是为了排队的公平，是为了不让卡上的
 * 随机读互相踩。
 *
 * 只做"发牌"，不改任何解码/扫描算法；拿不到牌就挂起等待，不抛异常。
 * 峰值用 [peak] 打点（`CardIo.peak`），验收要求 ≤4。
 */
class CardIo(private val totalPermits: Int = TOTAL_PERMITS) {

    enum class Kind(val permits: Int, val label: String) {
        /** 直扫：整卷一次，独占 1 个名额 */
        SCAN(1, "scan"),

        /** 网格缩略图（卡上文件） */
        THUMB(2, "thumb"),

        /** 文件夹页封面解码（卡上文件） */
        COVER(2, "cover"),

        /** 网格预取（滚动时前后各一屏） */
        PREFETCH(1, "prefetch"),
    }

    private val totalGate = Semaphore(totalPermits.coerceAtLeast(1))
    private val gates: Map<Kind, Semaphore> = Kind.entries.associateWith { Semaphore(it.permits) }

    private val inFlight = AtomicInteger(0)
    private val peakInFlight = AtomicInteger(0)
    private val perKind = ConcurrentHashMap<Kind, AtomicInteger>()

    /** 记一次进入：更新全局峰值（只在新高时打点，别每次请求都写日志） */
    private fun noteEnter(kind: Kind) {
        perKind.getOrPut(kind) { AtomicInteger(0) }.incrementAndGet()
        val now = inFlight.incrementAndGet()
        var previous = peakInFlight.get()
        while (now > previous && !peakInFlight.compareAndSet(previous, now)) previous = peakInFlight.get()
        if (now > previous && Perf.enabled) {
            Perf.mark("CardIo.peak", "inFlight" to now, "kind" to kind.label)
        }
    }

    private fun noteExit(kind: Kind) {
        perKind[kind]?.decrementAndGet()
        inFlight.decrementAndGet()
    }

    /**
     * 拿 [kind] 的牌后执行 [block]。先拿总闸、再拿分类闸：顺序固定，不会互相等成死锁。
     */
    suspend fun <T> with(kind: Kind, block: suspend () -> T): T = totalGate.withPermit {
        gates.getValue(kind).withPermit {
            noteEnter(kind)
            try {
                block()
            } finally {
                noteExit(kind)
            }
        }
    }

    /** 当前峰值（验收要求 ≤4，交接单里直接报这个数） */
    fun peak(): Int = peakInFlight.get()

    fun peakLine(): String = buildString {
        append("CardIo peak=").append(peakInFlight.get())
        append(" total=").append(totalPermits)
        perKind.forEach { (kind, count) -> append(' ').append(kind.label).append('=').append(count.get()) }
    }

    private companion object {
        /** 计划书 §4.4 第 4 条的"总 in-flight 打开数 ≤4" */
        const val TOTAL_PERMITS = 4
    }
}
