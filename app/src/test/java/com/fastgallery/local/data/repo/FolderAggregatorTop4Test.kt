package com.fastgallery.local.data.repo

import com.fastgallery.local.data.media.MediaEntry
import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SD4：`FolderAggregator.aggregate` 从"每组全排序再取 4 张"改成"单遍取 top4"，
 * 这里把**旧实现原样抄一份**当参照，用随机语料把两套实现逐字段对上。
 *
 * 语料刻意制造大量 `modified` 相同的条目 —— top4 的并列顺序必须与稳定排序一致，
 * 否则同一批照片的封面会在两次扫描间跳来跳去。
 */
class FolderAggregatorTop4Test {

    /** 旧实现（SD2 版）：groupBy + 组内 sortedWith + take(4)，这份代码只做参照，不要改 */
    private fun legacy(entries: List<MediaEntry>, coverCount: Int): List<FolderAggregator.FolderAgg> =
        entries
            .groupBy { FolderAggregator.normalizePath(it.folderPath) }
            .map { (path, group) ->
                val sorted = group.sortedWith(
                    compareByDescending<MediaEntry> { it.modified }.thenByDescending { it.ref },
                )
                val images = sorted.filter { !it.isVideo }
                val source = if (images.isNotEmpty()) images else sorted
                FolderAggregator.FolderAgg(
                    path = path,
                    imageCount = images.size,
                    latestModified = group.maxOf { it.modified },
                    coverRefs = source.take(coverCount).map { it.ref },
                    videoCount = group.size - images.size,
                )
            }
            .sortedWith(compareByDescending<FolderAggregator.FolderAgg> { it.latestModified }.thenBy { it.path })

    private fun entry(folder: String, name: String, modified: Long, video: Boolean): MediaEntry =
        MediaEntry(
            volumeId = "8348-141F",
            folderPath = folder,
            ref = "/storage/8348-141F/$folder/$name",
            modified = modified,
            size = 1024L,
            mimeType = null,
            isVideo = video,
            durationMs = if (video) 3_000L else 0L,
            path = "/storage/8348-141F/$folder/$name",
            thumbUri = null,
        )

    private fun corpus(seed: Long): List<MediaEntry> {
        val random = Random(seed)
        val entries = ArrayList<MediaEntry>(1200)
        for (folderIndex in 0 until 200) {
            val folder = "DCIM/F%04d".format(folderIndex)
            val count = random.nextInt(7) // 0..6 张，含空目录
            for (i in 0 until count) {
                // modified 只取 0..12，逼出大量并列
                val video = random.nextInt(10) < 2
                val name = if (video) "v$i.mp4" else "p$i.jpg"
                entries.add(entry(folder, name, random.nextInt(13).toLong(), video))
            }
        }
        return entries
    }

    @Test
    fun matches_legacy_on_random_corpus() {
        for (seed in 1L..5L) {
            val entries = corpus(seed)
            for (coverCount in intArrayOf(1, 4, 6)) {
                assertEquals(
                    "seed=$seed coverCount=$coverCount 输出必须与旧实现逐字段一致",
                    legacy(entries, coverCount),
                    FolderAggregator.aggregate(entries, coverCount),
                )
            }
        }
    }

    @Test
    fun default_cover_count_is_four() {
        val entries = (1..10).map { entry("DCIM/Camera", "p$it.jpg", 1_700_000_000L + it, false) }
        val agg = FolderAggregator.aggregate(entries)
        assertEquals(1, agg.size)
        assertEquals(4, agg[0].coverRefs.size)
        // 最新的 4 张：p10..p7
        assertEquals(
            listOf(
                "/storage/8348-141F/DCIM/Camera/p10.jpg",
                "/storage/8348-141F/DCIM/Camera/p9.jpg",
                "/storage/8348-141F/DCIM/Camera/p8.jpg",
                "/storage/8348-141F/DCIM/Camera/p7.jpg",
            ),
            agg[0].coverRefs,
        )
    }

    @Test
    fun video_only_folder_falls_back_to_video_covers() {
        val entries = (1..5).map { entry("Movies", "v$it.mp4", 1_700_000_000L + it, true) }
        val agg = FolderAggregator.aggregate(entries)
        assertEquals(0, agg[0].imageCount)
        assertEquals(5, agg[0].videoCount)
        assertEquals(4, agg[0].coverRefs.size)
    }

    @Test
    fun empty_input_is_empty() {
        assertTrue(FolderAggregator.aggregate(emptyList()).isEmpty())
    }
}
