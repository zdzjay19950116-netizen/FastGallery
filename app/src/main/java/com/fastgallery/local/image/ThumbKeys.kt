package com.fastgallery.local.image

import java.security.MessageDigest

/**
 * 缩略图缓存键（§6.1）：`ref + 目标边长 + modified`，SD5 再加一个 **phase 维度**。
 *
 * 为什么必须带 modified：手机里同名覆盖、编辑保存的照片路径不变，只靠 ref 会把旧图缓存下来。
 * 为什么带边长：同一张图在 4 列和 6 列下解码尺寸不同，键不同才不会取到糊的图。
 * 为什么加 phase：SD5 两段式加载同一个格子先铺 160px 小图、再替换成列宽精解图，
 * 两段结果绝不能共用键（否则 phase2 会拿到糊图、phase1 会拿到大图白占内存）。
 *
 * [Phase.EXACT] 的键**保持 P3 的老格式**（不带后缀）：升级后已有的 `cacheDir/thumbs`
 * 命中率不掉，只有新增的 [Phase.SMALL] 才多一个后缀、落在自己的目录里。
 *
 * 抽成纯函数是为了能在 JVM 单测里验证（不碰 android.graphics）。
 */
object ThumbKeys {

    enum class Phase(val tag: String) {
        /** phase2：列宽精解（P3 起就在用，键格式不许变） */
        EXACT(""),

        /** phase1：≤160px 的"先顶上"小图 */
        SMALL("#s"),
    }

    /** 内存/L1 用的可读键，形如 `id:300:100`（精解）/ `id:160:100#s`（小图） */
    fun memoryKey(
        ref: String,
        targetPx: Int,
        modified: Long,
        phase: Phase = Phase.EXACT,
    ): String = "$ref:$targetPx:$modified${phase.tag}"

    /** L2 磁盘文件名：把上面的键 sha1 成定长十六进制，避免文件名过长/含非法字符 */
    fun diskName(
        ref: String,
        targetPx: Int,
        modified: Long,
        phase: Phase = Phase.EXACT,
    ): String = sha1(memoryKey(ref, targetPx, modified, phase)) + DISK_SUFFIX

    private fun sha1(value: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString(separator = "") { byte -> "%02x".format(byte) }
    }

    const val DISK_SUFFIX = ".webp"
}
