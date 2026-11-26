package com.fastgallery.local.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * 删除没落实的条目（§9.3 第 1 条 / §9.6 拔卡异常）。
 *
 * 典型来源两种：
 * 1. 删除完成后 1 秒复查发现文件还在（ROM 拦截、权限被改）
 * 2. 拔卡瞬间 File.delete 抛 IOException，卡拔了没法确认，只能先记账
 *
 * 下次启动或卡重新挂载时复查：还在就留着（算欠账），没了就删行。
 */
@Entity(tableName = "pending_delete")
data class PendingDeleteEntity(
    @PrimaryKey
    @ColumnInfo(name = "ref")
    val ref: String,
    @ColumnInfo(name = "displayName")
    val displayName: String,
    @ColumnInfo(name = "volumeId")
    val volumeId: String,
    @ColumnInfo(name = "isRemovable")
    val isRemovable: Boolean,
    @ColumnInfo(name = "notedAt")
    val notedAt: Long,
    @ColumnInfo(name = "reason")
    val reason: String,
)
