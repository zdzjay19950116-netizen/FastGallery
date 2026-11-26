package com.fastgallery.local.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * 私有回收站里的一条记录（§9.2「可选：回收站」/ §5.3 的 `trash_meta`）。
 *
 * 原文件被 rename 进 `filesDir/.trash/<日期>/`，这里只记"从哪来、叫什么、什么时候删的"，
 * 恢复时就靠 originalPath 搬回去，再 scanFile 让系统重新入库。
 *
 * originalRef 留着是为了删除失败时能按 id 复查（content:// 才能查 MediaStore 行）。
 */
@Entity(tableName = "trash_meta")
data class TrashMetaEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long = 0L,
    @ColumnInfo(name = "originalPath")
    val originalPath: String,
    @ColumnInfo(name = "originalRef")
    val originalRef: String,
    @ColumnInfo(name = "displayName")
    val displayName: String,
    @ColumnInfo(name = "trashedPath")
    val trashedPath: String,
    @ColumnInfo(name = "sizeBytes")
    val sizeBytes: Long,
    @ColumnInfo(name = "deletedAt")
    val deletedAt: Long,
    @ColumnInfo(name = "isVideo")
    val isVideo: Boolean,
    @ColumnInfo(name = "volumeId")
    val volumeId: String,
)
