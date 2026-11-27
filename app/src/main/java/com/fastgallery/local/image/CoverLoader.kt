package com.fastgallery.local.image

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import android.util.LruCache
import android.util.Size
import com.fastgallery.local.core.log.Lg
import com.fastgallery.local.core.perf.Perf
import com.fastgallery.local.data.media.CardIo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * 文件夹页的四宫格拼贴封面。
 *
 * 这只是"文件夹卡片封面"，不是 P3 的缩略图三级缓存：
 * - 只有内存 LRU，不落盘（300MB 磁盘缓存与列宽解码是 P3 的事）
 * - 内置卷用 loadThumbnail（系统缩略图最快）
 * - 可移动卷按 §5.5 不调 loadThumbnail，直接文件降采样解码
 */
class CoverLoader(context: Context, private val cardIo: CardIo? = null) {

    private val appContext = context.applicationContext

    private val cache = object : LruCache<String, Bitmap>(cacheSizeKb()) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }

    /** SD1：累计解码次数。滚动 1500 个目录后这个数 ≥5000，就印证了"6000 次全图解码"的假设 */
    private val decodeCount = AtomicInteger(0)

    /** 供交接/验收直接读：本轮进程内一共解了多少张封面原图 */
    fun decodedCount(): Int = decodeCount.get()

    fun clear() {
        cache.evictAll()
        Lg.i("cover cache cleared")
    }

    /** 返回拼好的 2×2 封面位图；没有任何可用图时返回 null */
    suspend fun load(refs: List<String>, cellSize: Int): Bitmap? = withContext(Dispatchers.IO) {
        if (cellSize <= 0 || refs.isEmpty()) return@withContext null
        val key = buildKey(refs, cellSize)
        cache.get(key)?.let { return@withContext it }
        // SD1：合成一段的耗时（含内部 4 次解码，解码各自另有 cover.decode）
        val started = Perf.nowMs()
        val composed = compose(refs.take(4), cellSize)
        Perf.mark(
            "cover.compose",
            "ms" to (Perf.nowMs() - started),
            "refs" to refs.size,
            "cell" to cellSize,
            "ok" to (composed != null),
        )
        if (composed != null) cache.put(key, composed)
        composed
    }

    private fun buildKey(refs: List<String>, cellSize: Int): String =
        cellSize.toString() + '#' + refs.take(4).joinToString("|")

    private suspend fun compose(refs: List<String>, cellSize: Int): Bitmap? {
        val size = cellSize * 2
        val out = try {
            Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        } catch (t: Throwable) {
            Lg.e("create cover bitmap failed", t)
            return null
        }
        val canvas = Canvas(out)
        canvas.drawColor(PLACEHOLDER_COLOR)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply { isAntiAlias = true }

        refs.forEachIndexed { index, ref ->
            val bitmap = decode(ref, cellSize) ?: return@forEachIndexed
            val left = (index % 2) * cellSize
            val top = (index / 2) * cellSize
            drawCenterCrop(canvas, bitmap, left, top, cellSize, paint)
        }
        return out
    }

    private suspend fun decode(ref: String, target: Int): Bitmap? = try {
        val started = Perf.nowMs()
        // SD4：卡上的文件（不是 content URI）解码前从统一配额取牌。
        // 本轮只装令牌：落盘缓存与滚动门控是 SD6 的活，解码方式一行没改。
        val onCard = !ref.startsWith("content://")
        val result = if (onCard && cardIo != null) {
            cardIo.with(CardIo.Kind.COVER) { decodeRaw(ref, target) }
        } else {
            decodeRaw(ref, target)
        }
        // SD1：单张解码耗时。只记 ≥20ms 的，另外每 500 张打一行累计次数（验证 6000 次假设）
        val cost = Perf.nowMs() - started
        val enablePerf = Perf.enabled
        val total = if (enablePerf) decodeCount.incrementAndGet() else 0
        if (enablePerf && (cost >= SLOW_COVER_DECODE_MS || total % COVER_DECODE_LOG_STEP == 0)) {
            Perf.mark(
                "cover.decode",
                "ms" to cost,
                "total" to total,
                "target" to target,
                "ok" to (result != null),
            )
        }
        result
    } catch (oom: OutOfMemoryError) {
        Lg.e("cover decode OOM ref=$ref")
        null
    } catch (t: Throwable) {
        Lg.w("cover decode failed ref=$ref ${t.message}")
        null
    }

    /** 真正的解码：内置卷走系统缩略图，卡上文件降采样，纯视频目录退回抽帧 */
    private fun decodeRaw(ref: String, target: Int): Bitmap? {
        val decoded = if (ref.startsWith("content://")) {
            appContext.contentResolver.loadThumbnail(Uri.parse(ref), Size(target, target), null)
        } else {
            decodeFile(ref, target)
        }
        return decoded ?: if (FormatSniffer.looksLikeVideoByName(ref)) {
            VideoFrames.cover(appContext, ref, target)
        } else {
            null
        }
    }

    private fun decodeFile(path: String, target: Int): Bitmap? {
        val file = File(path)
        if (!file.exists()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= target) {
            sample *= 2
        }
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeFile(path, options)
    }

    private fun drawCenterCrop(canvas: Canvas, bitmap: Bitmap, left: Int, top: Int, cell: Int, paint: Paint) {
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
    }
}
