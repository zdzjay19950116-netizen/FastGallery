package com.fastgallery.local.data.prefs

import android.content.Context
import com.fastgallery.local.delete.DeleteMode

/**
 * P6 的删除偏好（§2.2「删除确认：确认 / 直接删 / 进回收站」+ §9.2 / §9.6）。
 *
 * 与 [ViewPrefs] 分开两个 SharedPreferences 文件：删除设置是"危险操作"口径，
 * 不和浏览开关混在一起，P8 搬进正式设置页时也不会互相牵连。
 *
 * 默认值按计划书定：确认一次 + 直接删（最快，符合"删图不转圈"）；卡上不进回收站默认开。
 */
class DeletePrefs(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    var mode: DeleteMode
        get() = when (prefs.getString(KEY_MODE, null)) {
            DeleteMode.DIRECT.key -> DeleteMode.DIRECT
            DeleteMode.TRASH.key -> DeleteMode.TRASH
            else -> DeleteMode.CONFIRM
        }
        set(value) {
            prefs.edit().putString(KEY_MODE, value.key).apply()
        }

    /** FAT32 没有回收站，跨卷"移动"其实是复制+删除，几十个视频能卡十几秒（§9.6） */
    var skipTrashOnRemovable: Boolean
        get() = prefs.getBoolean(KEY_SKIP_TRASH_CARD, true)
        set(value) {
            prefs.edit().putBoolean(KEY_SKIP_TRASH_CARD, value).apply()
        }

    /** 卡上"不进回收站"的提示只弹一次，避免每次删卡上的图都来一下 */
    var cardTrashHintShown: Boolean
        get() = prefs.getBoolean(KEY_CARD_HINT, false)
        set(value) {
            prefs.edit().putBoolean(KEY_CARD_HINT, value).apply()
        }

    /** 回收站保留天数（§9.2：7 天后自动清理） */
    val retentionDays: Int get() = RETENTION_DAYS

    private companion object {
        const val NAME = "delete_prefs"
        const val KEY_MODE = "delete_mode"
        const val KEY_SKIP_TRASH_CARD = "skip_trash_on_removable"
        const val KEY_CARD_HINT = "card_trash_hint_shown"
        const val RETENTION_DAYS = 7
    }
}
