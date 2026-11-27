package com.fastgallery.local.image

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.fastgallery.local.data.db.MiniThumbEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * SD7：96px 兜底图的编解码与内存档（真机跑，Bitmap/LruCache 都在 JVM 里没有实现）。
 *
 * 钉三件事：
 * 1. 长边缩到 [MiniThumb.TARGET_PX]，体积落在 1–5KB 量级（1500 个目录 = 3–5MB 的预算依据）；
 * 2. 解出来的位图能直接用（宽高比不丢、ARGB 通道不为空）；
 * 3. [MiniThumbStore] 用 `srcModified` 判过期 —— 目录换图后宁可不贴，也不贴旧图。
 */
@RunWith(AndroidJUnit4::class)
class MiniThumbCodecTest {

    private fun landscape(width: Int = 400, height: Int = 300): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.rgb(24, 96, 200))
        return bitmap
    }

    @Test
    fun encode_scalesLongEdgeToTargetAndStaysSmall() {
        val source = landscape()
        val bytes = MiniThumb.encode(source)
        source.recycle()
        assertTrue("encode 不该返回 null", bytes != null && bytes.isNotEmpty())
        assertTrue("96px WebP 应当远小于原图：${bytes!!.size}B", bytes.size < 20 * 1024)
        val decoded = MiniThumb.decode(bytes)
        assertTrue("必须能解回位图", decoded != null)
        assertEquals("长边 = 96", MiniThumb.TARGET_PX, maxOf(decoded!!.width, decoded.height))
        // 4:3 源图，短边应为 72（等比）
        assertEquals(72, minOf(decoded.width, decoded.height))
        decoded.recycle()
    }

    @Test
    fun encode_keepsPortraitAspect() {
        val source = landscape(width = 300, height = 400)
        val bytes = MiniThumb.encode(source)!!
        source.recycle()
        val decoded = MiniThumb.decode(bytes)!!
        assertEquals(96, maxOf(decoded.width, decoded.height))
        assertEquals(72, minOf(decoded.width, decoded.height))
        decoded.recycle()
    }

    @Test
    fun decode_garbageReturnsNullInsteadOfCrash() {
        assertNull(MiniThumb.decode(ByteArray(64) { 0x7f }))
    }

    @Test
    fun store_matchesOnlySameModified() {
        val store = MiniThumbStore()
        val bytes = MiniThumb.encode(landscape(width = 200, height = 150))!!
        store.put(
            MiniThumbEntity(
                volumeId = "8348-141F",
                path = "DCIM/FGSD/F0001",
                bytes = bytes,
                srcRef = "/storage/8348-141F/DCIM/FGSD/F0001/01.jpg",
                srcModified = 1_700_000_123L,
                createdAt = 1_700_000_500L,
            ),
        )
        assertEquals("同 srcModified 命中", bytes.size, store.get("8348-141F", "DCIM/FGSD/F0001", 1_700_000_123L)?.size)
        assertNull("目录已变更（latestModified 变了）必须判过期", store.get("8348-141F", "DCIM/FGSD/F0001", 1_700_000_124L))
        assertNull("别的目录取不到", store.get("8348-141F", "DCIM/Camera", 1_700_000_123L))
        assertNull("空的 volumeId（全部照片卡）直接 null", store.get("", "DCIM/FGSD/F0001", 1_700_000_123L))
        store.removeVolume("8348-141F")
        assertNull("拔卡后整卷清掉", store.get("8348-141F", "DCIM/FGSD/F0001", 1_700_000_123L))
    }
}
