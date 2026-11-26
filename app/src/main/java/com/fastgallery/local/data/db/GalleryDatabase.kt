package com.fastgallery.local.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.fastgallery.local.core.log.Lg

/**
 * 表：卷 + 文件夹索引 + 回收站元数据 + 删除待复查（P6 起）。
 * 数据库是懒打开的：第一次访问在 IO 线程，Application 启动时不要碰它。
 *
 * v1 → v2 只加两张新表，`folder_index` 的字段与主键一字不动 —— 迁移不重建缓存，
 * 冷启动首屏的 Room 命中率不受升级影响。
 */
@Database(
    entities = [
        VolumeEntity::class,
        FolderIndexEntity::class,
        TrashMetaEntity::class,
        PendingDeleteEntity::class,
        HiddenFolderEntity::class,
    ],
    version = 3,
    exportSchema = false,
)
abstract class GalleryDatabase : RoomDatabase() {

    abstract fun volumeDao(): VolumeDao

    abstract fun folderIndexDao(): FolderIndexDao

    abstract fun trashMetaDao(): TrashMetaDao

    abstract fun pendingDeleteDao(): PendingDeleteDao

    /** P0 补救 R-02：隐藏文件夹只存路径，不碰文件 */
    abstract fun hiddenFolderDao(): HiddenFolderDao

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

        fun open(context: Context): GalleryDatabase =
            Room.databaseBuilder(context, GalleryDatabase::class.java, NAME)
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                .build()
    }
}
