package com.fastgallery.local.core

import android.content.Context
import com.fastgallery.local.data.db.GalleryDatabase
import com.fastgallery.local.data.media.DirectScanner
import com.fastgallery.local.data.media.MediaStoreSource
import com.fastgallery.local.data.media.VolumeEnumerator
import com.fastgallery.local.data.repo.FolderRepository
import com.fastgallery.local.image.CoverLoader

/**
 * 手写 ServiceLocator（计划 §3：单人项目不上 Hilt）。
 * 全部懒加载：Application 启动时不打开数据库、不扫盘，首帧预算只花在缓存渲染上。
 */
object ServiceLocator {

    private lateinit var appContext: Context

    private val database: GalleryDatabase by lazy { GalleryDatabase.open(appContext) }

    val coverLoader: CoverLoader by lazy { CoverLoader(appContext) }

    val repository: FolderRepository by lazy {
        FolderRepository(
            context = appContext,
            db = database,
            volumeEnumerator = VolumeEnumerator(appContext),
            mediaStoreSource = MediaStoreSource(appContext),
            directScanner = DirectScanner(),
            onVolumeKeysEvicted = { coverLoader.clear() },
        )
    }

    fun init(context: Context) {
        if (!this::appContext.isInitialized) {
            appContext = context.applicationContext
        }
    }
}
