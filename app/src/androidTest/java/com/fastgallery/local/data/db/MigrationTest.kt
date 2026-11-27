package com.fastgallery.local.data.db

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * SD7：库升级的仪器测试（计划书 §4.7 第 2 条）—— 造一个 **v3** 的库，用生产同一套迁移开到当前版本。
 *
 * 为什么不用 `MigrationTestHelper`：SD4–SD6 一直 `exportSchema = false`，仓库里没有 v3 的 schema JSON，
 * helper 无从建库。这里改成手工写 v3 的 DDL（五张表的建表语句从 v5 那次 Room 生成物里抄下来，
 * 这几张表从 v1/v2/v3 起**一字未变**），升级后由 Room 自己的迁移校验兜底 —— 表结构对不上会直接抛
 * `IllegalStateException`，测试不需要额外断言表结构。
 *
 * 钉住的承诺（SD4 与 SD3 都写过这句话）：
 * 1. 升级只加两张新表（+2 条索引），**`folder_index` 的行数与内容一行都不许动**（冷启动缓存靠它）；
 * 2. 升级后 `dir_index` / `media_index` 存在且为空，等下一次扫描去填；
 * 3. 迁移完能在新表上正常读写（不是"表建了但 DAO 打不开"）。
 */
@RunWith(AndroidJUnit4::class)
class MigrationTest {

    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val dbName = "sd7-mig.db"
    private val volumeId = "8348-141F"

    /** v3 时点的五张表：`volumes` + `folder_index`（v1）+ `trash_meta`/`pending_delete`（v2）+ `hidden_folder`（v3） */
    private val v3Tables = listOf(
        "CREATE TABLE IF NOT EXISTS `volumes` (`volumeId` TEXT NOT NULL, `mediaStoreName` TEXT NOT NULL, " +
            "`description` TEXT NOT NULL, `rootPath` TEXT NOT NULL, `isRemovable` INTEGER NOT NULL, " +
            "`lastScanAt` INTEGER NOT NULL, PRIMARY KEY(`volumeId`))",
        "CREATE TABLE IF NOT EXISTS `folder_index` (`volumeId` TEXT NOT NULL, `path` TEXT NOT NULL, " +
            "`displayName` TEXT NOT NULL, `imageCount` INTEGER NOT NULL, `videoCount` INTEGER NOT NULL, " +
            "`coverRefs` TEXT NOT NULL, `latestModified` INTEGER NOT NULL, `scannedAt` INTEGER NOT NULL, " +
            "PRIMARY KEY(`volumeId`, `path`))",
        "CREATE TABLE IF NOT EXISTS `trash_meta` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
            "`originalPath` TEXT NOT NULL, `originalRef` TEXT NOT NULL, `displayName` TEXT NOT NULL, " +
            "`trashedPath` TEXT NOT NULL, `sizeBytes` INTEGER NOT NULL, `deletedAt` INTEGER NOT NULL, " +
            "`isVideo` INTEGER NOT NULL, `volumeId` TEXT NOT NULL)",
        "CREATE TABLE IF NOT EXISTS `pending_delete` (`ref` TEXT NOT NULL, `displayName` TEXT NOT NULL, " +
            "`volumeId` TEXT NOT NULL, `isRemovable` INTEGER NOT NULL, `notedAt` INTEGER NOT NULL, " +
            "`reason` TEXT NOT NULL, PRIMARY KEY(`ref`))",
        "CREATE TABLE IF NOT EXISTS `hidden_folder` (`volumeId` TEXT NOT NULL, `path` TEXT NOT NULL, " +
            "`createdAt` INTEGER NOT NULL, PRIMARY KEY(`volumeId`, `path`))",
    )

    /** 升级前写进去的目录，升级后要逐字段核对 */
    private val seededFolders = listOf(
        FolderIndexEntity(
            volumeId = volumeId,
            path = "DCIM/FGSD/F0001",
            displayName = "F0001",
            imageCount = 8,
            videoCount = 0,
            coverRefs = "/storage/8348-141F/DCIM/FGSD/F0001/01.jpg\n/storage/8348-141F/DCIM/FGSD/F0001/02.jpg",
            latestModified = 1_700_000_123L,
            scannedAt = 1_700_000_500L,
        ),
        FolderIndexEntity(
            volumeId = volumeId,
            path = "DCIM/Camera",
            displayName = "Camera",
            imageCount = 3,
            videoCount = 1,
            coverRefs = "/storage/8348-141F/DCIM/Camera/a.jpg",
            latestModified = 1_700_000_001L,
            scannedAt = 1_700_000_400L,
        ),
    )

    @Before
    fun setUp() {
        ctx.deleteDatabase(dbName)
        createV3Database()
    }

