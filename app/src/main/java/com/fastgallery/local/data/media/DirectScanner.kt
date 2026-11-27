package com.fastgallery.local.data.media

import com.fastgallery.local.core.log.Lg
import com.fastgallery.local.core.perf.Perf
import com.fastgallery.local.image.FormatSniffer
import java.io.File
import java.nio.file.Files

/**
 * 可移动卷（TF / SD / OTG）的文件系统直扫（§5.5）。
 *
 * 为什么卡上不用 MediaStore：卡里的图多半是电脑拷进去的，系统常常根本没入库，
 * 而且系统不认 AVIF/WebP 的 MIME 时也不会入库。直扫一遍写进 Room，之后走缓存。
 *
 * 过滤规则（与任务卡一致）：
 * - 跳过 .nomedia 目录、Android/data、Android/obb、隐藏目录（"." 开头）、0 字节文件
 * - 扩展名初筛 + 魔数复核
 * - 递归深度上限 12，符号链接不跟随
 *
 * P5 起图片和视频一起扫（视频归 P5 的 §17.5）：扩展名初筛分两条白名单，魔数复核后按
 * [FormatSniffer.Kind.isVideo] 打标。卡上视频**不读时长**，避免每文件开一次解码器把扫卡拖慢。
 */
class DirectScanner {

    /**
     * SD1：一次直扫的分段耗时。只用于打点（`scan.stat` / `scan.walk` / `scan.sniff`），
     * 不参与任何业务判定；[Perf.enabled] 为 false 时全 0，调用方照旧忽略。
     */
    data class ScanStats(
        val totalMs: Long,
        val walkMs: Long,
        val sniffMs: Long,
        val dirs: Int,
        val files: Int,
        val sniffed: Int,
    )

    fun scan(
        volume: VolumeInfo,
        shouldStop: () -> Boolean = { false },
        onStats: (ScanStats) -> Unit = {},
    ): List<MediaEntry> {
        val root = File(volume.rootPath)
        if (!root.isDirectory) return emptyList()
        if (root.isNoMediaDir()) return emptyList()

        // SD1 埋点：关掉打点时 timing=false，下面只多一个布尔判断，不取时间戳
        val timing = Perf.enabled
        val startedNanos = if (timing) System.nanoTime() else 0L
        var sniffNanos = 0L
        var dirs = 0
        var files = 0
        var sniffed = 0

        val result = ArrayList<MediaEntry>(512)
        // stack 里放 (目录, 相对路径, 深度)
        val stack = ArrayDeque<Triple<File, String, Int>>()
        stack.addLast(Triple(root, "", 0))

        while (stack.isNotEmpty()) {
            if (shouldStop()) break
            val (dir, relative, depth) = stack.removeLast()
            dirs++
            val children = dir.listFiles() ?: continue

            for (child in children) {
                if (shouldStop()) break
                val name = child.name
                if (name.startsWith(".")) continue

                if (child.isDirectory) {
                    if (isSymlink(child)) continue
                    if (isBlockedDir(relative, name)) continue
                    if (depth >= MAX_DEPTH) continue
                    if (child.isNoMediaDir()) continue
                    val childRelative = if (relative.isEmpty()) name else "$relative/$name"
                    stack.addLast(Triple(child, childRelative, depth + 1))
                } else {
                    val namedImage = FormatSniffer.looksLikeImageByName(name)
                    val namedVideo = !namedImage && FormatSniffer.looksLikeVideoByName(name)
                    if (!namedImage && !namedVideo) continue
                    if (child.length() <= 0L) continue
                    files++
                    val kind = if (timing) {
                        val sniffStart = System.nanoTime()
                        val sniffedKind = FormatSniffer.sniff(child)
                        sniffNanos += System.nanoTime() - sniffStart
                        sniffed++
                        sniffedKind
                    } else {
                        FormatSniffer.sniff(child)
                    }
                    if (kind == FormatSniffer.Kind.UNKNOWN) continue
                    result.add(
                        MediaEntry(
                            volumeId = volume.id,
                            folderPath = relative,
                            ref = child.absolutePath,
                            modified = child.lastModified() / 1000L,
                            size = child.length(),
                            mimeType = null,
                            isVideo = kind.isVideo,
                            durationMs = 0L, // 卡上不读时长，见类注释
                        ),
                    )
                }
            }
        }

        val videos = result.count { it.isVideo }
        Lg.i(
            "P2Perf directScan volume=${volume.id} images=${result.size - videos} " +
                "videos=$videos root=${volume.rootPath}",
        )
        if (timing) {
            val totalMs = (System.nanoTime() - startedNanos) / 1_000_000L
            val sniffMs = sniffNanos / 1_000_000L
            // walk = 遍历 + readdir + stat 的总时间（嗅探已单独计时，从总时间里扣掉）
            val walkMs = (totalMs - sniffMs).coerceAtLeast(0L)
            val stats = ScanStats(totalMs, walkMs, sniffMs, dirs, files, sniffed)
            Perf.mark(
                "scan.stat",
                "volume" to volume.id,
                "ms" to totalMs,
                "walkMs" to walkMs,
                "sniffMs" to sniffMs,
                "dirs" to dirs,
                "files" to files,
                "sniffed" to sniffed,
            )
            onStats(stats)
        }
        return result
    }

    private fun File.isNoMediaDir(): Boolean = File(this, NOMEDIA).exists()

    private fun isSymlink(file: File): Boolean =
        runCatching { Files.isSymbolicLink(file.toPath()) }.getOrDefault(false)

    /** 只在 Android 下面挡 data / obb 两棵树；Android/media 里可能有聊天软件存的图，不挡 */
    private fun isBlockedDir(parentRelative: String, name: String): Boolean {
        val relative = if (parentRelative.isEmpty()) name else "$parentRelative/$name"
        val lower = relative.lowercase()
        return lower == "android/data" || lower.startsWith("android/data/") ||
            lower == "android/obb" || lower.startsWith("android/obb/")
    }

    companion object {
        const val MAX_DEPTH = 12
        private const val NOMEDIA = ".nomedia"
    }
}
