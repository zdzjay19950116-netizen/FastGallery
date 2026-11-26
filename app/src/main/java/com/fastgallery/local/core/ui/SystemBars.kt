package com.fastgallery.local.core.ui

import android.app.Activity
import android.content.res.Configuration
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/**
 * P7：系统栏适配的唯一入口。
 *
 * targetSdk 36 在 Android 15+ 上强制 edge-to-edge：内容默认铺到状态栏和手势条底下，
 * 网格页的工具栏标题会被状态栏图标盖住、最后一行格子会被手势条压住（P7 实测确认）。
 * 这里给根布局补系统栏内边距，页面自己不再散落 insets 判断。
 *
 * 状态栏图标颜色跟着明暗模式走 —— 深色模式下白图标，浅色模式下深图标，
 * 否则纯白状态栏图标在浅色主题里直接看不见（§10 国产 ROM 共性）。
 */
fun Activity.applySystemBarInsets(root: View) {
    WindowCompat.setDecorFitsSystemWindows(window, false)
    WindowInsetsControllerCompat(window, root).apply {
        val light = !isNightMode()
        isAppearanceLightStatusBars = light
        isAppearanceLightNavigationBars = light
    }
    ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
        val bars = insets.getInsets(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
        )
        view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
        insets
    }
    ViewCompat.requestApplyInsets(root)
}

fun Activity.isNightMode(): Boolean =
    (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
        Configuration.UI_MODE_NIGHT_YES
