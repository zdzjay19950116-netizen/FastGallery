package com.fastgallery.local.data.media

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaPagingTest {

    private fun item(ref: String, modified: Long, sortId: Long = 0L) = MediaItem(
        ref = ref,
        name = ref.substringAfterLast('/'),
        modified = modified,
        sizeBytes = 1024,
        volumeId = "primary",
        isRemovable = false,
        sortId = sortId,
    )

    @Test
    fun pageSource_pagesByCursorAndSkipsDuplicates() = runBlocking {
        val items = listOf(
            item("a", 100),
            item("b", 90),
            item("c", 80),
            item("d", 70),
            item("e", 70),
        )
        val source = FilePageSource(items)
        val page1 = source.loadPage(after = null, limit = 2)
        assertEquals(listOf("a", "b"), page1.map { it.ref })

        val page2 = source.loadPage(after = MediaCursor.of(page1.last()), limit = 2)
        // 同秒的两张按 ref 倒序兜底（与 SQL 侧 _ID DESC 的语义一致：游标必须单调）
        assertEquals(listOf("c", "e"), page2.map { it.ref })

        val page3 = source.loadPage(after = MediaCursor.of(page2.last()), limit = 2)
        assertEquals(listOf("d"), page3.map { it.ref })
        assertTrue(page3.size < 2)
    }

    @Test
    fun merged_walksAllItemsInOrderWithoutDuplicates() = runBlocking {
        val primaryItems = listOf(item("p1", 100), item("p2", 80), item("p3", 60), item("p4", 40))
        val cardItems = listOf(item("c1", 95), item("c2", 85), item("c3", 65))
        val merged = MergedPageSource(listOf(FilePageSource(primaryItems), FilePageSource(cardItems)))

        val collected = ArrayList<MediaItem>()
        var cursor: MediaCursor? = null
        repeat(10) {
            val page = merged.loadPage(cursor, limit = 2)
            if (page.isEmpty()) return@repeat
            collected.addAll(page)
            cursor = MediaCursor.of(page.last())
        }

        val expected = (primaryItems + cardItems).sortedWith(MediaOrder.NEWEST_FIRST)
        assertEquals(expected.map { it.ref }, collected.map { it.ref })
        assertEquals(7, collected.size)
        assertEquals(collected.size, collected.map { it.ref }.distinct().size)
    }

    @Test
    fun mediaOrder_matchesSqlTieBreakRule() {
        val newer = item("x", 100, sortId = 10)
        val older = item("y", 100, sortId = 9)
        assertTrue(MediaOrder.compare(newer, older) < 0)
    }

    @Test
    fun badge_onlyForAnimatedFormats() {
        // P0 规格表 R20：只有 GIF 能靠名字确定"一定会动"，其余格式交给文件头探测（AnimatedBadges）
        assertEquals("GIF", MediaBadges.of("a.GIF", null))
        assertEquals("GIF", MediaBadges.of("b.bin", "image/gif"))
        assertNull(MediaBadges.of("c.webp", "image/webp"))
        assertNull(MediaBadges.of("d.bin", "image/avif"))
        assertNull(MediaBadges.of("e.HEIC", null))
        // 普通 PNG 不标：APNG 由 AnimatedBadges 读 acTL 后补角标
        assertNull(MediaBadges.of("f.png", "image/png"))
        assertNull(MediaBadges.of("g.jpg", "image/jpeg"))
    }

    @Test
    fun videoBadge_isDurationLabel() {
        assertEquals("00:30", MediaBadges.durationLabel(30_000))
        assertEquals("01:00", MediaBadges.durationLabel(60_000))
        assertEquals("1:01:01", MediaBadges.durationLabel(3_661_000))
        // 卡上直扫的视频不读时长，角标交给 UI 退成"视频"二字
        assertNull(MediaBadges.durationLabel(0))
        assertNull(MediaBadges.durationLabel(-1))
    }

    /** 图片与视频是两个 _ID 空间：同秒撞页时同一项可能被两个源各返回一次，合并层必须挡住 */
    @Test
    fun merged_dropsBoundaryDuplicatesAcrossSources() = runBlocking {
        val shared = item("dup", 100)
        val merged = MergedPageSource(
            listOf(
                RepeatSource(listOf(shared, item("a1", 90))),
                RepeatSource(listOf(shared, item("b1", 80))),
            ),
        )

        val page1 = merged.loadPage(after = null, limit = 3)
        assertEquals(listOf("dup", "a1", "b1"), page1.map { it.ref })

        // 第二页两个源又把 dup 还了回来（模拟游标边界重复），应当被 previousRefs 挡掉
        val merged2 = MergedPageSource(
            listOf(
                RepeatSource(listOf(shared, item("a2", 70))),
                RepeatSource(listOf(shared, item("b2", 60))),
            ),
        )
        val first = merged2.loadPage(after = null, limit = 1)
        assertEquals(listOf("dup"), first.map { it.ref })
        val second = merged2.loadPage(after = MediaCursor.of(first.last()), limit = 2)
        assertEquals(listOf("a2", "b2"), second.map { it.ref })
    }

    /** R1 闪退回归：预分配容量不能跟着 limit 走，否则 Int.MAX_VALUE 就是一次 8GB 的申请 */
    @Test
    fun preallocCapacity_isCappedRegardlessOfLimit() {
        assertEquals(1024, preallocCapacity(Int.MAX_VALUE))
        assertEquals(1024, preallocCapacity(40_000))
        assertEquals(64, preallocCapacity(64))
        assertEquals(0, preallocCapacity(0))
        assertEquals(0, preallocCapacity(-5))
    }

    /** 同一个坑的另一半：合并层也按 limit 预分配，并且乘了 2 */
    @Test
    fun merged_acceptsUnlimitedRequestWithoutPreallocating() = runBlocking {
        val merged = MergedPageSource(
            listOf(FilePageSource(listOf(item("a", 100))), FilePageSource(listOf(item("b", 90)))),
        )
        val page = merged.loadPage(after = null, limit = Int.MAX_VALUE)
        assertEquals(listOf("a", "b"), page.map { it.ref })
    }

    /** 每次调用都返回同一批（不理会游标），专门用来制造"边界重复" */
    private class RepeatSource(private val items: List<MediaItem>) : MediaPageSource {
        override suspend fun loadPage(after: MediaCursor?, limit: Int): List<MediaItem> = items.take(limit)
    }
}
