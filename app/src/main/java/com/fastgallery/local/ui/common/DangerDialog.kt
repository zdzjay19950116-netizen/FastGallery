package com.fastgallery.local.ui.common

import android.content.Context
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.fastgallery.local.R

/**
 * A1：弹窗正按钮的文字色由 `ThemeOverlay.FastGallery.Dialog` 统管（浅底上那档橙字），
 * 排序类的「应用」本来就该是橙的；删除 / 彻底删除 / 清空这类必须显式染红，
 * 否则同一个 positive 位换个弹窗就串色。
 *
 * 只能在 `show()` 之后调用：MaterialAlertDialogBuilder 的按钮 View 是 show 时才挂上去的，
 * show 之前 `getButton()` 返回 null，染不上。
 */
internal fun AlertDialog.tintDangerPositive(context: Context) {
    getButton(AlertDialog.BUTTON_POSITIVE)
        ?.setTextColor(ContextCompat.getColor(context, R.color.delete_red))
}
