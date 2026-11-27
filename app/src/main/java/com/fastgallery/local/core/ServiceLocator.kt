package com.fastgallery.local.core

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import com.fastgallery.local.data.db.GalleryDatabase
import com.fastgallery.local.data.media.CardIo
import com.fastgallery.local.data.media.DirectScanner
import com.fastgallery.local.data.media.MediaStoreSource
import com.fastgallery.local.data.media.VolumeEnumerator
import com.fastgallery.local.data.media.VolumeScanGate
import com.fastgallery.local.data.prefs.DeletePrefs
import com.fastgallery.local.data.prefs.SortPrefs
import com.fastgallery.local.data.prefs.ViewPrefs
import com.fastgallery.local.data.repo.FolderRepository
import com.fastgallery.local.data.repo.GridRepository
import com.fastgallery.local.delete.DeleteEngine
import com.fastgallery.local.delete.TrashStore
import com.fastgallery.local.image.AnimatedBadges
import com.fastgallery.local.image.AnimatedSource
import com.fastgallery.local.image.CoverLoader
import com.fastgallery.local.image.MiniThumbStore
import com.fastgallery.local.image.ThumbSource
import com.fastgallery.local.image.ThumbnailLoader

/**
 * 手写 ServiceLocator（计划 §3：单人项目不上 Hilt）。
 * 全部懒加载：Application 启动时不打开数据库、不扫盘，首帧预算只花在缓存渲染上。
 */
object ServiceLocator {

    private lateinit var appContext: Context

    /**
     * R1：应用级作用域。删除文件夹这种"离开页面也必须做完"的任务挂在这里，
     * 不再跟着 Activity 的 lifecycleScope 走 —— 否则中途退出会取消协程，留下删了一半的目录。
     */
    val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val database: GalleryDatabase by lazy { GalleryDatabase.open(appContext) }

    /** P5：两个视频开关（SharedPreferences）。全 App 一个实例，改了立即被两个 Repository 读到 */
    val viewPrefs: ViewPrefs by lazy { ViewPrefs(appContext) }

    /** P6：删除方式 / 卡上是否进回收站（与浏览开关分开一个文件） */
    val deletePrefs: DeletePrefs by lazy { DeletePrefs(appContext) }

    /** P0 补救：排序 / 隐藏文件夹 / 置顶（浏览口径，与视频开关同一层但独立文件） */
    val sortPrefs: SortPrefs by lazy { SortPrefs(appContext) }

    /** P0 补救 R-06：动图角标探测（只对 webp/avif/png 读文件头，结果带缓存） */
    val animatedBadges: AnimatedBadges by lazy {
        AnimatedBadges(appContext, AnimatedSource(appContext))
    }

    /** SD4：卡卷统一 IO 配额。全 App 一个实例：扫描 / 缩略图 / 封面 / 预取共用，总数 ≤4 */
    val cardIo: CardIo by lazy { CardIo() }

    /** SD4：直扫器（只负责"扫"，索引的读写在 Repository 里）。两个 Repository 共用同一个实例 */
    private val directScanner: DirectScanner by lazy { DirectScanner(cardIo) }

    /** SD6：封面三层缓存（内存 24MB + `cacheDir/covers` 150MB + 解码），解码复用同一个 [thumbSource] */
    val coverLoader: CoverLoader by lazy {
        CoverLoader(appContext, cardIo, thumbSource, miniThumbs = miniThumbStore)
    }

    /** SD7：目录级 96px 兜底图的内存副本（与 [coverLoader]、[repository] 共用同一份） */
    val miniThumbStore: MiniThumbStore by lazy { MiniThumbStore() }

    /** SD5：解码顺序（①系统缩略图 ②JPEG 内嵌 ③ImageDecoder ④BitmapFactory）只在这里建一次 */
    val thumbSource: ThumbSource by lazy { ThumbSource(appContext) }

    /** P3：网格缩略图三级缓存。全 App 共用一个，跨目录复用命中率才高（SD5 起两段式 + 小图缓存） */
    val thumbnailLoader: ThumbnailLoader by lazy {
        ThumbnailLoader(appContext, cardIo = cardIo, thumbSource = thumbSource)
    }

    /** P6：私有回收站（元数据在 Room，文件在 filesDir/trash） */
    private val trashStore: TrashStore by lazy {
        TrashStore(appContext, database.trashMetaDao())
    }

    /** P6：删除的唯一入口。全 App 一个实例，三条路径的分支判断只在这里发生 */
    val deleteEngine: DeleteEngine by lazy {
        DeleteEngine(appContext, database, trashStore, deletePrefs)
    }

    /**
     * SD2：卡卷直扫闸门。文件夹页与网格页**必须**用同一个实例，否则"同一张卡同时只扫一次"
     * 不成立，SD1 实测过的 103–135s 并发放大还会出现。
     */
    private val volumeScanGate: VolumeScanGate by lazy { VolumeScanGate() }

    /** P3：网格页数据源（内置卷走 MediaStore 分页，卡走 `media_index` 键集分页；P5 起按开关并入视频源） */
    val gridRepository: GridRepository by lazy {
        GridRepository(
            appContext,
            VolumeEnumerator(appContext),
            directScanner,
            volumeScanGate,
            viewPrefs,
            sortPrefs,
            database,
        )
    }

    val repository: FolderRepository by lazy {
        FolderRepository(
            context = appContext,
            db = database,
            volumeEnumerator = VolumeEnumerator(appContext),
            mediaStoreSource = MediaStoreSource(appContext),
            directScanner = directScanner,
            scanGate = volumeScanGate,
            prefs = viewPrefs,
            sortPrefs = sortPrefs,
            dirIndexDao = database.dirIndexDao(),
            mediaIndexDao = database.mediaIndexDao(),
            miniThumbDao = database.miniThumbDao(),
            miniThumbs = miniThumbStore,
            thumbSource = thumbSource,
            cardIo = cardIo,
            onVolumeKeysEvicted = { coverLoader.clear() },
        )
    }

    fun init(context: Context) {
        if (!this::appContext.isInitialized) {
            appContext = context.applicationContext
        }
    }
}
