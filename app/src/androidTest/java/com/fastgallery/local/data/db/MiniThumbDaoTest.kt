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
 * SD7：`mini_thumb` 表的读写与删除同步（真机 `:memory:` 库）。
 *
 * 这张表是**独立表**，所以额外要验一条：写它不会碰到 `folder_index`（冷启动快照的数据源）。
 */
@RunWith(AndroidJUnit4::class)
class MiniThumbDaoTest {

    private val ctx: Context = ApplicationProvider.getApplicationContext()

    private fun openMemory(): GalleryDatabase =
        Room.inMemoryDatabaseBuilder(ctx, GalleryDatabase::class.java).build()

    private fun row(path: String, modified: Long = 1_700_000_000L) = MiniThumbEntity(
        volumeId = "8348-141F",
        path = path,
        bytes = byteArrayOf(0x52, 0x49, 0x46, 0x46),
        srcRef = "/storage/8348-141F/$path/01.jpg",
        srcModified = modified,
        createdAt = 1_700_000_500L,
    )

    @Test
    fun upsertAndReadBack() = runBlocking {
        val db = openMemory()
        try {
            db.miniThumbDao().upsert(listOf(row("DCIM/A"), row("DCIM/B"), row("DCIM/C")))
            assertEquals(3, db.miniThumbDao().count())
            val all = db.miniThumbDao().all().associateBy { it.path }
            assertTrue(all["DCIM/B"]!!.bytes.contentEquals(byteArrayOf(0x52, 0x49, 0x46, 0x46)))
            assertEquals("/storage/8348-141F/DCIM/B/01.jpg", all["DCIM/B"]!!.srcRef)

            // 同一个目录再写一次 = 覆盖（主键 volumeId+path），不该变成两行
            db.miniThumbDao().upsert(listOf(row("DCIM/B", modified = 1_700_000_999L)))
            assertEquals(3, db.miniThumbDao().count())
            assertEquals(
                1_700_000_999L,
                db.miniThumbDao().byVolume("8348-141F").first { it.path == "DCIM/B" }.srcModified,
            )
        } finally {
            db.close()
        }
    }

    @Test
    fun deleteFoldersAndVolume() = runBlocking {
        val db = openMemory()
        try {
            db.miniThumbDao().upsert((1..5).map { row("DCIM/F000$it") })
            db.miniThumbDao().deleteFolders("8348-141F", listOf("DCIM/F0001", "DCIM/F0002"))
            assertEquals(3, db.miniThumbDao().count())
            db.miniThumbDao().deleteVolume("8348-141F")
            assertEquals(0, db.miniThumbDao().count())
        } finally {
            db.close()
        }
    }

    @Test
    fun miniThumbDoesNotTouchFolderIndex() = runBlocking {
        val db = openMemory()
        try {
            db.folderIndexDao().upsert(
                listOf(
                    FolderIndexEntity(
                        volumeId = "8348-141F",
                        path = "DCIM/A",
                        displayName = "A",
                        imageCount = 8,
                        videoCount = 0,
                        coverRefs = "/storage/8348-141F/DCIM/A/01.jpg",
                        latestModified = 1_700_000_000L,
                        scannedAt = 1_700_000_500L,
                    ),
                ),
            )
            db.miniThumbDao().upsert(listOf(row("DCIM/A")))
            db.miniThumbDao().deleteVolume("8348-141F")
            val folders = db.folderIndexDao().all()
            assertEquals("mini_thumb 的写删都不许动 folder_index", 1, folders.size)
            assertEquals(8, folders.first().imageCount)
        } finally {
            db.close()
        }
    }
}
