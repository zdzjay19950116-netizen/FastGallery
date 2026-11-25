package com.fastgallery.local.image

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 查看器的解码尺寸规划（§7.3 大图保护）。
 *
 * 三条硬规矩，全部写在这里，别散到 UI：
 * 1. 目标尺寸只跟屏幕走：先把图装进「屏幕宽 × scale / 屏幕高 × scale」这个框，**永远不按原图尺寸解**；
 * 2. 装进框之后再压一道**像素预算**（[MAX_DECODE_PIXELS]），保证单张永远不超过几十 MB；
 * 3. 源图超过 1 亿像素或单边超过 8000 时打 `guarded` 标记；OOM 后按 [Target.downscaled] 减半重试。
 *
 * 这里只有纯函数与整型运算，没有 Android 类型，可以直接 JVM 单测。
 */
object ViewerDecodePlan {

    /** 1 亿像素：超过这个量级先保住不崩（§7.3） */
    const val MAX_SAFE_PIXELS: Long = 100_000_000L

    /** 单边超过这个值也视为超大图（全景、扫描件常见） */
    const val HUGE_EDGE: Int = 8000

    /** 单张解码结果的像素上限：8 MP ≈ ARGB_8888 的 32MB，是 4 张 LRU 能扛住的上界 */
    const val MAX_DECODE_PIXELS: Long = 8_000_000L

    /** 首次 + 两次降级，之后给占位 */
    const val MAX_ATTEMPTS: Int = 3

    private const val MIN_TARGET = 64
    private const val FALLBACK_SCREEN_W = 1080
    private const val FALLBACK_SCREEN_H = 1920

    /**
     * @param sourceWidth/sourceHeight 源图尺寸；读不到（AVIF/HEIC 也不给）时传 0
     * @param scaleFactor 相对屏幕的倍数：当前页 2.0，相邻预加载 1.0
     */
    data class Target(
        val width: Int,
        val height: Int,
        val sampleSize: Int,
        val attempt: Int = 1,
        val guarded: Boolean = false,
    ) {
        val pixels: Long get() = width.toLong() * height.toLong()

        /** OOM 之后的下一档；次数用尽返回 null */
        fun downscaled(): Target? {
            if (attempt >= MAX_ATTEMPTS) return null
            return Target(
                width = max(MIN_TARGET, width / 2),
                height = max(MIN_TARGET, height / 2),
                sampleSize = (sampleSize * 2).coerceAtLeast(2),
                attempt = attempt + 1,
                guarded = true,
            )
        }
    }

    fun plan(
        sourceWidth: Int,
        sourceHeight: Int,
        screenWidth: Int,
        screenHeight: Int,
        scaleFactor: Float,
    ): Target {
        val safeScreenW = if (screenWidth > 1) screenWidth else FALLBACK_SCREEN_W
        val safeScreenH = if (screenHeight > 1) screenHeight else FALLBACK_SCREEN_H
        val factor = if (scaleFactor > 0f) scaleFactor else 1f
        val boxWidth = (safeScreenW * factor).toInt().coerceAtLeast(MIN_TARGET)
        val boxHeight = (safeScreenH * factor).toInt().coerceAtLeast(MIN_TARGET)

        val sourceKnown = sourceWidth > 0 && sourceHeight > 0
        if (!sourceKnown) {
            // 尺寸未知（AVIF/HEIC 常见）：直接给框，让解码器按比例装进去
            val (width, height) = clampToPixelBudget(boxWidth, boxHeight)
            return Target(width, height, sampleSize = 1, attempt = 1, guarded = false)
        }

        val sourceLong = max(sourceWidth, sourceHeight)
        val sourcePixels = sourceWidth.toLong() * sourceHeight.toLong()
        val guarded = sourcePixels > MAX_SAFE_PIXELS || sourceLong > HUGE_EDGE

        // 等比装进框里；原图本来就更小则原样保留（不放大，省一次无意义插值）
        val ratio = min(
            boxWidth.toFloat() / sourceWidth,
            boxHeight.toFloat() / sourceHeight,
        )
        val width = if (ratio >= 1f) sourceWidth else (sourceWidth * ratio).toInt().coerceAtLeast(1)
        val height = if (ratio >= 1f) sourceHeight else (sourceHeight * ratio).toInt().coerceAtLeast(1)
        val (finalWidth, finalHeight) = clampToPixelBudget(width, height)
        return Target(
            width = finalWidth,
            height = finalHeight,
            sampleSize = sampleSizeOf(sourceWidth, sourceHeight, finalWidth, finalHeight),
            attempt = 1,
            guarded = guarded,
        )
    }

