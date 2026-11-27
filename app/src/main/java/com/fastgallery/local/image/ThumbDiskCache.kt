package com.fastgallery.local.image

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.fastgallery.local.core.log.Lg
import java.io.File
import java.io.FileOutputStream

/**
 * 缩略图二级缓存（L2，§6.1）：`cacheDir/thumbs` 下自己写"解码后的缩略图文件"。
 *
 * 为什么不复用 Coil 的磁盘缓存：它存的是原始响应流，对 content:// 缩略图没有意义；
 * 只有"已经解码、尺寸正好是列宽"的成品文件，才能让第二次启动是毫秒级。
 *
 * 一律落在内置存储，绝不写 SD 卡（卡上随机写几 MB/s，写缓存会把浏览拖垮）。
 * 容量 512MB（SD5 从 300MB 上调；phase1 的小图放在 `cacheDir/thumbs_small`，单独 30MB），
 * LRU 淘汰，进程内维护访问顺序；首次使用扫一遍目录建立索引。
 *
 * SD5 新增 [setPinned]：当前目录的前若干张钉住，trim 时跳过 —— 不然 4 万张的库里
 * "刚看过的这一屏"永远是最旧的一条，翻回去就得重解。
 */
class ThumbDiskCache(
    private val dir: File,
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
) {

    private val lock = Any()

    /** accessOrder = true：get/put 都会把条目挪到队尾，淘汰时从队头开始删 */
    private val entries = LinkedHashMap<String, Long>(64, 0.75f, true)
    private var totalBytes = 0L
    private var indexed = false

    /** 钉住的文件名（当前目录前若干张）；trim 跳过它们，但总量仍受 [maxBytes] 约束 */
    private val pinned = HashSet<String>()

    /** 命中返回位图，未命中返回 null（调用方继续走解码链） */
    fun read(name: String): Bitmap? {
        val file = synchronized(lock) {
            ensureIndexLocked()
            val file = File(dir, name)
            if (!file.isFile || file.length() <= 0L) {
                entries.remove(name)
                return null
            }
            entries[name] = file.length()
            file
        }
        return try {
            BitmapFactory.decodeFile(file.absolutePath)
        } catch (t: Throwable) {
            Lg.w("thumb l2 decode failed name=$name ${t.message}")
            null
        }
    }

    /** 写盘；失败不影响主流程（下一屏重新解码即可） */
    fun write(name: String, bitmap: Bitmap) {
        synchronized(lock) {
            ensureIndexLocked()
            val tmp = File(dir, "$name.tmp")
            val ok = try {
                FileOutputStream(tmp).use { out ->
                    bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, QUALITY, out)
                }
            } catch (t: Throwable) {
                Lg.w("thumb l2 write failed name=$name ${t.message}")
                false
            }
            if (!ok) {
                tmp.delete()
                return
            }
            val target = File(dir, name)
            val previous = entries[name]
            if (previous != null) totalBytes -= previous
            if (!tmp.renameTo(target)) {
                // 同目录 rename 一般不会失败；失败就退化成覆盖写
                runCatching { tmp.copyTo(target, overwrite = true) }
                tmp.delete()
            }
            val size = target.length()
            entries[name] = size
            totalBytes += size
            trimLocked()
        }
    }

    fun sizeBytes(): Long = synchronized(lock) { totalBytes }

    fun entryCount(): Int = synchronized(lock) {
        ensureIndexLocked()
        entries.size
    }

    /**
     * SD5：钉住一批文件（当前目录前 200 条的精解图）。trim 时跳过，别的条目照常按 LRU 淘汰。
     *
     * 只改淘汰顺序，**不改容量上限**：切目录时用新集合整体替换，旧的自然回收。
     */
    fun setPinned(names: Collection<String>) {
        synchronized(lock) {
            pinned.clear()
            pinned.addAll(names)
        }
    }

    fun pinnedCount(): Int = synchronized(lock) { pinned.size }

    fun clear() {
        synchronized(lock) {
            dir.listFiles()?.forEach { runCatching { it.delete() } }
            entries.clear()
            pinned.clear()
            totalBytes = 0L
            indexed = true
            Lg.i("thumb l2 cleared")
        }
    }

    private fun ensureIndexLocked() {
        if (indexed) return
        indexed = true
        runCatching { dir.mkdirs() }
        val files = dir.listFiles() ?: return
        for (file in files) {
            if (!file.isFile) continue
            if (file.name.endsWith(SUFFIX_TMP)) {
                file.delete()
                continue
            }
            entries[file.name] = file.length()
            totalBytes += file.length()
        }
        trimLocked()
        Lg.i("P3Perf thumbL2 index files=${entries.size} sizeMb=${totalBytes / 1024 / 1024}")
    }

    /** 超限先削到 90%，避免每次写入都触发淘汰；钉住的条目跳过（但迭代器仍会走完，不会死循环） */
    private fun trimLocked() {
        if (totalBytes <= maxBytes) return
        val target = (maxBytes * TRIM_RATIO).toLong()
        val iterator = entries.entries.iterator()
        while (totalBytes > target && iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key in pinned) continue
            runCatching { File(dir, entry.key).delete() }
            totalBytes -= entry.value
            iterator.remove()
        }
        Lg.i("P3Perf thumbL2 trim files=${entries.size} sizeMb=${totalBytes / 1024 / 1024} pinned=${pinned.size}")
    }

    companion object {
        /** SD5：300MB → 512MB（3 万张 × 2 档尺寸里，列宽精解那一档要留得下更多） */
        const val DEFAULT_MAX_BYTES = 512L * 1024 * 1024
        private const val QUALITY = 80
        private const val TRIM_RATIO = 0.9
        private const val SUFFIX_TMP = ".tmp"
    }
}
