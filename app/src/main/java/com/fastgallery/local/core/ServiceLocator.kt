package com.fastgallery.local.core

import android.content.Context
import com.fastgallery.local.data.db.GalleryDatabase
import com.fastgallery.local.data.media.DirectScanner
import com.fastgallery.local.data.media.MediaStoreSource
import com.fastgallery.local.data.media.VolumeEnumerator
import com.fastgallery.local.data.prefs.ViewPrefs
import com.fastgallery.local.data.repo.FolderRepository
import com.fastgallery.local.data.repo.GridRepository
import com.fastgallery.local.image.CoverLoader
import com.fastgallery.local.image.ThumbnailLoader

/**
 * 手写 ServiceLocator（计划 §3：单人项目不上 Hilt）。
 * 全部懒加载：Application 启动时不打开数据库、不扫盘，首帧预算只花在缓存渲染上。
 */
object ServiceLocator {

    private lateinit var appContext: Context

    private val database: GalleryDatabase by lazy { GalleryDatabase.open(appContext) }

    /** P5：两个视频开关（SharedPreferences）。全 App 一个实例，改了立即被两个 Repository 读到 */
    val viewPrefs: ViewPrefs by lazy { ViewPrefs(appContext) }

    val coverLoader: CoverLoader by lazy { CoverLoader(appContext) }

    /** P3：网格缩略图三级缓存。全 App 共用一个，跨目录复用命中率才高 */
    val thumbnailLoader: ThumbnailLoader by lazy { ThumbnailLoader(appContext) }

    /** P3：网格页数据源（内置卷走 MediaStore 分页，卡走直扫；P5 起按开关并入视频源） */
    val gridRepository: GridRepository by lazy {
        GridRepository(appContext, VolumeEnumerator(appContext), DirectScanner(), viewPrefs)
    }

    val repository: FolderRepository by lazy {
        FolderRepository(
            context = appContext,
            db = database,
            volumeEnumerator = VolumeEnumerator(appContext),
            mediaStoreSource = MediaStoreSource(appContext),
            directScanner = DirectScanner(),
            prefs = viewPrefs,
            onVolumeKeysEvicted = { coverLoader.clear() },
        )
    }

    fun init(context: Context) {
        if (!this::appContext.isInitialized) {
            appContext = context.applicationContext
        }
    }
}
