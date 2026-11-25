package com.fastgallery.local.image

import java.security.MessageDigest

/**
 * 缩略图缓存键（§6.1）：`ref + 目标边长 + modified`。
 *
 * 为什么必须带 modified：手机里同名覆盖、编辑保存的照片路径不变，只靠 ref 会把旧图缓存下来。
 * 为什么带边长：同一张图在 4 列和 6 列下解码尺寸不同，键不同才不会取到糊的图。
 *
 * 抽成纯函数是为了能在 JVM 单测里验证（不碰 android.graphics）。
 */
object ThumbKeys {

    /** 内存/L1 用的可读键，形如 `id:w×h:modified` */
    fun memoryKey(ref: String, targetPx: Int, modified: Long): String = "$ref:$targetPx:$modified"

    /** L2 磁盘文件名：把上面的键 sha1 成定长十六进制，避免文件名过长/含非法字符 */
    fun diskName(ref: String, targetPx: Int, modified: Long): String =
        sha1(memoryKey(ref, targetPx, modified)) + DISK_SUFFIX

    private fun sha1(value: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString(separator = "") { byte -> "%02x".format(byte) }
    }

    const val DISK_SUFFIX = ".webp"
}
