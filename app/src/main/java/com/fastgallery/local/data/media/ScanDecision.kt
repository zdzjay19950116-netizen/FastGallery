package com.fastgallery.local.data.media

/**
 * SD4：增量扫描的两个判定，纯函数，方便 JVM 单测直接钉（不碰 Android、不碰文件系统）。
 *
 * 判定来源是计划书 §4.4 第 1 条与 SD2 交接 §8.2 第 1 条：
 * - 目录：`mtime + fileCount + dirCount` 三个一起等才算"没变"（FAT 目录 mtime 精度 2 秒，
 *   只看 mtime 会把"同一 2 秒窗口里删一张又加一张"漏掉，靠计数兜）；
 * - 文件：`size + modified` 都没变就不用再 sniff（魔数复核是扫卡里最贵的一步）。
 *
 * 快速窗口（[FAST_WINDOW_MS]）：刚扫完 10 分钟内只比目录 mtime —— 这时一次全盘只剩 1500 次
 * 目录 stat（约 0.2 秒），比 readdir 一遍快一个数量级；超出窗口就退回"三个值全比"。
 */
object ScanDecision {

    /** 冷启动"只 stat 目录"的窗口（与计划书 §4.4 第 2 条的 10min 一致） */
    const val FAST_WINDOW_MS = 10 * 60 * 1000L

    /** `dir_index` 一行的判定视图（只取判定要用的三个值） */
    data class DirFingerprint(
        val mtime: Long,
        val fileCount: Int,
        val dirCount: Int,
    )

    /**
     * 这个目录能不能整段跳过（不 stat 文件、不 sniff，只把库里已有的行吐回去）。
     *
     * [fastWindow] = true 时只比 mtime：调用方在快速窗口里没有 readdir，拿不到两个计数，
     * 传进来的计数是被忽略的。此时"漏检"的代价最多是 10 分钟内的旧张数，且超窗后的
     * 下一次扫描会用三个值重新判定。
     */
    fun dirUnchanged(
        known: DirFingerprint?,
        mtime: Long,
        fileCount: Int,
        dirCount: Int,
        fastWindow: Boolean = false,
    ): Boolean {
        if (known == null) return false
        if (known.mtime != mtime) return false
        if (fastWindow) return true
        return known.fileCount == fileCount && known.dirCount == dirCount
    }

    /** 文件行能不能复用（不嗅探）。[knownSize] / [knownModified] 为 null 表示库里没有这一行 */
    fun fileReusable(knownSize: Long?, knownModified: Long?, size: Long, modified: Long): Boolean {
        if (knownSize == null || knownModified == null) return false
        return knownSize == size && knownModified == modified
    }

    /** 距上次扫描是否还在快速窗口内。[lastScanAt] <= 0（从没扫过）一律不算命中 */
    fun withinFastWindow(lastScanAt: Long, now: Long, windowMs: Long = FAST_WINDOW_MS): Boolean =
        lastScanAt > 0L && now >= lastScanAt && now - lastScanAt < windowMs
}
