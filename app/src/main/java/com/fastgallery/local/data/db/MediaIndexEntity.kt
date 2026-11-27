package com.fastgallery.local.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import com.fastgallery.local.data.media.MediaEntry
import com.fastgallery.local.data.media.MediaItem

/**
 * SD4：文件级索引的最小集合（`media_index`）。
 *
 * SD4 只拿它做两件事：判断"这个文件能不能不嗅探直接复用"（`size + modified` 没变），
 * 以及目录整段跳过时把行直接吐回扫描结果。
 *
 * 字段刻意按 SD3 交接 §9.1 的形状留全（`path` 就是绝对路径 = `MediaEntry.ref`），
 * 这样 SD3 换键集分页时不用再迁一次库：
 * - 主键 `(volumeId, path)`：一个文件一行，`path` 卡上就是绝对路径；
 * - `folderPath`：相对路径，根目录 = ""；
 * - `modified` 存秒，`size` 存字节，与 `MediaEntry` 完全同口径。
 *
 * 索引 `idx_media_folder` 的顺序是 `(volumeId, folderPath, modified DESC, path)`：
 * SD3 的键集分页要 `(modified, path)` 二元组，`path` 必须进排序，否则同一秒内多张图会漏/重。
 *
 * SD3 再加一条 `idx_media_time(volumeId, modified, path)`：`idx_media_folder` 的 `folderPath`
 * 在中间，"全部照片"（不限目录）那条分页用不上它，不加索引就是每翻一页对 4 万行全排序。
 */
@Entity(
    tableName = "media_index",
    primaryKeys = ["volumeId", "path"],
    indices = [
        Index(
            name = "idx_media_folder",
            value = ["volumeId", "folderPath", "modified", "path"],
        ),
        Index(
            name = "idx_media_time",
            value = ["volumeId", "modified", "path"],
        ),
    ],
)
data class MediaIndexEntity(
    @ColumnInfo(name = "volumeId")
    val volumeId: String,
    /** 绝对路径，等价于 `MediaEntry.ref`（卡上永远是文件路径，不是 content URI） */
    @ColumnInfo(name = "path")
    val path: String,
    @ColumnInfo(name = "name")
    val name: String,
    /** 相对路径，根目录 = "" */
    @ColumnInfo(name = "folderPath")
    val folderPath: String,
    @ColumnInfo(name = "modified")
    val modified: Long,
    @ColumnInfo(name = "size")
    val size: Long,
    @ColumnInfo(name = "isVideo")
    val isVideo: Boolean,
    @ColumnInfo(name = "durationMs")
    val durationMs: Long,
    @ColumnInfo(name = "mime")
    val mime: String?,
    @ColumnInfo(name = "thumbUri")
    val thumbUri: String?,
)

/**
 * SD4：索引行还原成扫描结果。
 *
 * `ref` 取绝对路径 —— 卡上删除 / FileProvider / 查看器仍按文件路径走，和 SD2 的口径一致。
 */
fun MediaIndexEntity.toMediaEntry(): MediaEntry = MediaEntry(
    volumeId = volumeId,
    folderPath = folderPath,
    ref = path,
    modified = modified,
    size = size,
    mimeType = mime,
    isVideo = isVideo,
    durationMs = durationMs,
    path = path,
    thumbUri = thumbUri,
)

/**
 * SD3：索引行还原成网格项（键集分页源直接吃这个）。
 *
 * `sortId` 固定 0 —— 卡上文件没有 `_ID`，与 [MediaEntry] 走内存分页时的口径一致；
 * `ref` 仍是绝对路径，删除 / FileProvider / 查看器一行不改。
 */
fun MediaIndexEntity.toMediaItem(): MediaItem = MediaItem(
    ref = path,
    name = name,
    modified = modified,
    sizeBytes = size,
    volumeId = volumeId,
    isRemovable = true,
    sortId = 0L,
    mimeType = mime,
    isVideo = isVideo,
    durationMs = durationMs,
    thumbUri = thumbUri,
)
