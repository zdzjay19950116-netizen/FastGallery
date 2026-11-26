package com.fastgallery.local.media

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.fastgallery.local.data.media.MediaItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * 外部播放的 URI 组装（§17.5 验收：卡上视频必须能交给播放器）。
 *
 * 模拟器没有可移动卷，卡上路径的分支没法靠点界面走到，这里直接把"路径 → FileProvider
 * content:// → 能被 ContentResolver 打开"这条链单独验掉；真机/SD 卡的整体流程仍留 P7。
 */
@RunWith(AndroidJUnit4::class)
class VideoLauncherTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun contentRef_isPassedThrough() {
        val uri = VideoLauncher.uriFor(context, video("content://media/external_primary/video/media/1"))

        assertNotNull(uri)
        assertEquals("content://media/external_primary/video/media/1", uri.toString())
    }

    @Test
    fun cardPath_becomesReadableFileProviderUri() {
        val dir = File(context.getExternalFilesDir(null), "launcher-test").apply { mkdirs() }
        val file = File(dir, "probe.mp4").apply { writeBytes(ByteArray(64)) }

        val uri = VideoLauncher.uriFor(context, video(file.absolutePath))

        assertNotNull("卡上文件应转成 content:// 而不是 file://", uri)
        assertEquals("content", uri!!.scheme)
        assertEquals("${context.packageName}.video", uri.authority)
        // 能真的读出字节，说明 FileProvider 的 <root-path>/<external-path> 映射是对的
        context.contentResolver.openFileDescriptor(uri, "r").use { assertNotNull(it) }
        assertTrue(file.delete())
    }

    @Test
    fun pathOutsideProviderRoots_isRejected() {
        val uri = VideoLauncher.uriFor(context, video("/proc/self/cmdline"))

        assertNull("FileProvider 根目录之外的文件不能拼出 content://", uri)
    }

    private fun video(ref: String) = MediaItem(
        ref = ref,
        name = ref.substringAfterLast('/'),
        modified = 0L,
        sizeBytes = 0L,
        volumeId = "primary",
        isRemovable = ref.startsWith("content://").not(),
        mimeType = "video/mp4",
        isVideo = true,
    )
}
