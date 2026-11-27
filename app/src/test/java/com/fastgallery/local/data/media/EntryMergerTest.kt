package com.fastgallery.local.data.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SD2 双源合并（`docs/plan/极速图库-SD卡性能优化计划书.md` §4.2 第 3 条）。
 *
 * 红线：合并后不许出现"同一张图两行"（重复卡片/重复格子），也不许把只在直扫里才有的文件丢掉。
 * 这个测试不插卡、不碰 MediaStore，纯造数据即可。
 */
class EntryMergerTest {

    private fun entry(
        path: String,
        thumbUri: String? = null,
        durationMs: Long = 0L,
        isVideo: Boolean = false,
        folder: String = "DCIM/Camera",
        ref: String = path,
    ) = MediaEntry(
        volumeId = "8348-141F",
        folderPath = folder,
        ref = ref,
        modified = 1_700_000_000L,
        size = 2_800L,
        mimeType = null,
        isVideo = isVideo,
        durationMs = durationMs,
        path = path,
        thumbUri = thumbUri,
    )

    @Test
    fun quick_and_direct_same_path_merges_to_one_row_and_keeps_thumb_uri() {
        val quick = entry("/storage/8348-141F/DCIM/Camera/a.jpg", thumbUri = "content://media/1a2b/images/media/7")
        val direct = entry("/storage/8348-141F/DCIM/Camera/a.jpg")

        val merged = EntryMerger.merge(listOf(quick), listOf(direct))

        assertEquals(1, merged.size)
        assertEquals("content://media/1a2b/images/media/7", merged[0].thumbUri)
    }

    @Test
    fun dedup_key_is_case_insensitive_full_path() {
        val quick = entry("/storage/8348-141F/DCIM/Camera/A.JPG", thumbUri = "content://media/1a2b/images/media/7")
        val direct = entry("/STORAGE/8348-141F/dcim/camera/a.jpg")

        val merged = EntryMerger.merge(listOf(quick), listOf(direct))

        assertEquals(1, merged.size)
        assertEquals("content://media/1a2b/images/media/7", merged[0].thumbUri)
    }

    @Test
    fun direct_only_rows_are_kept_and_get_absolute_path_filled() {
        val quick = entry("/storage/8348-141F/DCIM/Camera/a.jpg", thumbUri = "content://media/1a2b/images/media/7")
        // 直扫行的 ref 就是绝对路径，path 为空（DirectScanner 不填 path）
        val directOnly = MediaEntry(
            volumeId = "8348-141F",
            folderPath = "DCIM/Camera",
            ref = "/storage/8348-141F/DCIM/Camera/b.jpg",
            modified = 1_700_000_001L,
            size = 2_800L,
            mimeType = null,
        )

        val merged = EntryMerger.merge(listOf(quick), listOf(directOnly))

        assertEquals(2, merged.size)
        val kept = merged.first { it.ref.endsWith("b.jpg") }
        assertNotNull(kept.path)
        assertEquals(kept.ref, kept.path)
    }

    @Test
    fun empty_quick_returns_direct_unchanged() {
        val direct = listOf(entry("/storage/8348-141F/DCIM/Camera/a.jpg"))
        assertSame(direct, EntryMerger.merge(emptyList(), direct))
    }

    @Test
    fun empty_direct_returns_quick_rows_without_duplication() {
        val quick = listOf(entry("/storage/8348-141F/DCIM/Camera/a.jpg", thumbUri = "content://x/1"))

        val merged = EntryMerger.merge(quick, emptyList())

        assertEquals(1, merged.size)
        assertEquals("content://x/1", merged[0].thumbUri)
    }

    @Test
    fun video_rows_keep_duration_from_quick_source() {
        val quick = entry(
            "/storage/8348-141F/Movies/a.mp4",
            thumbUri = "content://media/1a2b/video/media/9",
            durationMs = 12_345L,
            isVideo = true,
            folder = "Movies",
        )
        val direct = entry(
            "/storage/8348-141F/Movies/a.mp4",
            durationMs = 0L,
            isVideo = true,
            folder = "Movies",
        )

        val merged = EntryMerger.merge(listOf(quick), listOf(direct))

        assertEquals(1, merged.size)
        assertEquals(12_345L, merged[0].durationMs)
        assertTrue(merged[0].isVideo)
    }

    @Test
    fun duplicate_rows_inside_quick_are_collapsed() {
        val first = entry("/storage/8348-141F/DCIM/Camera/a.jpg", thumbUri = "content://media/1a2b/images/media/7")
        val second = entry("/Storage/8348-141F/DCIM/Camera/A.jpg", thumbUri = "content://media/1a2b/images/media/8")

        val merged = EntryMerger.merge(listOf(first, second), emptyList())

        assertEquals(1, merged.size)
        assertEquals("content://media/1a2b/images/media/8", merged[0].thumbUri)
    }
}
