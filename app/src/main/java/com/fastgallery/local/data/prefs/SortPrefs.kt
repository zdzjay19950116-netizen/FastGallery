package com.fastgallery.local.data.prefs

import android.content.Context

/**
 * 排序口径（P0 规格表 R19 / F7）。
 *
 * 这一层只存"用户选了什么"，具体怎么排由各 Repository 按 [SortKey] 翻译，
 * 避免 UI 与 SQL 各写一套口径（P0 复盘时就是这么把排序漏掉的）。
 *
 * 默认值：
 * - 文件夹：时间 / 降序（最新在前，与原版一致）
 * - 网格：时间 / 降序
 * - 隐藏文件夹：不显示（原版隐藏后默认不出现）
 */
enum class SortKey {
    TIME,
    NAME,
    COUNT,
    SIZE;

    companion object {
        fun parse(value: String?, fallback: SortKey): SortKey =
            entries.firstOrNull { it.name == value } ?: fallback
    }
}

class SortPrefs(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    var folderSort: SortKey
        get() = SortKey.parse(prefs.getString(KEY_FOLDER_SORT, null), SortKey.TIME)
        set(value) {
            prefs.edit().putString(KEY_FOLDER_SORT, value.name).apply()
        }

    var folderAsc: Boolean
        get() = prefs.getBoolean(KEY_FOLDER_ASC, false)
        set(value) {
            prefs.edit().putBoolean(KEY_FOLDER_ASC, value).apply()
        }

    var gridSort: SortKey
        get() = SortKey.parse(prefs.getString(KEY_GRID_SORT, null), SortKey.TIME)
        set(value) {
            prefs.edit().putString(KEY_GRID_SORT, value.name).apply()
        }

    var gridAsc: Boolean
        get() = prefs.getBoolean(KEY_GRID_ASC, false)
        set(value) {
            prefs.edit().putBoolean(KEY_GRID_ASC, value).apply()
        }

    /** P0 规格表 R13：隐藏后默认不出现，打开这个开关才在文件夹页显示 */
    var showHidden: Boolean
        get() = prefs.getBoolean(KEY_SHOW_HIDDEN, false)
        set(value) {
            prefs.edit().putBoolean(KEY_SHOW_HIDDEN, value).apply()
        }

    /** 置顶：key = "volumeId/path"，与 FolderListItem.Card.key 同一口径 */
    fun isPinned(key: String): Boolean = pinnedKeys().contains(key)

    fun pinnedKeys(): Set<String> =
        prefs.getStringSet(KEY_PINNED, emptySet())?.toHashSet() ?: HashSet()

    fun setPinned(key: String, pinned: Boolean) {
        val current = pinnedKeys().toMutableSet()
        if (pinned) current.add(key) else current.remove(key)
        prefs.edit().putStringSet(KEY_PINNED, current).apply()
    }

    private companion object {
        const val NAME = "sort_prefs"
        const val KEY_FOLDER_SORT = "folder_sort"
        const val KEY_FOLDER_ASC = "folder_asc"
        const val KEY_GRID_SORT = "grid_sort"
        const val KEY_GRID_ASC = "grid_asc"
        const val KEY_SHOW_HIDDEN = "show_hidden"
        const val KEY_PINNED = "pinned_folders"
    }
}