    @Test
    fun upgradeFromV3_keepsFolderIndexAndAddsIndexTables() {
        val db = GalleryDatabase.open(ctx, dbName)
        try {
            // 第一句读写就会触发 3 → 4 → 5，迁移失败 Room 直接抛异常
            db.openHelper.writableDatabase

            val folders = runBlocking { db.folderIndexDao().all() }
            assertEquals("folder_index 行数必须一行不少", seededFolders.size, folders.size)
            seededFolders.forEach { expected ->
                val actual = folders.firstOrNull { it.volumeId == expected.volumeId && it.path == expected.path }
                    ?: error("folder_index 丢行：${expected.volumeId}/${expected.path}")
                assertEquals("displayName", expected.displayName, actual.displayName)
                assertEquals("imageCount", expected.imageCount, actual.imageCount)
                assertEquals("videoCount", expected.videoCount, actual.videoCount)
                assertEquals("coverRefs", expected.coverRefs, actual.coverRefs)
                assertEquals("latestModified", expected.latestModified, actual.latestModified)
                assertEquals("scannedAt", expected.scannedAt, actual.scannedAt)
            }

            assertTrue(
                "dir_index 应当建好且为空（等下次扫描填）",
                runBlocking { db.dirIndexDao().byVolume(volumeId) }.isEmpty(),
            )
            assertEquals(
                "media_index 应当建好且为空",
                0,
                runBlocking { db.mediaIndexDao().countByVolume(volumeId) },
            )

            val indices = sqliteIndexNames(db)
            assertTrue("idx_media_folder 应存在（MIGRATION_3_4）", "idx_media_folder" in indices)
            assertTrue("idx_media_time 应存在（MIGRATION_4_5）", "idx_media_time" in indices)

            val newTables = sqliteTableNames(db)
            assertTrue("dir_index", "dir_index" in newTables)
            assertTrue("media_index", "media_index" in newTables)
            assertTrue("SD7 的 mini_thumb 应存在（MIGRATION_5_6）", "mini_thumb" in newTables)
            assertEquals(
                "mini_thumb 应当建好且为空（等下次扫描补）",
                0,
                runBlocking { db.miniThumbDao().count() },
            )
        } finally {
            db.close()
        }
    }

    @Test
    fun upgradedDatabase_writesAndPagesNewTables() = runBlocking {
        val db = GalleryDatabase.open(ctx, dbName)
        try {
            db.openHelper.writableDatabase
            val folder = seededFolders.first().path
            db.mediaIndexDao().upsert(
                listOf(
                    mediaRow(folder, "01.jpg", modified = 1_700_000_123L),
                    mediaRow(folder, "02.jpg", modified = 1_700_000_122L),
                ),
            )
            val page = db.mediaIndexDao().pageByFolder(
                volumeId = volumeId,
                folderPath = folder,
                includeVideos = true,
                afterModified = null,
                afterSortId = 0L,
                afterPath = "",
                limit = 10,
            )
            assertEquals("升级后的新表要能读能写", 2, page.size)
            assertEquals("02.jpg", page.last().name)
        } finally {
            db.close()
        }
    }

    // ---------------------------------------------------------------- 造 v3 库

    private fun createV3Database() {
        val file = ctx.getDatabasePath(dbName)
        file.parentFile?.mkdirs()
        file.delete()
        val raw = SQLiteDatabase.openOrCreateDatabase(file, null)
        try {
            v3Tables.forEach { raw.execSQL(it) }
            raw.execSQL(
                "INSERT INTO volumes VALUES(?, ?, ?, ?, ?, ?)",
                arrayOf<Any>(volumeId, "8348-141f", "SD 卡", "/storage/8348-141F", 1, 1_700_000_000L),
            )
            seededFolders.forEach { folder ->
                raw.execSQL(
                    "INSERT INTO folder_index VALUES(?, ?, ?, ?, ?, ?, ?, ?)",
                    arrayOf<Any>(
                        folder.volumeId, folder.path, folder.displayName, folder.imageCount,
                        folder.videoCount, folder.coverRefs, folder.latestModified, folder.scannedAt,
                    ),
                )
            }
            raw.execSQL(
                "INSERT INTO hidden_folder VALUES(?, ?, ?)",
                arrayOf<Any>(volumeId, "Android/data", 1_700_000_000L),
            )
            // 关键：让 Room 认出来这是 v3 的旧库
            raw.version = 3
        } finally {
            raw.close()
        }
    }

    // ---------------------------------------------------------------- 反射查询

    private fun sqliteTableNames(db: GalleryDatabase): Set<String> =
        queryColumn(db, "SELECT name FROM sqlite_master WHERE type = 'table'")

    private fun sqliteIndexNames(db: GalleryDatabase): Set<String> =
        queryColumn(db, "SELECT name FROM sqlite_master WHERE type = 'index'")

    private fun queryColumn(db: GalleryDatabase, sql: String): Set<String> {
        val out = HashSet<String>()
        db.openHelper.readableDatabase.query(sql).use { cursor ->
            while (cursor.moveToNext()) {
                cursor.getString(0)?.let { out.add(it) }
            }
        }
        return out
    }

    private fun mediaRow(folderPath: String, name: String, modified: Long) = MediaIndexEntity(
        volumeId = volumeId,
        path = "/storage/$volumeId/$folderPath/$name",
        name = name,
        folderPath = folderPath,
        modified = modified,
        size = 1024L,
        isVideo = false,
        durationMs = 0L,
        mime = "image/jpeg",
        thumbUri = null,
    )
}
