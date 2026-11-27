package com.fastgallery.local.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity

/**
 * SD7：**目录级** 96px 微型缩略图（计划书 SD7「MiniThumb」，用户拍板选 B）。
 *
 * 一个目录只存一张，用 [com.fastgallery.local.ui.folders.FolderListItem.Card.coverRefs] 的第一张
 * （也就是封面主图）压成 96px WebP，约 1–3KB；1500 个目录总共 3–5MB。
 *
 * **为什么单独一张表，而不是给 `folder_index` 加一列**（两个硬理由）：
 * 1. `folder_index` 的冷启动快照是 `SELECT *`（`readSnapshot` 一次读 1500 行），
 *    多一列 blob 就等于每次冷启动多读 3–5MB，SD3 那 88–101ms 的二次冷启动会被拖慢；
 * 2. SD4/SD3 交接里对 `folder_index` 的承诺是"一字不动"（迁移不重建缓存），
 *    单独建表让 `MIGRATION_5_6` 继续维持"只加新表、不动旧表"的风格，迁移失败也能安全重试。
 *
 * 失效口径：[srcModified] 存生成时该目录的 `latestModified`。目录里增删/换图后
 * `folder_index.latestModified` 会变，和这里不一致 → 视为过期，下次补生成。
 */
@Entity(tableName = "mini_thumb", primaryKeys = ["volumeId", "path"])
data class MiniThumbEntity(
    @ColumnInfo(name = "volumeId")
    val volumeId: String,
    /** 相对路径，与 `folder_index.path` 同口径（根目录 = ""） */
    @ColumnInfo(name = "path")
    val path: String,
    /** 96px WebP 字节（解码后由 ImageView 放大铺满整卡） */
    @ColumnInfo(name = "bytes")
    val bytes: ByteArray,
    /** 生成时用的那张封面图（绝对路径 / content URI），排查"糊成一片"时能对上文件 */
    @ColumnInfo(name = "srcRef")
    val srcRef: String,
    /** 生成时该目录的 `latestModified`，用于判断过期 */
    @ColumnInfo(name = "srcModified")
    val srcModified: Long,
    @ColumnInfo(name = "createdAt")
    val createdAt: Long,
) {
    // ByteArray 的默认 equals 是引用比较，data class 需要显式改掉，否则测试与 set 去重都不对
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MiniThumbEntity) return false
        return volumeId == other.volumeId &&
            path == other.path &&
            srcRef == other.srcRef &&
            srcModified == other.srcModified &&
            createdAt == other.createdAt &&
            bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int {
        var result = volumeId.hashCode()
        result = 31 * result + path.hashCode()
        result = 31 * result + bytes.contentHashCode()
        return result
    }
}
