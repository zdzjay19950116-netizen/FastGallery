package com.fastgallery.local.image

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SD6：文件夹封面缓存键。
 *
 * 这三条不钉住就会出"静默错图"——用户看到的是别的目录的封面，或者换了列数还是旧尺寸的图，
 * 而且没有崩溃、没有日志，只能靠翻代码才找得到：
 * 1. 列宽进键（换列数 → 每格解码尺寸变了，键必须变）；
 * 2. `maxModified` 进键（目录里换了图 → 封面必须失效，不能等 LRU 淘汰）；
 * 3. 4 张图的**顺序**进键（同样 4 张换个位置，拼出来是另一张图）。
 */
class CoverKeyTest {

    private val refs = listOf(
        "/storage/8348-141F/DCIM/SD1/001.jpg",
        "/storage/8348-141F/DCIM/SD1/002.jpg",
        "/storage/8348-141F/DCIM/SD1/003.jpg",
        "/storage/8348-141F/DCIM/SD1/004.jpg",
    )

    @Test
    fun key_changesWithCellSize() {
        assertNotEquals(
            CoverLoader.coverKey(CoverLoader.MODE_GRID, refs, 320, 1700000000L),
            CoverLoader.coverKey(CoverLoader.MODE_GRID, refs, 360, 1700000000L),
        )
    }

    @Test
    fun key_changesWithModified() {
        assertNotEquals(
            CoverLoader.coverKey(CoverLoader.MODE_GRID, refs, 320, 1700000000L),
            CoverLoader.coverKey(CoverLoader.MODE_GRID, refs, 320, 1700000001L),
        )
    }

    @Test
    fun key_changesWithRefOrder() {
        assertNotEquals(
            CoverLoader.coverKey(CoverLoader.MODE_GRID, refs, 320, 1700000000L),
            CoverLoader.coverKey(CoverLoader.MODE_GRID, refs.reversed(), 320, 1700000000L),
        )
    }

    @Test
    fun key_isStableForSameInput() {
        // 同一份输入必须每次都算出同一串（进程重启后磁盘缓存还要能命中）
        assertEquals(
            CoverLoader.coverKey(CoverLoader.MODE_GRID, refs, 320, 1700000000L),
            CoverLoader.coverKey(CoverLoader.MODE_GRID, refs, 320, 1700000000L),
        )
    }

    @Test
    fun singleAndGridKeys_areIsolated() {
        // 粗版整卡图对 2×格子宽，四宫格对 1×格子宽，糊的粗细完全不同，键不能混
        assertNotEquals(
            CoverLoader.coverKey(CoverLoader.MODE_SINGLE, refs.take(1), 320, 1700000000L),
            CoverLoader.coverKey(CoverLoader.MODE_GRID, refs.take(1), 320, 1700000000L),
        )
    }

    @Test
    fun key_ignoresRefsBeyondFour() {
        // 四宫格只拼前 4 张：第 5 张变了不该让整张封面重解
        val extra = refs + "/storage/8348-141F/DCIM/SD1/005.jpg"
        assertEquals(
            CoverLoader.coverKey(CoverLoader.MODE_GRID, refs, 320, 1700000000L),
            CoverLoader.coverKey(CoverLoader.MODE_GRID, extra, 320, 1700000000L),
        )
    }

    @Test
    fun stableHash_matchesFnv1a64Reference() {
        // FNV-1a 64 的标准测试向量：空串 = 偏移基数 0xcbf29ce484222325
        assertEquals("cbf29ce484222325", CoverLoader.stableHash(""))
        assertEquals("af63dc4c8601ec8c", CoverLoader.stableHash("a"))
        assertEquals("85944171f73967e8", CoverLoader.stableHash("foobar"))
    }

    @Test
    fun diskFileName_isFlatAndDeterministic() {
        val name = CoverLoader.diskFileName(CoverLoader.coverKey(CoverLoader.MODE_GRID, refs, 320, 1700000000L))
        // 定长 16 位十六进制 + .webp：不含 '/'、'|'、'#' 这些会被当路径或非法字符的东西
        assertTrue(name, Regex("[0-9a-f]{16}\\.webp").matches(name))
        assertEquals(name, CoverLoader.diskFileName(CoverLoader.coverKey(CoverLoader.MODE_GRID, refs, 320, 1700000000L)))
    }

    // ------------------------------------------------------------ SD7：96px 过渡帧档

    @Test
    fun miniKey_hasItsOwnPrefixAndIsolatedFromSingleAndGrid() {
        // SD6 交接 §3.1 点名要求：96px 兜底帧必须走 `m#` 独立键，
        // 否则一张 96px 的糊图会顶替掉 646px 的粗版整卡图 / 323px 的四宫格
        val ref = refs.first()
        val mini = CoverLoader.miniKey(ref, 320, 1700000000L)
        assertTrue("键必须以 m# 开头，实际=$mini", mini.startsWith("${CoverLoader.MODE_MINI}#"))
        assertNotEquals(CoverLoader.coverKey(CoverLoader.MODE_SINGLE, listOf(ref), 320, 1700000000L), mini)
        assertNotEquals(CoverLoader.coverKey(CoverLoader.MODE_GRID, listOf(ref), 320, 1700000000L), mini)
    }

    @Test
    fun miniKey_tracksCellSizeAndModified() {
        // 换列数 / 目录换图后，旧的 96px 也必须失效（不然会把旧图贴在新目录上）
        val ref = refs.first()
        assertNotEquals(
            CoverLoader.miniKey(ref, 320, 1700000000L),
            CoverLoader.miniKey(ref, 360, 1700000000L),
        )
        assertNotEquals(
            CoverLoader.miniKey(ref, 320, 1700000000L),
            CoverLoader.miniKey(ref, 320, 1700000001L),
        )
        assertEquals(
            CoverLoader.miniKey(ref, 320, 1700000000L),
            CoverLoader.miniKey(ref, 320, 1700000000L),
        )
    }
}
