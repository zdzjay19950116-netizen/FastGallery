package com.fastgallery.local.core.perf

import android.os.SystemClock
import android.util.Log
import com.fastgallery.local.BuildConfig

/**
 * SD1：统一性能打点（§4.1）。
 *
 * 为什么要单独一个对象：原来的 `Lg.i` 只在 `BuildConfig.DEBUG` 打，release 包（真机自测用的那个）
 * 一行 P2Perf/P3Perf 都看不到，没法在真机上量基线。这里换成 `Log.isLoggable` 门控：
 *
 * ```
 * adb shell setprop log.tag.FastGalleryPerf INFO   # 打开
 * adb shell setprop log.tag.FastGalleryPerf        # 关掉（清空属性值）
 * ```
 *
 * 口径要求（SD1 的硬约束）：**关掉时零成本** —— 每个入口第一行先判 `enabled` 直接返回，
 * 不做字符串拼接、不取时间戳、不建对象。所以打点里传的 `kv` 参数虽然会在调用点求值，
 * 但只能是 `Int` / `String` 常量或字段，不能是拼好的字符串。
 *
 * SD1 只加打点，不改任何业务逻辑；打点的名字就是 §2 目标表里"采集点"那一列。
 */
object Perf {

    /** logcat 用这个 tag 过滤：`adb logcat -d -v time | Select-String FastGalleryPerf` */
    const val TAG = "FastGalleryPerf"

    val enabled: Boolean get() = BuildConfig.DEBUG || Log.isLoggable(TAG, Log.INFO)

    /** 单调时钟（ms），只在 [enabled] 为真时才会被业务代码读到，可放心当分段计时起点 */
    fun nowMs(): Long = SystemClock.elapsedRealtime()

    /** 打一个带耗时的段：`Perf.mark("scan.total", "ms" to cost, ...)` 的简写版 */
    inline fun <T> span(name: String, block: () -> T): T {
        if (!enabled) return block()
        val t0 = SystemClock.elapsedRealtime()
        try {
            return block()
        } finally {
            Log.i(TAG, "$name ms=${SystemClock.elapsedRealtime() - t0}")
        }
    }

    /**
     * 打一个点。[kv] 用 `Pair` 而不是字符串数组：调用点写 `"items" to n`，
     * 关掉时虽然也构造了一个 Pair，但只在调用点发生一次，比每次拼字符串便宜得多。
     */
    fun mark(name: String, vararg kv: Pair<String, Any?>) {
        if (!enabled) return
        Log.i(TAG, buildString {
            append(name)
            for ((key, value) in kv) {
                append(' ').append(key).append('=').append(value)
            }
        })
    }
}
