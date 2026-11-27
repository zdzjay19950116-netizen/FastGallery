package com.fastgallery.local.image

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SD5：两段式加载的键隔离 + 内嵌缩略图的取舍判据。
 *
 * 这两条都必须在纯 JVM 上钉死：键串了会出现"phase2 拿到 phase1 的糊图"，
 * 判据松了会把 160px 的糊图铺满整格；判据严了会让 ② 永远不生效、白丢了快路径。
 */
class ThumbPhaseTest {

    // ---------------------------------------------------------------- 键：phase 必须隔离

    @Test
    fun exactKey_keepsLegacyFormat() {
        // P3 的老格式不许变：升级后 cacheDir/thumbs 里已有的文件还要能命中
        assertEquals("id:300:100", ThumbKeys.memoryKey("id", 300, 100L))
        assertEquals(
            ThumbKeys.diskName("id", 300, 100L),
            ThumbKeys.diskName("id", 300, 100L, ThumbKeys.Phase.EXACT),
        )
    }

    @Test
    fun smallKey_differsFromExactKey() {
        assertNotEquals(
            ThumbKeys.memoryKey("id", 300, 100L, ThumbKeys.Phase.EXACT),
            ThumbKeys.memoryKey("id", 300, 100L, ThumbKeys.Phase.SMALL),
        )
        // 同一张图、同一个 px、同一个 modified：只要 phase 不同，磁盘文件名也必须不同
        assertNotEquals(
            ThumbKeys.diskName("id", 300, 100L, ThumbKeys.Phase.EXACT),
            ThumbKeys.diskName("id", 300, 100L, ThumbKeys.Phase.SMALL),
        )
    }

    @Test
    fun diskName_isStillDedupedBySizeAndModified() {
        assertNotEquals(
            ThumbKeys.diskName("id", 160, 100L, ThumbKeys.Phase.SMALL),
            ThumbKeys.diskName("id", 160, 200L, ThumbKeys.Phase.SMALL),
        )
        assertEquals(
            ThumbKeys.diskName("id", 160, 100L, ThumbKeys.Phase.SMALL).length,
            40 + ThumbKeys.DISK_SUFFIX.length,
        )
    }

    // ---------------------------------------------------------------- ② 内嵌缩略图的取舍

    @Test
    fun acceptsEmbedded_needsShortSideAtLeastTwoThirdsOfTarget() {
        // 320×240 的内嵌小图对 phase1(160px)：240 ≥ 106 → 用
        assertTrue(ThumbSource.acceptsEmbedded(240, 160))
        // 对列宽 360 的精解：240 < 240? 等于边界 → 240*3 = 720 ≥ 720，刚好够
        assertTrue(ThumbSource.acceptsEmbedded(240, 360))
        // 160×120 的内嵌小图对 360 的格子：120 < 240 → 太糊，必须落到 ③
        assertFalse(ThumbSource.acceptsEmbedded(120, 360))
        // 异常尺寸不参与
        assertFalse(ThumbSource.acceptsEmbedded(0, 160))
        assertFalse(ThumbSource.acceptsEmbedded(240, 0))
    }

    @Test
    fun looksLikeJpeg_matchesExtensionAndMime() {
        assertTrue(ThumbSource.looksLikeJpeg("IMG_0001.JPG"))
        assertTrue(ThumbSource.looksLikeJpeg("a.jpeg"))
        assertTrue(ThumbSource.looksLikeJpeg("no-extension", "image/jpeg"))
        // AVIF / HEIC 没有 IFD1 内嵌缩略图，不许走 ②
        assertFalse(ThumbSource.looksLikeJpeg("a.avif"))
        assertFalse(ThumbSource.looksLikeJpeg("a.heic", "image/heic"))
        assertFalse(ThumbSource.looksLikeJpeg("a.png"))
        assertFalse(ThumbSource.looksLikeJpeg(""))
    }
}
