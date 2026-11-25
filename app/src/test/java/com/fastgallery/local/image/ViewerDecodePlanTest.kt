package com.fastgallery.local.image

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P4 解码规划的纯 JVM 单测：尺寸框、像素预算、OOM 降级序列、ISOBMFF 尺寸解析。
 * 这些参数一旦算错就是"看大图必崩"，所以不放进仪器测试。
 */
class ViewerDecodePlanTest {

    private val screenW = 1080
    private val screenH = 2400

    @Test
    fun `普通单反照按屏幕框降采样`() {
        val target = ViewerDecodePlan.plan(4000, 3000, screenW, screenH, 2.0f)

        // 框是 2160×4800，4:3 的图按宽受限 → 2160×1620
        assertEquals(2160, target.width)
        assertEquals(1620, target.height)
        assertEquals(1, target.sampleSize)
        assertTrue("12MP 不算超大图", !target.guarded)
    }

    @Test
    fun `超大图打标记但仍按屏幕框降采样`() {
        val target = ViewerDecodePlan.plan(12000, 9000, screenW, screenH, 2.0f)

        assertTrue("108MP 必须标记为 guarded", target.guarded)
        assertEquals(2160, target.width)
        assertEquals(1620, target.height)
        assertTrue("绝不能按原图 108MP 解码", target.pixels <= ViewerDecodePlan.MAX_DECODE_PIXELS)
    }

    @Test
    fun `尺寸未知时按屏幕框并压进像素预算`() {
        val target = ViewerDecodePlan.plan(0, 0, screenW, screenH, 2.0f)

        assertEquals(1, target.sampleSize)
        assertTrue(
            "未知尺寸也要守住 8MP 预算，实际 ${target.width}x${target.height}",
            target.pixels <= ViewerDecodePlan.MAX_DECODE_PIXELS,
        )
        val ratio = target.width.toFloat() / target.height
        assertTrue("框的比例不能被压歪太多", ratio > 0.4f && ratio < 0.5f)
    }

    @Test
    fun `比屏幕还小的图不放大`() {
        val target = ViewerDecodePlan.plan(800, 600, screenW, screenH, 2.0f)

        assertEquals(800, target.width)
        assertEquals(600, target.height)
        assertEquals(1, target.sampleSize)
    }

    @Test
    fun `OOM 降级序列最多三次`() {
        var target = ViewerDecodePlan.plan(4000, 3000, screenW, screenH, 2.0f)
        assertEquals(1, target.attempt)

        target = target.downscaled()!!
        assertEquals(2, target.attempt)
        assertEquals(1080, target.width)
        assertEquals(810, target.height)

        target = target.downscaled()!!
        assertEquals(3, target.attempt)

        assertNull("第三次之后放弃给占位，不再无限重试", target.downscaled())
    }

    @Test
    fun `像素预算裁剪保持长宽比`() {
        val (width, height) = ViewerDecodePlan.clampToPixelBudget(3000, 4000)

        assertTrue(width.toLong() * height <= ViewerDecodePlan.MAX_DECODE_PIXELS)
        assertEquals(0.75, (width.toFloat() / height).toDouble(), 0.01)
    }

    @Test
    fun `采样率取缩完仍不小于目标的最大 2 的幂`() {
        assertEquals(2, ViewerDecodePlan.sampleSizeOf(4000, 3000, 2000, 1500))
        assertEquals(1, ViewerDecodePlan.sampleSizeOf(4000, 3000, 2160, 1620))
        assertEquals(8, ViewerDecodePlan.sampleSizeOf(8000, 8000, 1000, 1000))
    }

    @Test
    fun `从 AVIF 头里读出 ispe 尺寸`() {
        val header = avifHeader(width = 4032, height = 3024)

        val size = IsoBmff.findImageSize(header)

        assertNotNull("ispe 就在 meta/iprp/ipco 里，必须能读到", size)
        assertEquals(4032, size!!.first)
        assertEquals(3024, size.second)
    }

    @Test
    fun `乱码头返回 null 而不是崩`() {
        val garbage = ByteArray(64) { (it * 7).toByte() }

        assertNull(IsoBmff.findImageSize(garbage))
    }

    // ------------------------------------------------------------------ 造一个 AVIF 文件头

    private fun avifHeader(width: Int, height: Int): ByteArray {
        val ispe = box(
            "ispe",
            byteArrayOf(0, 0, 0, 0) + uint32(width) + uint32(height),
        )
        val ipco = box("ipco", ispe)
        val iprp = box("iprp", ipco)
        val meta = box("meta", byteArrayOf(0, 0, 0, 0) + iprp)
        val ftyp = box("ftyp", "avif".toByteArray(Charsets.US_ASCII) + uint32(0))
        return ftyp + meta
    }

    private fun box(type: String, payload: ByteArray): ByteArray {
        val size = 8 + payload.size
        val head = ByteArray(8)
        val sizeBytes = uint32(size)
        sizeBytes.copyInto(head, 0, 0, 4)
        type.toByteArray(Charsets.US_ASCII).copyInto(head, 4, 0, 4)
        return head + payload
    }

    private fun uint32(value: Int): ByteArray = byteArrayOf(
        ((value shr 24) and 0xFF).toByte(),
        ((value shr 16) and 0xFF).toByte(),
        ((value shr 8) and 0xFF).toByte(),
        (value and 0xFF).toByte(),
    )
}
