package com.fastgallery.local.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

/**
 * 只有两张表：卷 + 文件夹索引。P2 不落 media_index（那是网格页的事，P3）。
 * 数据库是懒打开的：第一次访问在 IO 线程，Application 启动时不要碰它。
 */
@Database(
    entities = [VolumeEntity::class, FolderIndexEntity::class],
    version = 1,
    exportSchema = false,
)
abstract class GalleryDatabase : RoomDatabase() {

    abstract fun volumeDao(): VolumeDao

    abstract fun folderIndexDao(): FolderIndexDao

    companion object {
        private const val NAME = "fastgallery.db"

        fun open(context: Context): GalleryDatabase =
            Room.databaseBuilder(context, GalleryDatabase::class.java, NAME)
                .build()
    }
}
