package com.fastgallery.local.core.log

import android.util.Log
import com.fastgallery.local.BuildConfig

/**
 * 统一日志出口：release 包静默 info/debug，错误始终保留。
 * 注意不要在这里做任何 IO（日志调用可能出现在主线程）。
 */
object Lg {

    private const val TAG = "FastGallery"

    fun i(message: String) {
        if (BuildConfig.DEBUG) Log.i(TAG, message)
    }

    fun w(message: String, tr: Throwable? = null) {
        if (BuildConfig.DEBUG) Log.w(TAG, message, tr)
    }

    fun e(message: String, tr: Throwable? = null) {
        Log.e(TAG, message, tr)
    }
}
