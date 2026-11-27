package com.fastgallery.local.data.media

import com.fastgallery.local.data.db.MediaIndexEntity
import com.fastgallery.local.data.db.toMediaItem
import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SD3：`media_index` 键集分页的口径钉死（计划书 §4.3 第 4 条）。
 *
 * SQL 本身要起 Room 才能跑，这里测两件"一旦不一致就是漏图/重图"的事：
 * 1. [CardIndexPageSource.afterCursor]（SQL 谓词的 Kotlin 镜像）与 [MediaOrder.compare] 逐条等价；
 * 2. 按游标一页页翻下去，结果恰好是 `MediaOrder` 排序后的全量、不重不漏；
 * 3. 游标来自内置卷（`sortId = _ID > 0`）时，同一秒的卡行**全部**属于下一页
 *    —— "全部照片"跨卷合并最容易漏图的那条边界。
 */
class CardIndexPagingTest {

    private fun row(path: String, modified: Long, isVideo: Boolean = false) = MediaIndexEntity(
        volumeId = "8348-141F",
        path = path,
        name = path.substringAfterLast('/'),
        folderPath = path.substringBeforeLast('/', ""),
        modified = modified,
        size = 1024L,
        isVideo = isVideo,
        durationMs = 0L,
        mime = null,
        thumbUri = null,
    )

    @Test
    fun afterCursor_isEquivalentToMediaOrder() {
        val random = Random(20261127L)
        val paths = (1..24).map { "/storage/8348-141F/DCIM/FGSD/F0001/$it.jpg" }
        repeat(400) {
            val modified = 90L + random.nextInt(3)
            val path = paths[random.nextInt(paths.size)]
            val cursor = MediaCursor(
                modified = 90L + random.nextInt(3),
                sortId = if (random.nextBoolean()) 0L else random.nextLong(1L, 9_999L),
                ref = paths[random.nextInt(paths.size)],
            )
            val expected = MediaOrder.compare(modified, 0L, path, cursor.modified, cursor.sortId, cursor.ref) > 0
            assertEquals(
                "row($modified, $path) vs $cursor",
                expected,
                CardIndexPageSource.afterCursor(modified, path, cursor),
            )
        }
    }

    @Test
    fun paging_walksEveryRowExactlyOnceInOrder() = kotlinx.coroutines.runBlocking {
        val rows = listOf(
            row("/s/F0001/a.jpg", 100),
            row("/s/F0001/b.jpg", 100),
            row("/s/F0001/c.mp4", 100, isVideo = true),
            row("/s/F0001/d.jpg", 99),
            row("/s/F0001/e.jpg", 98),
            row("/s/F0001/f.jpg", 98),
        )
        val expected = rows
            .sortedWith(compareByDescending<MediaIndexEntity> { it.modified }.thenByDescending { it.path })
            .map { it.path }

        val collected = ArrayList<String>()
        var cursor: MediaCursor? = null
        while (true) {
            val page = plainScan(rows, cursor, limit = 2)
            if (page.isEmpty()) break
            collected.addAll(page.map { it.path })
            cursor = MediaCursor(page.last().modified, 0L, page.last().path)
        }
        assertEquals(expected, collected)
        assertEquals("不许重复", collected.size, collected.distinct().size)
    }

    @Test
    fun internalVolumeCursor_keepsEverySameSecondCardRow() {
        // 游标来自内置卷（_ID=777）：MediaOrder 认为卡行（sortId=0）都比它旧 → 这一秒的卡行全在下一页
        val cursor = MediaCursor(100L, 777L, "content://media/external/images/media/9")
        val sameSecond = listOf("/s/F0001/01.jpg", "/s/F0001/99.jpg", "/s/F0001/zz.jpg")
        sameSecond.forEach { path ->
            assertTrue(
                "同一秒的卡行不能被游标挡掉：$path",
                CardIndexPageSource.afterCursor(100L, path, cursor),
            )
        }
        // 更旧的照样过、更新的照样挡
        assertTrue(CardIndexPageSource.afterCursor(99L, "/s/x.jpg", cursor))
        assertTrue(CardIndexPageSource.afterCursor(101L, "/s/x.jpg", cursor).not())
    }

    @Test
    fun nullCursor_isFirstPage() {
        // 第一页没有游标：任何行都算"之后"，SQL 侧对应 `:afterModified IS NULL`
        assertTrue(CardIndexPageSource.afterCursor(100L, "/s/F0001/a.jpg", null))
        assertTrue(CardIndexPageSource.afterCursor(0L, "/s/F0001/z.jpg", null))
    }

    @Test
    fun sameSecondCardCursor_usesPathTieBreak() {
        val cursor = MediaCursor(100L, 0L, "/s/F0001/m.jpg")
        assertTrue(CardIndexPageSource.afterCursor(100L, "/s/F0001/a.jpg", cursor))
        assertTrue(CardIndexPageSource.afterCursor(100L, "/s/F0001/z.jpg", cursor).not())
    }

    @Test
    fun entity_mapsToGridItemWithZeroSortId() {
        val entity = row("/s/F0001/a.jpg", 100).copy(
            name = "a.jpg",
            thumbUri = "content://media/8348-141f/images/media/7",
            mime = "image/jpeg",
        )
        val item = entity.toMediaItem()
        assertEquals(entity.path, item.ref)
        assertEquals("a.jpg", item.name)
        assertEquals(100L, item.modified)
        assertEquals(0L, item.sortId)
        assertTrue(item.isRemovable)
        assertNotNull(item.thumbUri)
        assertEquals("8348-141F", item.volumeId)
    }

    /** 用 [CardIndexPageSource.afterCursor] + 排序模拟 SQL 的 `WHERE ... ORDER BY ... LIMIT` */
    private fun plainScan(
        rows: List<MediaIndexEntity>,
        cursor: MediaCursor?,
        limit: Int,
    ): List<MediaIndexEntity> = rows
        .filter { CardIndexPageSource.afterCursor(it.modified, it.path, cursor) }
        .sortedWith(compareByDescending<MediaIndexEntity> { it.modified }.thenByDescending { it.path })
        .take(limit)
}
