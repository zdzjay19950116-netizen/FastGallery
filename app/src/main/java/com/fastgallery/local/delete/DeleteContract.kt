package com.fastgallery.local.delete

/**
 * 删除方式（§2.2 的删除确认行）：确认一次 / 直接删 / 移入回收站。
 *
 * key 落进 SharedPreferences，改枚举名不影响已存的设置。
 */
enum class DeleteMode(val key: String) {
    CONFIRM("confirm"),
    DIRECT("direct"),
    TRASH("trash"),
}

/**
 * 删除的最小单元。刻意不复用 [com.fastgallery.local.data.media.MediaItem]：
 * 删除层不该依赖网格的分页模型，UI 只做一次字段搬运。
 *
 * ref 的两种形态（与 P3/P5 一致）：
 * - `content://`：内置卷，走 MediaStore 删
 * - 绝对路径：卡上直扫出来的文件，走 File.delete() + scanFile
 */
data class DeleteItem(
    val ref: String,
    val name: String,
    val volumeId: String,
    val isRemovable: Boolean,
    val isVideo: Boolean,
) {
    val isContent: Boolean get() = ref.startsWith("content://")
}

/** 失败原因。UI 只按这个枚举翻译文案，不在代码里散写中文（§4 命名规范） */
enum class DeleteFailureReason {
    NO_PERMISSION,
    READ_ONLY,
    UNMOUNTED,
    OCCUPIED,
    ROM_BLOCKED,
    NO_SOURCE,
    UNVERIFIED,
    UNKNOWN,
}

data class DeleteFailure(
    val item: DeleteItem,
    val reason: DeleteFailureReason,
    val detail: String? = null,
)

/**
 * 一次删除的结果。
 *
 * - removed：已经确认"调用成功"的项，UI 立刻从列表里摘掉（不等 1 秒复查，保住手感）
 * - trashedIds：进了回收站的记录 id，用于撤销
 * - needsConfirm：需要交给系统 `createDeleteRequest` 的项（没有全盘权限或被 ROM 拦下）
 * - failures：确定失败的项
 */
data class DeleteOutcome(
    val requested: Int = 0,
    val removed: List<DeleteItem> = emptyList(),
    val trashedIds: List<Long> = emptyList(),
    val needsConfirm: List<DeleteItem> = emptyList(),
    val failures: List<DeleteFailure> = emptyList(),
    val elapsedMs: Long = 0L,
)
