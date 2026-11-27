package com.fastgallery.local.data.media

import android.content.Context
import android.os.Environment
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import java.io.File

/**
 * 一个存储卷。id 是稳定标识：
 * - 内置卷固定 "primary"
 * - 可移动卷用 uuid 的大写形式（卡格式化后 uuid 变化 = 新卷，旧缓存自然失效，见 §15）
 *
 * SD2 起多一个 [mediaStoreVolumeName]：拼 MediaStore 集合 URI 要的是**小写**卷名
 * （内置卷 `external_primary`、卡 `8348-141f`），[mediaStoreName] 是库表/日志里的口径（大写），
 * 两者不能混用 —— 拿大写的去 `MediaStore.Images.Media.getContentUri()` 会抛参数异常或查空表。
 */
data class VolumeInfo(
    val id: String,
    val mediaStoreName: String,
    val description: String,
    val rootPath: String,
    val isRemovable: Boolean,
    val isMounted: Boolean,
    val mediaStoreVolumeName: String = mediaStoreName,
) {
    companion object {
        const val PRIMARY_ID = "primary"
        const val PRIMARY_MEDIA_STORE = "external_primary"
    }
}

/**
 * 卷枚举。每次 onResume / 插拔卡都重新枚举一遍，不要缓存结果当常量用。
 */
class VolumeEnumerator(private val context: Context) {

    fun enumerate(): List<VolumeInfo> {
        val sm = context.getSystemService(StorageManager::class.java) ?: return emptyList()
        val result = ArrayList<VolumeInfo>(4)
        for (volume in sm.storageVolumes) {
            val info = volume.toInfo() ?: continue
            if (!info.isMounted) continue
            if (!File(info.rootPath).isDirectory) continue
            result.add(info)
        }
        // 内置卷永远排第一，卡插几根都不影响首屏顺序
        return result.sortedBy { if (it.isRemovable) 1 else 0 }
    }

    private fun StorageVolume.toInfo(): VolumeInfo? {
        val volumeUuid = uuid
        val removable = !volumeUuid.isNullOrBlank()
        val root = runCatching { directory?.absolutePath }.getOrNull() ?: return null
        val id = if (removable) volumeUuid!!.uppercase() else VolumeInfo.PRIMARY_ID
        val mediaStoreName = if (removable) id else VolumeInfo.PRIMARY_MEDIA_STORE
        val state = runCatching { state }.getOrDefault(Environment.MEDIA_REMOVED)
        val description = runCatching { getDescription(context) }.getOrNull().orEmpty()
        return VolumeInfo(
            id = id,
            mediaStoreName = mediaStoreName,
            description = description,
            rootPath = root,
            isRemovable = removable,
            isMounted = state == Environment.MEDIA_MOUNTED,
            mediaStoreVolumeName = resolveMediaStoreVolumeName(removable),
        )
    }

    /**
     * SD2：拼 MediaStore 集合 URI 用的卷名（小写）。
     *
     * 平台给了 `StorageVolume.getMediaStoreVolumeName()`（SDK 36 里是公开方法，minSdk 30 直接调），
     * 返回 `external_primary` / `8348-141f`；个别 ROM 上返回 null 或空串，就退到 uuid 小写。
     * 两条都拿不到时返回内置卷名（只会让卡卷查询查空表，不影响直扫兜底）。
     */
    private fun StorageVolume.resolveMediaStoreVolumeName(removable: Boolean): String {
        if (!removable) return VolumeInfo.PRIMARY_MEDIA_STORE
        val fromPlatform = runCatching { getMediaStoreVolumeName() }.getOrNull()
        if (!fromPlatform.isNullOrBlank()) return fromPlatform
        return uuid?.lowercase()?.takeIf { it.isNotBlank() } ?: VolumeInfo.PRIMARY_MEDIA_STORE
    }
}