    /** 超过像素预算就等比缩回来，别让 9:16 的长图在 2x 下撑爆内存 */
    fun clampToPixelBudget(width: Int, height: Int): Pair<Int, Int> {
        if (width <= 0 || height <= 0) return MIN_TARGET to MIN_TARGET
        val pixels = width.toLong() * height.toLong()
        if (pixels <= MAX_DECODE_PIXELS) return width to height
        val shrink = sqrt(MAX_DECODE_PIXELS.toDouble() / pixels.toDouble())
        return (width * shrink).toInt().coerceAtLeast(1) to (height * shrink).toInt().coerceAtLeast(1)
    }

    /** BitmapFactory 兜底用的采样率：取"缩完仍不小于目标"的最大 2 的幂 */
    fun sampleSizeOf(sourceWidth: Int, sourceHeight: Int, targetWidth: Int, targetHeight: Int): Int {
        var sample = 1
        while (sourceWidth / (sample * 2) >= targetWidth && sourceHeight / (sample * 2) >= targetHeight) {
            sample *= 2
        }
        return sample
    }
}

/**
 * 从 ISOBMFF（AVIF / HEIC）文件头里读 `ispe` 的宽高。
 *
 * 为什么需要它：`BitmapFactory` 读不出 AVIF/HEIC 的 bounds（返回 -1），
 * 而"解码前先知道多大"正是大图保护的入口。尺寸就写在 `meta/iprp/ipco/ispe` 里，
 * 通常在前几十 KB，只读文件头就够，不用整文件扫。
 *
 * 纯 ByteArray 解析，可在 JVM 单测里造一段头字节验证。
 */
object IsoBmff {

    private const val MAX_DEPTH = 6
    private const val MAX_DIMENSION = 65535

    private val CONTAINERS = setOf("meta", "iprp", "ipco", "moov", "trak", "mdia", "minf", "stbl", "dinf")

    /** full box（payload 开头多 4 字节 version/flags）：meta 与 ispe 都是 */
    private val FULL_BOX = setOf("meta", "ispe")

    fun findImageSize(bytes: ByteArray): Pair<Int, Int>? = walk(bytes, 0, bytes.size, 0)

    private fun walk(buffer: ByteArray, start: Int, end: Int, depth: Int): Pair<Int, Int>? {
        if (depth > MAX_DEPTH) return null
        var offset = start
        while (offset + 8 <= end) {
            val declared = readUInt32(buffer, offset)
            val type = readType(buffer, offset + 4)
            var headerSize = 8
            val boxSize: Long = when {
                declared == 0L -> (end - offset).toLong()
                declared == 1L -> {
                    if (offset + 16 > end) return null
                    headerSize = 16
                    readUInt64(buffer, offset + 8)
                }
                else -> declared
            }
            if (boxSize < headerSize) return null
            val boxEnd = min(end.toLong(), offset + boxSize).toInt()
            val payloadStart = offset + headerSize + if (type in FULL_BOX) 4 else 0

            if (type == "ispe") {
                if (payloadStart + 8 <= boxEnd) {
                    val width = readUInt32(buffer, payloadStart).toInt()
                    val height = readUInt32(buffer, payloadStart + 4).toInt()
                    if (width in 1..MAX_DIMENSION && height in 1..MAX_DIMENSION) return width to height
                }
            } else if (type in CONTAINERS && payloadStart < boxEnd) {
                walk(buffer, payloadStart, boxEnd, depth + 1)?.let { return it }
            }
            offset = boxEnd
        }
        return null
    }

    private fun readUInt32(buffer: ByteArray, offset: Int): Long =
        ((buffer[offset].toLong() and 0xFF) shl 24) or
            ((buffer[offset + 1].toLong() and 0xFF) shl 16) or
            ((buffer[offset + 2].toLong() and 0xFF) shl 8) or
            (buffer[offset + 3].toLong() and 0xFF)

    private fun readUInt64(buffer: ByteArray, offset: Int): Long =
        (readUInt32(buffer, offset) shl 32) or readUInt32(buffer, offset + 4)

    private fun readType(buffer: ByteArray, offset: Int): String = String(
        byteArrayOf(buffer[offset], buffer[offset + 1], buffer[offset + 2], buffer[offset + 3]),
        Charsets.US_ASCII,
    )
}
