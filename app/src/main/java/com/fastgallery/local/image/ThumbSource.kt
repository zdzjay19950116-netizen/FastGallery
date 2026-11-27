package com.fastgallery.local.image

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.util.Size
import com.fastgallery.local.core.log.Lg
import java.io.File

/**
 * SD5：网格缩略图的"解码源"，**解码顺序写死**（计划书 §4.5 第 1 条，与 [FastImageLoader] 的解码器顺序同理）：
 *
 * 1. 系统缩略图：`thumbUri`（卡卷 MediaStore 行）或 `content://` ref → `loadThumbnail`。
 *    系统已经解好的小图，不用我们读原文件，是最快的一条。
 * 2. JPEG 内嵌缩略图：`ExifInterface.getThumbnail()` 只读 APP1 段的 20–60KB。
 *    短边 < target × 2/3 时太糊，**不许用**，直接落到 ③。
 * 3. `ImageDecoder` 按目标边长降采样（顺带处理 EXIF 方向、AVIF/HEIC）。
 * 4. `BitmapFactory inSampleSize` 兜底（BMP / 超大图 / ImageDecoder 解不动的）。
 *
 * 视频：① 系统缩略图 → `MediaMetadataRetriever` 抽帧（[VideoFrames]，并发由调用方限定为 1）。
 *
 * 每张图回报走了哪条路径（[Path]），网格验收要拿 ①②③④ 的占比说话（没有分母的"变快了"不算数）。
 *
 * SD6 只加了一点：[decode] 的 [coarseEmbedded]。文件夹页"先用 refs[0] 铺满整卡"那一段
 * 目标边长是 2×格子宽，内嵌缩略图按 2/3 的清晰度门槛一定被拒，只能落到 ③ 整文件解码（86ms 起），
 * 首帧 ≤50ms 就成了空话。这一档允许"粗一点"只是为了先把颜色铺上去，**四宫格那一档照旧走严格判据**，
 * 网格（`ThumbnailLoader`）也一个字没动。
 */
class ThumbSource(context: Context) {

    private val appContext = context.applicationContext
    private val resolver = appContext.contentResolver

    enum class Path(val label: String) {
        SYSTEM("system"),
        EXIF("exif"),
        IMAGE_DECODER("imageDecoder"),
        BITMAP_FACTORY("bitmapFactory"),
        VIDEO("video"),
        NONE("none"),
    }

    data class Result(val bitmap: Bitmap?, val path: Path)

    /**
     * [coarseEmbedded] 只给文件夹页"单图铺满整卡"那一档用：允许清晰度不达标的内嵌缩略图，
     * 换"只读 APP1 的 20–60KB、几毫秒出图"。默认 false，网格与四宫格的口径与 SD5 完全一致。
     *
     * [lastResortFullDecode] 关掉 ④ `BitmapFactory` 兜底，只给封面用。理由是本机实测：
     * `static_avif_10bpc.avif` 在 ③ 失败后落到 ④ 要 **跑满 2 秒才返回 null**，
     * 而那 2 秒占着卡上仅有的 2 个封面名额，整屏其他卡片一起卡住。
     * 网格不关（一格白块比一格慢更糟），封面是 300px 的小图，白块和慢图之间选"快"。
     */
    fun decode(
        request: ThumbRequest,
        targetPx: Int,
        coarseEmbedded: Boolean = false,
        lastResortFullDecode: Boolean = true,
    ): Result {
        if (targetPx <= 0) return Result(null, Path.NONE)

        // ① 系统缩略图：thumbUri 优先，内置卷的 content:// ref 等价（它本来就是 MediaStore URI）
        systemThumbnailUri(request)?.let { uri ->
            val system = loadSystemThumbnail(uri, targetPx)
            if (system != null) return Result(system, Path.SYSTEM)
        }

        if (request.isVideo) {
            // 卡上视频：系统没有缩略图就只能抽帧；[VideoFrames] 内部对 content:// 也会先试一次 loadThumbnail
            val frame = VideoFrames.cover(appContext, request.ref, targetPx)
            return Result(frame, if (frame != null) Path.VIDEO else Path.NONE)
        }

        // ② JPEG 内嵌缩略图（只对本地文件；content:// 读不到磁盘路径）
        if (!request.ref.startsWith("content://") && looksLikeJpeg(request.name)) {
            val embedded = embeddedJpegThumbnail(request.ref, targetPx, coarseEmbedded)
            if (embedded != null) return Result(embedded, Path.EXIF)
        }

        if (request.ref.startsWith("content://")) {
            // 内置卷走到这里说明系统缩略图拿不到，又没有磁盘路径可读：交给占位，不硬撑
            return Result(null, Path.NONE)
        }

        // ③ ImageDecoder 降采样
        val file = File(request.ref)
        if (!file.isFile) return Result(null, Path.NONE)
        decodeWithImageDecoder(file, targetPx)?.let { return Result(it, Path.IMAGE_DECODER) }

        // ④ BitmapFactory 兜底（封面关掉：见 [lastResortFullDecode] 的注释）
        if (!lastResortFullDecode) return Result(null, Path.IMAGE_DECODER)
        return Result(decodeWithBitmapFactory(file, targetPx), Path.BITMAP_FACTORY)
    }

