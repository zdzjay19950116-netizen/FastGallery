package com.fastgallery.local.data.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * SD7：`media_index` 键集分页的**真 SQL** 仪器测试（计划书 §4.7 第 2 条）。
 *
 * `CardIndexPagingTest` 是 JVM 单测，测的是 SQL 谓词在 Kotlin 里的镜像；这里用 `:memory:` 的真库，
 * 直接跑 DAO 里的 `ORDER BY modified DESC, path DESC LIMIT`，钉两件单测覆盖不到的事：
 * 1. 一页页翻下去**不重不漏**，且顺序与 `MediaOrder` 的 `(modified DESC, path DESC)` 完全一致；
 * 2. 删除链路 `deleteRefs` 之后，同一目录的行数立刻同步（删图后重进目录不该再出现）。
 */
@RunWith(AndroidJUnit4::class)
class MediaIndexPagingInstrumentedTest {

    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val volumeId = "8348-141F"
    private val folder = "DCIM/FGSD/BIG10K"
    private val pageSize = 50

    private fun openMemory(): GalleryDatabase =
        Room.inMemoryDatabaseBuilder(ctx, GalleryDatabase::class.java).build()

    /** 1200 行、每 7 行共享一个 `modified`（专门造"同一秒桶"），文件名定长保证字典序稳定 */
    private fun seedRows(count: Int = 1200): List<MediaIndexEntity> = (1..count).map { i ->
        MediaIndexEntity(
            volumeId = volumeId,
            path = "/storage/$volumeId/$folder/${"%04d".format(i)}.jpg",
            name = "${"%04d".format(i)}.jpg",
            folderPath = folder,
            modified = 1_700_000_000L + (i / 7),
            size = 1024L,
            isVideo = false,
            durationMs = 0L,
            mime = "image/jpeg",
            thumbUri = null,
        )
    }

    @Test
    fun pageByFolder_walksEveryRowExactlyOnceInMediaOrder() = runBlocking {
        val db = openMemory()
        try {
            val rows = seedRows()
            db.mediaIndexDao().upsert(rows)

            val expected = rows
                .sortedWith(compareByDescending<MediaIndexEntity> { it.modified }.thenByDescending { it.path })
                .map { it.path }

            val collected = ArrayList<String>(rows.size)
            var afterModified: Long? = null
            var afterPath = ""
            while (true) {
                val page = db.mediaIndexDao().pageByFolder(
                    volumeId = volumeId,
                    folderPath = folder,
                    includeVideos = true,
                    afterModified = afterModified,
                    afterSortId = 0L,
                    afterPath = afterPath,
                    limit = pageSize,
                )
                if (page.isEmpty()) break
                collected.addAll(page.map { it.path })
                val last = page.last()
                afterModified = last.modified
                afterPath = last.path
                assertTrue("翻页不该无限循环（已收 ${collected.size} 行）", collected.size <= rows.size)
            }

            assertEquals("行数不重不漏", rows.size, collected.size)
            assertEquals("不许重复", collected.size, collected.distinct().size)
            assertEquals("顺序必须与 MediaOrder 一致", expected, collected)
        } finally {
            db.close()
        }
    }

    @Test
    fun pageByFolder_respectsLimitAndFirstPage() = runBlocking {
        val db = openMemory()
        try {
            db.mediaIndexDao().upsert(seedRows())
            val first = db.mediaIndexDao().pageByFolder(
                volumeId = volumeId,
                folderPath = folder,
                includeVideos = true,
                afterModified = null,
                afterSortId = 0L,
                afterPath = "",
                limit = 25,
            )
            assertEquals(25, first.size)
            // 同一秒桶里必须是 path 倒序（0007 > 0006 > …）
            assertEquals("1200 号最大 modified 在前", "/storage/$volumeId/$folder/1200.jpg", first.first().path)
        } finally {
            db.close()
        }
    }

    @Test
    fun deleteRefs_syncsFolderCountImmediately() = runBlocking {
        val db = openMemory()
        try {
            val rows = seedRows()
            db.mediaIndexDao().upsert(rows)
            assertEquals(rows.size, db.mediaIndexDao().countByVolume(volumeId))

            val victims = rows.take(50).map { it.path }
            db.mediaIndexDao().deleteRefs(volumeId, victims)

            assertEquals("删 50 行后计数立刻同步", rows.size - 50, db.mediaIndexDao().countByVolume(volumeId))
            assertEquals(rows.size - 50, db.mediaIndexDao().rowsByFolder(volumeId, folder, includeVideos = true).size)
            val survivor = victims.toSet()
            val paged = db.mediaIndexDao().pageByFolder(
                volumeId, folder, includeVideos = true, afterModified = null, afterSortId = 0L,
                afterPath = "", limit = rows.size,
            )
            assertTrue("删掉的行不许再出现在分页里", paged.none { it.path in survivor })
        } finally {
            db.close()
        }
    }

    @Test
    fun pageByFolder_includeVideosFalseHidesVideos() = runBlocking {
        val db = openMemory()
        try {
            val rows = seedRows(count = 40) + seedRows(count = 3).map {
                it.copy(path = it.path.replace(".jpg", ".mp4"), name = it.name.replace(".jpg", ".mp4"), isVideo = true)
            }
            db.mediaIndexDao().upsert(rows)
            val imagesOnly = db.mediaIndexDao().pageByFolder(
                volumeId, folder, includeVideos = false, afterModified = null, afterSortId = 0L,
                afterPath = "", limit = 100,
            )
            assertEquals(40, imagesOnly.size)
            assertTrue("不许混进视频", imagesOnly.none { it.isVideo })
        } finally {
            db.close()
        }
    }
}
