package com.fastgallery.local.core.permission

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.core.content.ContextCompat

/**
 * 权限判定的唯一入口。P2 只用到"能不能读 + 能不能碰外部卷"，
 * 删除相关的分支（P6）继续加在这个对象里，不要散到 UI。
 */
object PermissionGate {

    /** 按 API 分档的读取权限集合（API 34 起多一个"仅选择部分照片"） */
    fun readPermissions(): Array<String> = when {
        Build.VERSION.SDK_INT >= 34 -> arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
        )
        Build.VERSION.SDK_INT >= 33 -> arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO,
        )
        else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    /**
     * 只要有一项读取权限被授予就算"能读"：API 34 上用户选"部分照片"时，
     * 只有 READ_MEDIA_VISUAL_USER_SELECTED 是授予的，此时仍要能进首屏（顶部给说明条）。
     */
    fun hasReadPermission(context: Context): Boolean = readPermissions().any { permission ->
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    }

    /** MANAGE_EXTERNAL_STORAGE 的实际状态（API 30+ 才有） */
    fun hasAllFilesAccess(): Boolean = Environment.isExternalStorageManager()

    /**
     * 打开"所有文件访问"设置页。国产 ROM 上入口深浅不一（§10），按顺序试多个 Intent。
     */
    fun allFilesAccessIntents(context: Context): List<Intent> {
        val packageUri = Uri.parse("package:${context.packageName}")
        return listOf(
            Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, packageUri),
            Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION, packageUri),
            Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri),
        )
    }
}
