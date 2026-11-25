package com.fastgallery.local.data.repo

import com.fastgallery.local.data.media.MediaEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 聚合是首屏正确性的核心：分组、计数、封面顺序、根目录，全在这里钉死 */
class FolderAggregatorTest {

    private fun entry(folderPath: String, ref: String, modified: Long) =
        MediaEntry(
            volumeId = "primary",
            folderPath = folderPath,
            ref = ref,
            modified = modified,
            size = 1024,
            mimeType = "image/jpeg",
        )

    @Test
    fun normalizePath_handles_slashes_and_blank() {
        assertEquals("DCIM/Camera", FolderAggregator.normalizePath("/DCIM/Camera/"))
        assertEquals("DCIM/Camera", FolderAggregator.normalizePath("DCIM\\Camera"))
        assertEquals("", FolderAggregator.normalizePath(""))
        assertEquals("", FolderAggregator.normalizePath(null))
    }

    @Test
    fun displayName_is_last_segment_or_blank_for_root() {
        assertEquals("Camera", FolderAggregator.displayNameFor("DCIM/Camera"))
        assertEquals("", FolderAggregator.displayNameFor(""))
    }

    @Test
    fun aggregate_groups_by_folder_and_counts() {
        val folders = FolderAggregator.aggregate(
            listOf(
                entry("DCIM/Camera", "c1", 30),
                entry("DCIM/Camera", "c2", 40),
                entry("Pictures/Screenshots", "s1", 10),
            ),
        )

        assertEquals(2, folders.size)
        // 文件夹按最新修改倒序
        assertEquals("DCIM/Camera", folders[0].path)
        assertEquals("Pictures/Screenshots", folders[1].path)
        assertEquals(2, folders[0].imageCount)
        assertEquals(40, folders[0].latestModified)
        assertEquals(1, folders[1].imageCount)
    }

    @Test
    fun covers_are_newest_four_and_in_newest_first_order() {
        val folders = FolderAggregator.aggregate(
            (1..6).map { index -> entry("DCIM/Camera", "c$index", index.toLong()) },
        )

        val coverRefs = folders.single().coverRefs
        assertEquals(4, coverRefs.size)
        assertEquals(listOf("c6", "c5", "c4", "c3"), coverRefs)
    }

    @Test
    fun root_folder_is_kept_as_blank_path() {
        val folders = FolderAggregator.aggregate(listOf(entry("/", "r1", 5)))
        assertEquals(1, folders.size)
        assertEquals("", folders.single().path)
    }

    @Test
    fun empty_input_produces_no_folder() {
        assertTrue(FolderAggregator.aggregate(emptyList()).isEmpty())
    }
}
