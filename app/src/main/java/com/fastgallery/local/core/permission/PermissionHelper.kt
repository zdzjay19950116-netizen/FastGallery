package com.fastgallery.local.core.permission

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import androidx.core.content.ContextCompat

/**
 * P6 的权限口径（§9.1 权限矩阵）。
 *
 * 只做"判断"，不做"弹窗"：所有 `Build.VERSION.SDK_INT` 分档都收在这里，
 * UI 与 DeleteStrategy 只问结论，不自己写版本判断（§17.6 禁止散落）。
 *
 * 读取权限本身仍由 [PermissionGate] 定义，这里只做状态归类，不重复维护一份权限表。
 */
object PermissionHelper {

    /** 读取权限的三档状态：完整 / 只授权了部分照片（Android 14+）/ 没有 */
    enum class ReadAccess { FULL, PARTIAL, NONE }

    /** 有「所有文件访问」才能直删、才能碰 SD 卡（自用侧载，不上架，§3.1） */
    fun canDeleteDirectly(): Boolean = Environment.isExternalStorageManager()

    /**
     * Android 14+ 用户选了"仅允许选择部分照片"：此时只能看到被勾选的那几张，
     * 顶部要给一条重新申请的说明条（§9.4）。
     */
    fun isPartialPhotoAccess(context: Context): Boolean = readAccess(context) == ReadAccess.PARTIAL

    fun readAccess(context: Context): ReadAccess = when {
        Build.VERSION.SDK_INT >= 34 -> when {
            granted(context, Manifest.permission.READ_MEDIA_IMAGES) -> ReadAccess.FULL
            granted(context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) -> ReadAccess.PARTIAL
            else -> ReadAccess.NONE
        }
        Build.VERSION.SDK_INT >= 33 ->
            if (granted(context, Manifest.permission.READ_MEDIA_IMAGES)) ReadAccess.FULL else ReadAccess.NONE
        else ->
            if (granted(context, Manifest.permission.READ_EXTERNAL_STORAGE)) ReadAccess.FULL else ReadAccess.NONE
    }

    /** 重新申请完整读取权限时交给 launcher 的集合（含"部分照片"那项，否则 14+ 不会弹完整选择） */
    fun fullReadPermissions(): Array<String> = PermissionGate.readPermissions()

    /** 系统确认框的批次大小：单批 200，绝不一次塞 2000（§9.2） */
    const val SYSTEM_DELETE_CHUNK = 200

    /** targetSdk 36 下单次 createDeleteRequest 的硬上限，超过直接抛 IllegalArgumentException */
    const val SYSTEM_DELETE_MAX = 2000

    private fun granted(context: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
}
