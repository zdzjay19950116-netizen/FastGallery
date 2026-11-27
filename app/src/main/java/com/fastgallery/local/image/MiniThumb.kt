package com.fastgallery.local.image

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import com.fastgallery.local.data.db.MiniThumbEntity
import java.io.ByteArrayOutputStream

/**
 * SD7：目录级 96px 微型缩略图（用户拍板选 B，计划书 SD7「MiniThumb」）。
 *
 * 它不是给网格用的，也不是给四宫格用的 —— 唯一用途是**文件夹页"整卡铺满"那一帧（phase1）**：
 * 内存/磁盘都没有成品封面时，不必再读一次 SD 卡解一张 646px 的图，直接从库里取 2KB 的 blob
 * 解成 96px（≈0.2–0.5ms）交给 ImageView 放大铺满，随后四宫格照常替换。
 *
 * 与 SD6 的口径关系：
 * - 96px 只是**过渡帧**，永远进 `m#` 独立内存档（6MB），不进 24MB 的成品 L1、**不写磁盘**，
 *   所以不会和 323px 的四宫格互相污染（SD6 交接 §3.1 的要求）；
 * - 生成侧只解码**每个目录第一张封面**（1500 个目录 = 1500 次，而不是 4 万次）。
 */
object MiniThumb {

    /** 覆盖 323px 卡片时放大 3.4 倍，糊，但只是"停手后 ~200ms 内"的过渡帧 */
    const val TARGET_PX = 96

    /** WebP 有损质量：96px 下 70 已经看不出块，体积约 1.5–3KB */
    private const val QUALITY = 70

    /** 编码：等比缩到长边 ≤ [TARGET_PX]，压成 WebP。失败返回 null（不抛，生成侧直接跳过这个目录） */
    fun encode(source: Bitmap): ByteArray? {
        val scaled = try {
            scaleToTarget(source)
        } catch (oom: OutOfMemoryError) {
            return null
        } catch (t: Throwable) {
            return null
        }
        return try {
            ByteArrayOutputStream().use { out ->
                if (!scaled.compress(Bitmap.CompressFormat.WEBP_LOSSY, QUALITY, out)) return null
                out.toByteArray()
            }
        } catch (oom: OutOfMemoryError) {
            null
        } catch (t: Throwable) {
            null
        } finally {
            if (scaled !== source) scaled.recycle()
        }
    }

    /** 解码：RGB_565 就够（过渡帧 + 无透明需求），96×96 只占 18KB */
    fun decode(bytes: ByteArray): Bitmap? = try {
        BitmapFactory.decodeByteArray(
            bytes,
            0,
            bytes.size,
            BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 },
        )
    } catch (oom: OutOfMemoryError) {
        null
    } catch (t: Throwable) {
        null
    }

    private fun scaleToTarget(source: Bitmap): Bitmap {
        val longest = maxOf(source.width, source.height)
        if (longest <= TARGET_PX) return source
        val ratio = TARGET_PX.toFloat() / longest
        val width = (source.width * ratio).toInt().coerceAtLeast(1)
        val height = (source.height * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(source, width, height, true)
    }
}

/**
 * SD7：`mini_thumb` 的内存副本（按目录键 `volumeId|path` 索引）。
 *
 * 为什么要在内存里放一份：文件夹页 bind 是主线程，**不能查库**（Room 查询要走 IO）；
 * 1500 行 / 3–5MB 在 `bootstrap` 时一次读进来，之后 bind 只是一次哈希查表。
 *
 * 预算 6MB（约 1500–3000 个目录的 blob），LRU 淘汰；超出预算的目录退回到 SD6 的原有路径
 * （读卡解一张），等价于"没这个功能"，不会出错。
 */
class MiniThumbStore(private val budgetKb: Int = DEFAULT_BUDGET_KB) {

    /** `srcModified` 一起存：目录换过图（`latestModified` 变了）就判过期，宁可不显示也别贴旧图 */
    class Entry(val bytes: ByteArray, val srcModified: Long)

    private val cache = object : LruCache<String, Entry>(budgetKb) {
        override fun sizeOf(key: String, value: Entry): Int = maxOf(1, value.bytes.size / 1024)
    }

    fun key(volumeId: String, path: String): String = "$volumeId|$path"

    /** bootstrap 时整表灌入（调用方在 IO 线程） */
    fun load(rows: List<MiniThumbEntity>) {
        rows.forEach { put(it) }
    }

    fun put(entity: MiniThumbEntity) {
        if (entity.volumeId.isBlank()) return
        cache.put(key(entity.volumeId, entity.path), Entry(entity.bytes, entity.srcModified))
    }

    /**
     * bind 时取：卷或目录为空（"全部照片"卡片）直接 null；
     * [modified] 与生成时不一致（目录已变更）也返回 null，交给原路径去解新图。
     */
    fun get(volumeId: String, path: String, modified: Long): ByteArray? {
        if (volumeId.isBlank()) return null
        val entry = cache.get(key(volumeId, path)) ?: return null
        return if (entry.srcModified == modified) entry.bytes else null
    }

    fun remove(volumeId: String, path: String) {
        cache.remove(key(volumeId, path))
    }

    fun removeVolume(volumeId: String) {
        val prefix = "$volumeId|"
        cache.snapshot().keys.filter { it.startsWith(prefix) }.forEach { cache.remove(it) }
    }

    fun clear() = cache.evictAll()

    fun statsLine(): String = buildString {
        append("miniStats count=").append(cache.size())
        append(" kb=").append(cache.snapshot().values.sumOf { maxOf(1, it.bytes.size / 1024) })
        append(" budgetKb=").append(budgetKb)
    }

    companion object {
        /** 1500 目录 × 2–3KB ≈ 3–5MB，留一倍余量 */
        const val DEFAULT_BUDGET_KB = 6 * 1024
    }
}
