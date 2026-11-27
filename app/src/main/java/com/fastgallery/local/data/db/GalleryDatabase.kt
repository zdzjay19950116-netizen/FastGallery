package com.fastgallery.local.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.fastgallery.local.core.log.Lg
import com.fastgallery.local.core.perf.Perf

/**
 * 表：卷 + 文件夹索引 + 回收站元数据 + 删除待复查（P6 起）+ SD4 扫卡索引两张（`dir_index` / `media_index`）。
 * 数据库是懒打开的：第一次访问在 IO 线程，Application 启动时不要碰它。
 *
 * v1 → v2 只加两张新表，`folder_index` 的字段与主键一字不动 —— 迁移不重建缓存，
 * 冷启动首屏的 Room 命中率不受升级影响。
 * v3 → v4（SD4）同样只加两张新表 + 一条索引，`folder_index` 继续不动。
 * v4 → v5（SD3）只给 `media_index` 补一条 `idx_media_time`，**不建表、不改列、不动旧索引**。
 * v5 → v6（SD7）只加 `mini_thumb` 一张新表（目录级 96px 兜底图），`folder_index` 仍然不动 ——
 *   冷启动快照是 `folder_index` 的 `SELECT *`，blob 若挂在它身上，每次冷启动都要多读 3–5MB。
 */
@Database(
    entities = [
        VolumeEntity::class,
        FolderIndexEntity::class,
        TrashMetaEntity::class,
        PendingDeleteEntity::class,
        HiddenFolderEntity::class,
        DirIndexEntity::class,
        MediaIndexEntity::class,
        MiniThumbEntity::class,
    ],
    version = 6,
    exportSchema = false,
)
abstract class GalleryDatabase : RoomDatabase() {

    abstract fun volumeDao(): VolumeDao

    abstract fun folderIndexDao(): FolderIndexDao

    abstract fun trashMetaDao(): TrashMetaDao

    abstract fun pendingDeleteDao(): PendingDeleteDao

    /** P0 补救 R-02：隐藏文件夹只存路径，不碰文件 */
    abstract fun hiddenFolderDao(): HiddenFolderDao

    /** SD4：目录指纹 */
    abstract fun dirIndexDao(): DirIndexDao

    /** SD4：文件级索引（SD3 起接键集分页） */
    abstract fun mediaIndexDao(): MediaIndexDao

    /** SD7：目录级 96px 兜底图（独立一张表，不进 `folder_index` 的冷启动快照） */
    abstract fun miniThumbDao(): MiniThumbDao

    companion object {
        private const val NAME = "fastgallery.db"

        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `trash_meta` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`originalPath` TEXT NOT NULL, " +
                        "`originalRef` TEXT NOT NULL, " +
                        "`displayName` TEXT NOT NULL, " +
                        "`trashedPath` TEXT NOT NULL, " +
                        "`sizeBytes` INTEGER NOT NULL, " +
                        "`deletedAt` INTEGER NOT NULL, " +
                        "`isVideo` INTEGER NOT NULL, " +
                        "`volumeId` TEXT NOT NULL)",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `pending_delete` (" +
                        "`ref` TEXT NOT NULL, " +
                        "`displayName` TEXT NOT NULL, " +
                        "`volumeId` TEXT NOT NULL, " +
                        "`isRemovable` INTEGER NOT NULL, " +
                        "`notedAt` INTEGER NOT NULL, " +
                        "`reason` TEXT NOT NULL, " +
                        "PRIMARY KEY(`ref`))",
                )
                Lg.i("db migrated 1 -> 2 (trash_meta, pending_delete)")
            }
        }

        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `hidden_folder` (" +
                        "`volumeId` TEXT NOT NULL, " +
                        "`path` TEXT NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`volumeId`, `path`))",
                )
                Lg.i("db migrated 2 -> 3 (hidden_folder)")
            }
        }

        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // SD4：只建新表 + 新索引，`folder_index` 一字不动（冷启动缓存不受影响）
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `dir_index` (" +
                        "`volumeId` TEXT NOT NULL, " +
                        "`path` TEXT NOT NULL, " +
                        "`mtime` INTEGER NOT NULL, " +
                        "`fileCount` INTEGER NOT NULL, " +
                        "`dirCount` INTEGER NOT NULL, " +
                        "`scannedAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`volumeId`, `path`))",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `media_index` (" +
                        "`volumeId` TEXT NOT NULL, " +
                        "`path` TEXT NOT NULL, " +
                        "`name` TEXT NOT NULL, " +
                        "`folderPath` TEXT NOT NULL, " +
                        "`modified` INTEGER NOT NULL, " +
                        "`size` INTEGER NOT NULL, " +
                        "`isVideo` INTEGER NOT NULL, " +
                        "`durationMs` INTEGER NOT NULL, " +
                        "`mime` TEXT, " +
                        "`thumbUri` TEXT, " +
                        "PRIMARY KEY(`volumeId`, `path`))",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `idx_media_folder` ON `media_index` " +
                        "(`volumeId`, `folderPath`, `modified`, `path`)",
                )
                Lg.i("db migrated 3 -> 4 (dir_index, media_index)")
            }
        }

        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // SD3：只补"全部照片"分页要用的时间索引；旧表、旧索引、旧数据一律不动
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `idx_media_time` ON `media_index` " +
                        "(`volumeId`, `modified`, `path`)",
                )
                Lg.i("db migrated 4 -> 5 (idx_media_time)")
                // release 包看不到 Lg.i：这里补一条 Perf 打点，验收时用 logcat 证明迁移真的跑过
                Perf.mark("db.migrate", "from" to 4, "to" to 5)
            }
        }

        private val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // SD7：只建一张新表。`folder_index` 一字不动 —— 见类注释里的两条理由
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `mini_thumb` (" +
                        "`volumeId` TEXT NOT NULL, " +
                        "`path` TEXT NOT NULL, " +
                        "`bytes` BLOB NOT NULL, " +
                        "`srcRef` TEXT NOT NULL, " +
                        "`srcModified` INTEGER NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`volumeId`, `path`))",
                )
                Lg.i("db migrated 5 -> 6 (mini_thumb)")
                Perf.mark("db.migrate", "from" to 5, "to" to 6)
            }
        }

        fun open(context: Context): GalleryDatabase = builder(context, NAME).build()

        /**
         * SD7：仪器测试用**同一套迁移**打开临时库（如 `sd7-mig.db`），验完即删。
         *
         * 生产代码只走 [open]；这里单独留一个入口，是为了让迁移测试不必覆盖
         * 设备上真实的 `fastgallery.db`（那会把验收要用的索引一起清掉）。
         */
        @androidx.annotation.VisibleForTesting
        fun open(context: Context, name: String): GalleryDatabase = builder(context, name).build()

        private fun builder(context: Context, name: String): RoomDatabase.Builder<GalleryDatabase> =
            Room.databaseBuilder(context, GalleryDatabase::class.java, name)
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6)
    }
}
