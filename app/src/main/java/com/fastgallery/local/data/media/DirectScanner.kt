package com.fastgallery.local.data.media

import com.fastgallery.local.core.log.Lg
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

    fun scan(volume: VolumeInfo, shouldStop: () -> Boolean = { false }): List<MediaEntry> {
        val root = File(volume.rootPath)
        if (!root.isDirectory) return emptyList()
        if (root.isNoMediaDir()) return emptyList()

        val result = ArrayList<MediaEntry>(512)
        // stack 里放 (目录, 相对路径, 深度)
        val stack = ArrayDeque<Triple<File, String, Int>>()
        stack.addLast(Triple(root, "", 0))

        while (stack.isNotEmpty()) {
            if (shouldStop()) break
            val (dir, relative, depth) = stack.removeLast()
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
                    val kind = FormatSniffer.sniff(child)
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
