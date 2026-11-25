package com.fastgallery.local.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity

/**
 * 文件夹索引。主键是 (volumeId, path)（§5.5 的数据模型调整）：
 * 同一个 "DCIM/Camera" 在内置卷和卡上是两个不同的文件夹，必须分开。
 *
 * coverRefs：最多 4 个封面的引用，'\n' 分隔；形态见 MediaEntry.ref。
 * videoCount：字段先留好，P5 做视频聚合时再填，P2 恒为 0。
 */
@Entity(tableName = "folder_index", primaryKeys = ["volumeId", "path"])
data class FolderIndexEntity(
    @ColumnInfo(name = "volumeId")
    val volumeId: String,
    @ColumnInfo(name = "path")
    val path: String,
    @ColumnInfo(name = "displayName")
    val displayName: String,
    @ColumnInfo(name = "imageCount")
    val imageCount: Int,
    @ColumnInfo(name = "videoCount")
    val videoCount: Int,
    @ColumnInfo(name = "coverRefs")
    val coverRefs: String,
    @ColumnInfo(name = "latestModified")
    val latestModified: Long,
    @ColumnInfo(name = "scannedAt")
    val scannedAt: Long,
)

/** 封面引用列表（'\n' 分隔，空串 = 没有封面） */
fun FolderIndexEntity.coverRefList(): List<String> =
    if (coverRefs.isBlank()) emptyList() else coverRefs.split('\n').filter { it.isNotBlank() }
