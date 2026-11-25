package com.fastgallery.local.formatlab

import android.graphics.drawable.Animatable
import android.os.Build
import android.os.Bundle
import coil3.load
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import com.fastgallery.local.databinding.ActivityFormatLabBinding
import com.fastgallery.local.databinding.ItemFormatSampleBinding
import com.github.penfeizhou.animation.apng.APNGDrawable
import androidx.appcompat.app.AppCompatActivity

/**
 * P1 的格式验证页：只验证"能不能解码、动图能不能播"，不承载任何业务。
 * 放在 debug 源集里，release 包不会包含它和样图。
 */
class FormatLabActivity : AppCompatActivity() {

    private data class Sample(
        val title: String,
        val asset: String,
        val decoder: String,
        val isApng: Boolean = false,
    )

    private val samples = listOf(
        Sample("静态 AVIF", "samples/static_avif.avif", "avif-coder · HeifDecoder"),
        Sample("静态 AVIF（10bit 高位深）", "samples/static_avif_10bpc.avif", "avif-coder · HeifDecoder"),
        Sample("动图 WebP", "samples/anim_webp.webp", "coil-gif · AnimatedImageDecoder"),
        Sample("动图 AVIF", "samples/anim_avif.avif", "avif-coder · AnimatedAvifDecoder"),
        Sample("APNG", "samples/anim_apng.png", "APNG4Android · APNGDrawable", isApng = true),
        Sample("HEIC", "samples/static_heic.heic", "avif-coder · HeifDecoder"),
    )

    private lateinit var binding: ActivityFormatLabBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityFormatLabBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.header.text = "${getString(com.fastgallery.local.R.string.app_name)} · P1 格式验证 · API ${Build.VERSION.SDK_INT}"
        samples.forEach(::addRow)
    }

    private fun addRow(sample: Sample) {
        val row = ItemFormatSampleBinding.inflate(layoutInflater, binding.container, false)
        row.title.text = sample.title
        row.status.text = "加载中…（${sample.decoder}）"
        binding.container.addView(row.root)

        // 动图点一下暂停/继续，用来确认它真的在播而不是一张首帧
        row.image.setOnClickListener { v ->
            val d = (v as android.widget.ImageView).drawable as? Animatable ?: return@setOnClickListener
            if (d.isRunning) d.stop() else d.start()
        }

        if (sample.isApng) loadApng(sample, row) else loadWithCoil(sample, row)
    }

    private fun loadWithCoil(sample: Sample, row: ItemFormatSampleBinding) {
        row.image.load("file:///android_asset/${sample.asset}") {
            allowHardware(false)
            listener(
                object : ImageRequest.Listener {
                    override fun onSuccess(request: ImageRequest, result: SuccessResult) {
                        val image = result.image
                        row.status.text = "✅ 解码成功 ${image.width}×${image.height}｜data=${result.dataSource}｜动图=${!image.shareable}"
                        android.util.Log.i(
                            "FormatLab",
                            "OK ${sample.title} ${image.width}x${image.height} data=${result.dataSource} anim=${!image.shareable}",
                        )
                    }

                    override fun onError(request: ImageRequest, result: ErrorResult) {
                        row.status.text = "❌ 解码失败：${result.throwable.message ?: result.throwable::class.java.simpleName}"
                        android.util.Log.e("FormatLab", "FAIL ${sample.title} ${result.throwable}")
                    }
                },
            )
        }
    }

    private fun loadApng(sample: Sample, row: ItemFormatSampleBinding) {
        runCatching {
            APNGDrawable.fromAsset(this, sample.asset).apply {
                setLoopLimit(0)
                setAutoPlay(true)
            }
        }.onSuccess { d ->
            row.image.setImageDrawable(d)
            d.start()
            row.status.text = "✅ 解码成功 ${d.intrinsicWidth}×${d.intrinsicHeight}｜动图=true"
            android.util.Log.i("FormatLab", "OK ${sample.title} ${d.intrinsicWidth}x${d.intrinsicHeight} anim=true")
        }.onFailure { e ->
            row.status.text = "❌ 解码失败：${e.message ?: e::class.java.simpleName}"
            android.util.Log.e("FormatLab", "FAIL ${sample.title} $e")
        }
    }
}
