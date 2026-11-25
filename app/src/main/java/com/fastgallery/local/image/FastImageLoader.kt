package com.fastgallery.local.image

import android.content.Context
import android.os.Build
import coil3.ImageLoader
import coil3.gif.AnimatedImageDecoder
import coil3.gif.GifDecoder
import com.github.awxkee.avifcoil.decoder.HeifDecoder
import com.github.awxkee.avifcoil.decoder.animation.AnimatedAvifDecoder

/**
 * 全局唯一的 ImageLoader 构建入口。解码器顺序是写死的，不要随意调整：
 *
 * 1. AnimatedAvifDecoder —— 认 ftypavif / ftypavis；多帧时返回可播的 AnimatedDrawable，
 *    单帧时退化成 BitmapDrawable。必须在 HeifDecoder 之前注册，否则动图 AVIF 会被当成静图。
 * 2. HeifDecoder —— 认 ftypavif / ftypavis / ftypheic / ftypheix / ftypmif1 等，
 *    兜住静态 AVIF、HEIC 以及系统解不动的 10bit 图。
 * 3. GifDecoder —— GIF。
 * 4. AnimatedImageDecoder —— 动图 WebP（走系统 ImageDecoder，API 28+）。
 *
 * APNG 不在这里：APNG4Android 的 APNGDrawable 需要自己持有生命周期（见 FormatLabActivity）。
 */
object FastImageLoader {

    fun create(context: Context): ImageLoader = ImageLoader.Builder(context)
        .components {
            add(AnimatedAvifDecoder.Factory())
            add(HeifDecoder.Factory())
            add(GifDecoder.Factory())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                add(AnimatedImageDecoder.Factory())
            }
        }
        .build()
}
