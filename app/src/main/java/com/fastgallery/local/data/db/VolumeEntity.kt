package com.fastgallery.local.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * 卷表。uuid / 描述 / 是否可移动 / 最后扫描时间（§5.3、§5.5）。
 * 卷不在了就删行，文件夹页不回显灰条。
 */
@Entity(tableName = "volumes")
data class VolumeEntity(
    @PrimaryKey
    @ColumnInfo(name = "volumeId")
    val volumeId: String,
    @ColumnInfo(name = "mediaStoreName")
    val mediaStoreName: String,
    @ColumnInfo(name = "description")
    val description: String,
    @ColumnInfo(name = "rootPath")
    val rootPath: String,
    @ColumnInfo(name = "isRemovable")
    val isRemovable: Boolean,
    @ColumnInfo(name = "lastScanAt")
    val lastScanAt: Long,
)
