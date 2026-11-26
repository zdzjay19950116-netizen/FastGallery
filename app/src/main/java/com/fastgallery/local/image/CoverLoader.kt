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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 文件夹页的四宫格拼贴封面。
 *
 * 这只是"文件夹卡片封面"，不是 P3 的缩略图三级缓存：
 * - 只有内存 LRU，不落盘（300MB 磁盘缓存与列宽解码是 P3 的事）
 * - 内置卷用 loadThumbnail（系统缩略图最快）
 * - 可移动卷按 §5.5 不调 loadThumbnail，直接文件降采样解码
 */
class CoverLoader(context: Context) {

    private val appContext = context.applicationContext

    private val cache = object : LruCache<String, Bitmap>(cacheSizeKb()) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }

    fun clear() {
        cache.evictAll()
        Lg.i("cover cache cleared")
    }

    /** 返回拼好的 2×2 封面位图；没有任何可用图时返回 null */
    suspend fun load(refs: List<String>, cellSize: Int): Bitmap? = withContext(Dispatchers.IO) {
        if (cellSize <= 0 || refs.isEmpty()) return@withContext null
        val key = buildKey(refs, cellSize)
        cache.get(key)?.let { return@withContext it }
        val composed = compose(refs.take(4), cellSize)
        if (composed != null) cache.put(key, composed)
        composed
    }

    private fun buildKey(refs: List<String>, cellSize: Int): String =
        cellSize.toString() + '#' + refs.take(4).joinToString("|")

    private fun compose(refs: List<String>, cellSize: Int): Bitmap? {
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

    private fun decode(ref: String, target: Int): Bitmap? = try {
        val decoded = if (ref.startsWith("content://")) {
            appContext.contentResolver.loadThumbnail(Uri.parse(ref), Size(target, target), null)
        } else {
            decodeFile(ref, target)
        }
        // 视频封面（纯视频目录的拼贴）：系统缩略图拿不到时按扩展名走抽帧
        decoded ?: if (FormatSniffer.looksLikeVideoByName(ref)) {
            VideoFrames.cover(appContext, ref, target)
        } else {
            null
        }
    } catch (oom: OutOfMemoryError) {
        Lg.e("cover decode OOM ref=$ref")
        null
    } catch (t: Throwable) {
        Lg.w("cover decode failed ref=$ref ${t.message}")
        null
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
    }
}
