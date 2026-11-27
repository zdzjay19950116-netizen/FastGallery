package com.fastgallery.local.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity

/**
 * SD4：目录级增量扫描的指纹表（`dir_index`）。
 *
 * 一行 = 一张卡上的一个目录。`mtime` / `fileCount` / `dirCount` 三个值一起当"这个目录没变过"的证据：
 * - exFAT / FAT32 的目录 mtime 精度只有 2 秒，所以不能只看 mtime；
 * - "原地改内容不改 mtime"这类场景也靠计数（改了内容大小会变，但计数不变——这条由每周一次全量复核兜）。
 *
 * `path` 是**相对**卡根目录的路径（根目录用空串），与 `folder_index` / `MediaEntry.folderPath` 同口径。
 * `mtime` 存秒（与 `MediaEntry.modified` 一致），`scannedAt` 存毫秒（只看先后，不参与判定）。
 *
 * 表形状按 SD3 交接 §9.1 定死，SD3 接手时不需要再迁移。
 */
@Entity(tableName = "dir_index", primaryKeys = ["volumeId", "path"])
data class DirIndexEntity(
    @ColumnInfo(name = "volumeId")
    val volumeId: String,
    @ColumnInfo(name = "path")
    val path: String,
    @ColumnInfo(name = "mtime")
    val mtime: Long,
    @ColumnInfo(name = "fileCount")
    val fileCount: Int,
    @ColumnInfo(name = "dirCount")
    val dirCount: Int,
    @ColumnInfo(name = "scannedAt")
    val scannedAt: Long,
)
