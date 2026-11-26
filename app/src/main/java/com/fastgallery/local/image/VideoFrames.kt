package com.fastgallery.local.image

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Size
import com.fastgallery.local.core.log.Lg
import java.io.File

/**
 * 视频封面（§17.5 / §8）。
 *
 * 两条路径：
 * - 内置卷 content:// → 先 `loadThumbnail`（系统已为该视频生成缩略图，最快）
 * - 卡上文件 / 系统缩略图缺失 → `MediaMetadataRetriever` 抽帧（卡上的文件系统经常没索引，系统没缓存）
 *
 * 硬规矩：retriever 一定 `release()`，否则每个封面泄漏一个 fd；4K 视频先算目标尺寸再抽帧，
 * 不要 `getFrameAtTime` 原尺寸（一帧 4K 就是 12MB，滚一格就 OOM）。
 */
object VideoFrames {

    /** 返回视频封面；失败返回 null（调用方显示占位，不崩） */
    fun cover(context: Context, ref: String, targetPx: Int): Bitmap? {
        if (targetPx <= 0) return null
        return if (ref.startsWith("content://")) coverFromUri(context, Uri.parse(ref), targetPx) else coverFromFile(ref, targetPx)
    }

    private fun coverFromUri(context: Context, uri: Uri, targetPx: Int): Bitmap? {
        val system = runCatching {
            context.contentResolver.loadThumbnail(uri, Size(targetPx, targetPx), null)
        }.onFailure { Lg.w("video loadThumbnail failed uri=$uri ${it.message}") }.getOrNull()
        if (system != null) {
            return if (system.config == Bitmap.Config.HARDWARE) {
                system.copy(Bitmap.Config.ARGB_8888, false)
            } else {
                system
            }
        }
        return try {
            withRetriever(targetPx) { retriever -> retriever.setDataSource(context, uri) }
        } catch (t: Throwable) {
            Lg.w("video frame failed uri=$uri ${t.message}")
            null
        }
    }

    private fun coverFromFile(path: String, targetPx: Int): Bitmap? {
        val file = File(path)
        if (!file.isFile || file.length() <= 0L) return null
        return try {
            withRetriever(targetPx) { retriever -> retriever.setDataSource(path) }
        } catch (t: Throwable) {
            Lg.w("video frame failed path=$path ${t.message}")
            null
        }
    }

    private inline fun withRetriever(targetPx: Int, setUp: (MediaMetadataRetriever) -> Unit): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            setUp(retriever)
            val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: 0
            val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: 0
            // 竖拍视频的元数据宽高是反的（rotation=90/270），按旋转交换后再算目标尺寸
            val rotated = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull()?.rem(180) == 90
            val sourceLong = maxOf(width, height)
            val sourceShort = minOf(width, height)
            val frame = if (sourceLong > 0 && sourceShort > 0 && sourceLong > targetPx) {
                val scale = targetPx.toFloat() / sourceLong.toFloat()
                val dstLong = (sourceLong * scale).toInt().coerceAtLeast(1)
                val dstShort = (sourceShort * scale).toInt().coerceAtLeast(1)
                val dstWidth = if (rotated) dstShort else dstLong
                val dstHeight = if (rotated) dstLong else dstShort
                // minSdk 30，getScaledFrameAtTime 一定可用：抽帧时就缩放，别先拿 4K 原帧
                retriever.getScaledFrameAtTime(
                    FRAME_TIME_US,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    dstWidth,
                    dstHeight,
                )
            } else {
                scaleDown(retriever.getFrameAtTime(FRAME_TIME_US), targetPx)
            }
            frame
        } catch (oom: OutOfMemoryError) {
            Lg.e("video frame OOM targetPx=$targetPx")
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun scaleDown(frame: Bitmap?, targetPx: Int): Bitmap? {
        if (frame == null) return null
        val longSide = maxOf(frame.width, frame.height)
        if (longSide <= targetPx || longSide <= 0) return frame
        val scale = targetPx.toFloat() / longSide.toFloat()
        val width = (frame.width * scale).toInt().coerceAtLeast(1)
        val height = (frame.height * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(frame, width, height, true)
    }

    /** -1 = 取第一帧；同步帧不用逐帧解码，快得多 */
    private const val FRAME_TIME_US = -1L
}
