package com.fastgallery.local

import android.app.Application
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

    override fun newImageLoader(context: PlatformContext): ImageLoader = FastImageLoader.create(context)

    companion object {
        lateinit var instance: FastGalleryApp
            private set
    }
}
