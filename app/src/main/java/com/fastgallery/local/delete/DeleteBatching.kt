package com.fastgallery.local.delete

/**
 * `content://` 批量删除要用到的三段纯计算（§9.2 第 2 条的性能上限）。
 *
 * 单独拎出来是为了能进 JVM 单测：`DeleteEngine` 一旦碰 ContentResolver 就只能上仪器测试，
 * 而字符串切分、SQL 片段拼装这些最容易写错的部分，用纯函数测最便宜。
 */
object DeleteBatching {

    /** 每批 id 数量：100 条一批 + 4 路并发，模拟器实测 500 张约 1.1 秒 */
    const val CHUNK = 100

    /** `content://media/external/images/media/123` → `content://media/external/images/media` */
    fun collectionOf(ref: String): String = ref.substringBeforeLast('/')

    /** `content://media/external/images/media/123` → `123`；不是数字就返回 null（退回逐条删） */
    fun idOf(ref: String): Long? = ref.substringAfterLast('/').toLongOrNull()

    /** `_id IN (1,2,3)`。这里手写 `_id` 而不是引用 `MediaStore.MediaColumns._ID`，纯粹为了 JVM 单测能跑 */
    fun selectionOf(ids: List<Long>): String = "_id IN (${ids.joinToString(",")})"
}

