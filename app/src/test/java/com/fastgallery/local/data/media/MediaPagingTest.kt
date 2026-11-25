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
    fun badge_onlyForKnownFormats() {
        assertEquals("GIF", MediaBadges.of("a.GIF", null))
        assertEquals("WEBP", MediaBadges.of("b.webp", "image/webp"))
        assertEquals("AVIF", MediaBadges.of("c.bin", "image/avif"))
        assertEquals("HEIC", MediaBadges.of("d.HEIC", null))
        // 普通 PNG 不标：APNG 无法只靠文件名识别，宁可少标不要错标
        assertNull(MediaBadges.of("e.png", "image/png"))
        assertNull(MediaBadges.of("f.jpg", "image/jpeg"))
    }
}
