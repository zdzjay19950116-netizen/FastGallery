package com.fastgallery.local.data.prefs

import android.content.Context

/**
 * P5 的两个视频开关（§17.5「与图片混排，设置可关」+ §5.1「默认不显示只有视频的目录」）。
 *
 * 先用 SharedPreferences：P5 不引入 DataStore（§12.1 中途不加库），P6 建设置页后
 * 把界面挪过去即可，key 与默认值保持不变。默认值按计划书定：
 * - showVideos = true：视频与图片同目录混排（F4 的默认）
 * - showVideoFolders = false：只有视频的文件夹默认不出现
 */
class ViewPrefs(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    var showVideos: Boolean
        get() = prefs.getBoolean(KEY_SHOW_VIDEOS, true)
        set(value) {
            prefs.edit().putBoolean(KEY_SHOW_VIDEOS, value).apply()
        }

    var showVideoFolders: Boolean
        get() = prefs.getBoolean(KEY_SHOW_VIDEO_FOLDERS, false)
        set(value) {
            prefs.edit().putBoolean(KEY_SHOW_VIDEO_FOLDERS, value).apply()
        }

    /**
     * 首屏顶部的「全部照片」卡片是否显示，默认 true。
     *
     * 有些用户只用文件夹视角，那条横跨整行的卡片白占一块首屏高度，关掉后第一个文件夹直接顶到工具栏下面。
     * 只是展示口径，不重扫、不影响网格页。
     */
    var showAllPhotosCard: Boolean
        get() = prefs.getBoolean(KEY_SHOW_ALL_PHOTOS_CARD, true)
        set(value) {
            prefs.edit().putBoolean(KEY_SHOW_ALL_PHOTOS_CARD, value).apply()
        }

    /**
     * SD4：最近一次**全量复核**的时间（毫秒），0 = 从没做过。
     *
     * 增量扫描的目录指纹在 FAT 上有一类漏检（"原地改内容不改 mtime"、2 秒精度窗口内删了又加），
     * 所以每 7 天强制来一次全量；用户点"重建索引"时把它清零，下次刷新立刻全量。
     */
    var lastFullScanAt: Long
        get() = prefs.getLong(KEY_LAST_FULL_SCAN_AT, 0L)
        set(value) {
            prefs.edit().putLong(KEY_LAST_FULL_SCAN_AT, value).apply()
        }

    private companion object {
        const val NAME = "view_prefs"
        const val KEY_SHOW_VIDEOS = "show_videos"
        const val KEY_SHOW_VIDEO_FOLDERS = "show_video_folders"
        const val KEY_SHOW_ALL_PHOTOS_CARD = "show_all_photos_card"
        const val KEY_LAST_FULL_SCAN_AT = "last_full_scan_at"
    }
}
