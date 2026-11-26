package com.fastgallery.local

import android.app.Application
import android.content.ComponentCallbacks2
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import com.fastgallery.local.core.ServiceLocator
import com.fastgallery.local.image.FastImageLoader

/**
 * Application 入口：只做两件事——持有全局单例、注册 Coil 的解码组件。
 * 不在这里做任何磁盘/数据库操作（后续阶段的核心初始化一律懒加载）。
 */
class FastGalleryApp : Application(), SingletonImageLoader.Factory {

    override fun onCreate() {
        super.onCreate()
        instance = this
        ServiceLocator.init(this)
    }

    /**
     * P7 内存治理：整个 App 退到后台（UI_HIDDEN）就把 L1 位图放掉。
     *
     * 缩略图重建靠 L2 磁盘缓存（一次读 3~5ms），但位图常驻 native heap 是真金白银；
     * 图库类 App 切出去看别的应用时，系统最想回收的就是这块内存。
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            ServiceLocator.thumbnailLoader.clearMemory()
            ServiceLocator.coverLoader.clear()
        }
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader = FastImageLoader.create(context)

    companion object {
        lateinit var instance: FastGalleryApp
            private set
    }
}
