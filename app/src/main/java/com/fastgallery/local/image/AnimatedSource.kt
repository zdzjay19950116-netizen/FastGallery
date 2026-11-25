package com.fastgallery.local.image

import android.content.Context
import android.graphics.drawable.Drawable
import android.net.Uri
import com.fastgallery.local.core.log.Lg
import com.fastgallery.local.data.media.MediaItem
import com.github.penfeizhou.animation.apng.APNGDrawable
import com.github.penfeizhou.animation.loader.StreamLoader
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import kotlin.math.max

/**
 * 动图识别与构建（§7.1 / §7.4）。
 *
 * 分两套：
 * - **APNG** 系统 `ImageDecoder` 不支持，必须走 APNG4Android 的 [APNGDrawable]（3.0.5 只给了
 *   `fromAsset/fromFile/fromResource`，读不了 `content://`，所以这里自建 [StreamLoader] 子类）。
 * - **GIF / 动图 WebP / 动图 AVIF** 交给 P1 已验证过的全局 `ImageLoader`
 *   （`AnimatedAvifDecoder` / `GifDecoder` / `AnimatedImageDecoder`），拿回来是实现了 `Animatable` 的 Drawable。
 *
 * 识别只看文件头几十 KB，不整文件扫：网格里不放动图，只有查看器打开时才做一次。
 * 判错的代价是"动图当静图显示"，不会崩，所以宁可判定从严（拿不准就当静图）。
 */
class AnimatedSource(private val context: Context) {

    enum class Kind(val label: String) {
        NONE(""),
        APNG("APNG"),
        GIF("GIF"),
        WEBP("WEBP"),
        AVIF("AVIF"),
    }

    /**
     * 判定是否动图。会读文件头，**必须在 IO 线程调用**。
     */
    fun kindOf(item: MediaItem): Kind {
        val extension = item.name.substringAfterLast('.', "").lowercase()
        val mime = item.mimeType?.lowercase()
        return when {
            extension == "gif" || mime == "image/gif" -> Kind.GIF
            extension == "webp" || mime == "image/webp" ->
                if (containsAscii(item, "ANIM")) Kind.WEBP else Kind.NONE
            extension == "avif" || mime == "image/avif" ->
                if (containsAscii(item, "ftypavis") || containsAscii(item, "avis")) Kind.AVIF else Kind.NONE
            extension == "png" || extension == "apng" || mime == "image/png" ->
                if (containsAscii(item, "acTL")) Kind.APNG else Kind.NONE
            else -> Kind.NONE
        }
    }

    /**
     * 构建可播放的 APNG。失败返回 null，由调用方退回静图。
     * [maxEdge] 是解码后的长边上限，超大 APNG 先在解码器里降采样，别一张图吃掉半屏内存。
     */
    fun createApng(item: MediaItem, maxEdge: Int): Drawable? {
        return runCatching {
            val drawable = APNGDrawable(
                object : StreamLoader() {
                    // APNG 每一帧都要 mark/reset 回读同一个流，content:// 拿到的流不支持 mark，
                    // 直接交出去会抛 "mark/reset not supported"、整页黑屏，所以先整块读进内存
                    override fun getInputStream(): InputStream {
                        val raw = openMediaStream(context, item)
                            ?: throw IOException("open failed: ${item.ref}")
                        val bytes = raw.use { it.readBytes() }
                        return ByteArrayInputStream(bytes)
                    }
                },
            )
            drawable.setLoopLimit(0)
            drawable.setAutoPlay(true)
            val width = drawable.intrinsicWidth
            val height = drawable.intrinsicHeight
            val longSide = max(width, height)
            if (maxEdge > 0 && longSide > maxEdge) {
                val ratio = maxEdge.toFloat() / longSide
                drawable.frameSeqDecoder.setDesiredSize(
                    (width * ratio).toInt().coerceAtLeast(1),
                    (height * ratio).toInt().coerceAtLeast(1),
                )
                Lg.i("P4Perf apng downsample ${width}x$height -> maxEdge=$maxEdge")
            }
            drawable
        }.onFailure { t ->
            Lg.w("apng build failed ref=${item.ref} ${t.message}")
        }.getOrNull()
    }

    private fun containsAscii(item: MediaItem, needle: String): Boolean {
        val head = readMediaHead(context, item, HEAD_BYTES) ?: return false
        return indexOfAscii(head, needle) >= 0
    }

    companion object {
        /** 动图特征（ANIM / acTL / ftypavis）都在文件头，64KB 足够 */
        private const val HEAD_BYTES = 64 * 1024
    }
}

/** 打开 media 项：内置卷走 ContentResolver，卡上直接开文件 */
internal fun openMediaStream(context: Context, item: MediaItem): InputStream? = runCatching {
    if (item.ref.startsWith("content://")) {
        context.contentResolver.openInputStream(Uri.parse(item.ref))
    } else {
        FileInputStream(File(item.ref))
    }
}.getOrNull()

/** 只读文件头，用于魔数/动图特征判定；读不满也返回已读到的部分 */
internal fun readMediaHead(context: Context, item: MediaItem, maxBytes: Int): ByteArray? {
    if (maxBytes <= 0) return null
    val stream = openMediaStream(context, item) ?: return null
    return stream.use { input ->
        val buffer = ByteArray(maxBytes)
        var read = 0
        while (read < maxBytes) {
            val count = input.read(buffer, read, maxBytes - read)
            if (count <= 0) break
            read += count
        }
        if (read <= 0) null else buffer.copyOf(read)
    }
}

private fun indexOfAscii(haystack: ByteArray, needle: String): Int {
    if (needle.isEmpty() || haystack.size < needle.length) return -1
    val bytes = needle.toByteArray(Charsets.US_ASCII)
    val limit = haystack.size - bytes.size
    outer@ for (start in 0..limit) {
        for (index in bytes.indices) {
            if (haystack[start + index] != bytes[index]) continue@outer
        }
        return start
    }
    return -1
}