    private fun systemThumbnailUri(request: ThumbRequest): Uri? {
        val uri = request.thumbUri?.takeIf { it.isNotBlank() }
            ?: request.ref.takeIf { it.startsWith("content://") }
        return uri?.let { runCatching { Uri.parse(it) }.getOrNull() }
    }

    private fun loadSystemThumbnail(uri: Uri, targetPx: Int): Bitmap? = try {
        val raw = resolver.loadThumbnail(uri, Size(targetPx, targetPx), null)
        // loadThumbnail 可能返回 HARDWARE 位图，后续写 L2 需要能读像素
        if (raw.config == Bitmap.Config.HARDWARE) raw.copy(Bitmap.Config.ARGB_8888, false) else raw
    } catch (t: Throwable) {
        // thumbUri 失效（重扫后 _id 变）在计划书 §7 的风险表里：catch 后回退文件路径解码，不崩
        Lg.w("thumb system failed uri=$uri ${t.message}")
        null
    }

    /**
     * JPEG 内嵌缩略图。ExifInterface 只解析头部，不需要把 3.5MB 的原图读进内存。
     *
     * 方向必须还原：相机竖拍时 IFD1 里的小图是**未旋转**的，直接铺格会出现"横着的竖拍照片"。
     */
    private fun embeddedJpegThumbnail(path: String, targetPx: Int, coarse: Boolean): Bitmap? = try {
        val exif = ExifInterface(path)
        val bytes = exif.getThumbnail()
        if (bytes == null || bytes.isEmpty()) {
            null
        } else {
            val orientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            decodeEmbedded(bytes, targetPx, coarse)?.let { rotate(it, orientation) }
        }
    } catch (t: Throwable) {
        Lg.w("thumb exif failed path=$path ${t.message}")
        null
    }

    private fun decodeEmbedded(bytes: ByteArray, targetPx: Int, coarse: Boolean): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val shortSide = minOf(bounds.outWidth, bounds.outHeight)
        if (shortSide <= 0) return null
        // 严格档才要"够清楚"；coarse 档只要求能解出图（先用颜色铺上，四宫格随后替换）
        if (!coarse && !acceptsEmbedded(shortSide, targetPx)) return null
        var sample = 1
        while (shortSide / (sample * 2) >= targetPx) sample *= 2
        val decoded = BitmapFactory.decodeByteArray(
            bytes,
            0,
            bytes.size,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            },
        ) ?: return null
        return scaleToShortSide(decoded, targetPx)
    }

    /** 内嵌缩略图通常比格子大（320×240 对 160px 的 phase1），缩到"短边 = 目标边长"再铺格 */
    private fun scaleToShortSide(bitmap: Bitmap, targetPx: Int): Bitmap {
        val shortSide = minOf(bitmap.width, bitmap.height)
        if (shortSide <= targetPx || shortSide <= 0) return bitmap
        val scale = targetPx.toFloat() / shortSide.toFloat()
        val width = (bitmap.width * scale).toInt().coerceAtLeast(1)
        val height = (bitmap.height * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, width, height, true)
    }

    private fun rotate(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }
            else -> return bitmap
        }
        return try {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        } catch (oom: OutOfMemoryError) {
            Lg.e("thumb exif rotate OOM w=${bitmap.width} h=${bitmap.height}")
            bitmap
        }
    }

    private fun decodeWithImageDecoder(file: File, targetPx: Int): Bitmap? = try {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
            val width = info.size.width.coerceAtLeast(1)
            val height = info.size.height.coerceAtLeast(1)
            val scale = targetPx.toFloat() / minOf(width, height).toFloat()
            decoder.setTargetSize(
                (width * scale).toInt().coerceAtLeast(1),
                (height * scale).toInt().coerceAtLeast(1),
            )
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.isMutableRequired = false
        }
    } catch (t: Throwable) {
        null
    }

    private fun decodeWithBitmapFactory(file: File, targetPx: Int): Bitmap? = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            null
        } else {
            var sample = 1
            while (minOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= targetPx) {
                sample *= 2
            }
            BitmapFactory.decodeFile(
                file.absolutePath,
                BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                },
            )
        }
    } catch (oom: OutOfMemoryError) {
        Lg.e("thumb OOM path=${file.absolutePath} px=$targetPx")
        null
    }

    companion object {

        /**
         * 内嵌缩略图够不够清楚（纯函数，单测钉住）：**短边 ≥ target × 2/3** 才用。
         * 计划书原话是"短边 ≥ target/1.5"，写成乘法比较是同一个判据，避免浮点与取整误差。
         */
        fun acceptsEmbedded(shortSide: Int, targetPx: Int): Boolean =
            shortSide > 0 && targetPx > 0 && shortSide.toLong() * 3L >= targetPx.toLong() * 2L

        /** 只有 JPEG 有 IFD1 内嵌缩略图；扩展名与 MIME 任一命中即可（两个都不带时返回 false） */
        fun looksLikeJpeg(name: String, mimeType: String? = null): Boolean {
            if (mimeType == "image/jpeg" || mimeType == "image/jpg") return true
            val extension = name.substringAfterLast('.', "").lowercase()
            return extension == "jpg" || extension == "jpeg" || extension == "jpe"
        }
    }
}
