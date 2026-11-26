package com.fastgallery.local.ui.folders

import com.fastgallery.local.data.db.FolderIndexEntity
import com.fastgallery.local.data.repo.excludeDeleting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R1 文件夹多选 / 批量删除的纯逻辑。
 * 不碰 Activity、Repository，只测"算得对不对"。
 */
class FolderSelectionTest {

    private val selectable = listOf("primary/DCIM/A", "primary/DCIM/B", "1234-ABCD/DCIM/C")

    private fun card(key: String, images: Int, videos: Int = 0, hidden: Boolean = false, pinned: Boolean = false) =
        FolderListItem.Card(
            key = key,
            title = key.substringAfterLast('/'),
            count = images,
            refs = emptyList(),
            volumeId = key.substringBefore('/'),
            path = key.substringAfter('/'),
            hidden = hidden,
            pinned = pinned,
            videoCount = videos,
        )

    private val allPhotos = FolderListItem.Card(key = "all", title = "全部照片", count = 9, refs = emptyList(), allPhotos = true)

    // ---------------------------------------------------------------- 多选

    @Test
    fun toggle_selectsAndDeselects() {
        val one = FolderSelection.toggle(emptySet(), selectable[0], selectable)
        assertEquals(setOf(selectable[0]), one)

        val two = FolderSelection.toggle(one, selectable[2], selectable)
        assertEquals(setOf(selectable[0], selectable[2]), two)

        // 再点一次取消选中；其余保持
        val back = FolderSelection.toggle(two, selectable[0], selectable)
        assertEquals(setOf(selectable[2]), back)
    }

    @Test
    fun toggle_ignoresKeysThatAreNotSelectable() {
        // "全部照片"不在 selectable 里：怎么点都选不中
        val result = FolderSelection.toggle(setOf(selectable[1]), "all", selectable)
        assertEquals(setOf(selectable[1]), result)
        assertTrue(FolderSelection.toggle(emptySet(), "all", selectable).isEmpty())
    }

    // ---------------------------------------------------------------- 待删除目标与计数

    @Test
    fun targetsOf_followsListOrderAndSkipsAllPhotos() {
        val cards = listOf(allPhotos, card(selectable[2], 10, 2), card(selectable[0], 30), card(selectable[1], 20, 5))
        val targets = FolderSelection.targetsOf(setOf(selectable[0], selectable[2]), cards)

        assertEquals(listOf(selectable[2], selectable[0]), targets.map { it.key })
        assertEquals("1234-ABCD", targets[0].volumeId)
        assertEquals("DCIM/C", targets[0].path)
    }

    @Test
    fun deleteTotals_countVideosOnlyWhenShown() {
        val targets = listOf(
            FolderTarget("a", "primary", "a", 10, 2),
            FolderTarget("b", "primary", "b", 5, 3),
        )
        assertEquals(15 to 0, FolderSelection.deleteTotals(targets, showVideos = false))
        assertEquals(15 to 5, FolderSelection.deleteTotals(targets, showVideos = true))
        assertEquals(0 to 0, FolderSelection.deleteTotals(emptyList(), showVideos = true))
    }

    // ---------------------------------------------------------------- 隐藏 / 置顶按钮的方向

    @Test
    fun hideAndPin_actOnTheNotYetAppliedOnes() {
        val mixed = listOf(card(selectable[0], 1, hidden = true), card(selectable[1], 1))
        assertTrue(FolderSelection.wantsHide(mixed))          // 有未隐藏的 → 隐藏
        assertTrue(!FolderSelection.wantsHide(mixed.filter { it.hidden })) // 全部已隐藏 → 取消隐藏

        assertTrue(FolderSelection.wantsPin(listOf(card(selectable[0], 1, pinned = false))))
        assertTrue(!FolderSelection.wantsPin(listOf(card(selectable[0], 1, pinned = true))))
    }

    // ---------------------------------------------------------------- 删除中过滤

    private fun row(volume: String, path: String, images: Int = 1) =
        FolderIndexEntity(volume, path, path, images, 0, "", 0L, 0L)

    @Test
    fun excludeDeleting_hidesOnlyTheDeletingFolders() {
        val rows = listOf(row("primary", "A", 10), row("primary", "B", 20), row("1234-ABCD", "C", 30))

        val visible = excludeDeleting(rows, setOf("primary/B"))
        assertEquals(listOf("A", "C"), visible.map { it.path })
        assertEquals(40, visible.sumOf { it.imageCount })

        // 同名目录在另一个卷上不受影响：key 带 volumeId
        val sameName = listOf(row("primary", "DCIM"), row("1234-ABCD", "DCIM"))
        assertEquals(listOf("1234-ABCD"), excludeDeleting(sameName, setOf("primary/DCIM")).map { it.volumeId })
    }

    @Test
    fun excludeDeleting_returnsEverythingWhenNothingIsDeleting() {
        val rows = listOf(row("primary", "A"), row("primary", "B"))
        assertEquals(rows, excludeDeleting(rows, emptySet()))
        assertEquals(emptyList<FolderIndexEntity>(), excludeDeleting(emptyList(), setOf("primary/A")))
    }

    // ---------------------------------------------------------------- 列表的增量刷新（删除渐隐靠它）

    @Test
    fun structuralChange_reportsRemovedAndAddedPositions() {
        val old = listOf("h:primary", "c:all", "c:a", "c:b", "c:c")
        // 删掉 b：位置 3；其余顺序不变
        val (removed, added) = FoldersAdapter.structuralChange(old, listOf("h:primary", "c:all", "c:a", "c:c"))!!
        assertEquals(listOf(3), removed)
        assertTrue(added.isEmpty())
    }

    @Test
    fun structuralChange_isNullWhenNothingIsAddedOrRemoved() {
        // 完全相同（例如只是进度数字变了）→ 不刷新，不打断正在进行的渐隐动画
        assertNull(FoldersAdapter.structuralChange(listOf("a", "b"), listOf("a", "b")))
        // 重排（排序 / 置顶）→ 交给整表刷新，不能按位置通知
        assertNull(FoldersAdapter.structuralChange(listOf("a", "b", "c"), listOf("c", "a", "b")))
        // 既有增删又有重排 → 同样不算
        assertNull(FoldersAdapter.structuralChange(listOf("a", "b", "c"), listOf("c", "b", "d")))
    }
}
