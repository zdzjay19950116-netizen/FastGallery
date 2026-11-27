package com.fastgallery.local.data.media

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking

/**
 * 卡上直扫的过滤规则（§5.5）。DirectScanner 不依赖 Android API，纯 JVM 就能测，
 * 这样在没插卡的情况下也能验证 .nomedia / 隐藏目录 / Android-data / 0 字节 / 魔数这些坑。
 *
 * SD4 起 `scan` 变成 suspend（内部有 yield / 进度回吐），单测统一用 runBlocking 包一层。
 */
class DirectScannerTest {

    private lateinit var root: File

    @Before
    fun setUp() {
        root = Files.createTempDirectory("fg-scan").toFile()
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun volume() = VolumeInfo(
        id = "1234ABCD",
        mediaStoreName = "1234ABCD",
        description = "SD",
        rootPath = root.absolutePath,
        isRemovable = true,
        isMounted = true,
    )

    private fun image(dir: File, name: String, header: ByteArray = JPEG_HEADER) {
        dir.mkdirs()
        File(dir, name).writeBytes(header)
    }

    private fun relative(entry: MediaEntry): String =
        entry.ref.removePrefix(root.absolutePath + File.separator).replace('\\', '/')

    @Test
    fun skips_nomedia_hidden_android_data_zero_byte_and_non_image() {
        image(File(root, "DCIM/Camera"), "a.jpg")
        image(File(root, "Pictures"), "b.png", PNG_HEADER)

        val noMedia = File(root, "DCIM/NoMedia")
        noMedia.mkdirs()
        File(noMedia, ".nomedia").writeText("")
        image(noMedia, "c.jpg")

        image(File(root, ".hidden"), "d.jpg")
        image(File(root, "Android/data/com.app/files"), "e.jpg")

        val camera = File(root, "DCIM/Camera")
        image(camera, "empty.jpg", ByteArray(0))
        File(camera, "fake.jpg").writeText("this is definitely not a jpeg")

        val result = runBlocking { DirectScanner().scan(volume()) }.entries

        assertEquals(setOf("DCIM/Camera/a.jpg", "Pictures/b.png"), result.map(::relative).toSet())
        assertEquals(setOf("DCIM/Camera", "Pictures"), result.map { it.folderPath }.toSet())
    }

    @Test
    fun stops_at_depth_limit() {
        var dir = root
        repeat(13) { level ->
            dir = File(dir, "level$level")
        }
        // 深度 13 的文件不该出现
        image(dir, "too_deep.jpg")

        var shallow = root
        repeat(11) { level ->
            shallow = File(shallow, "s$level")
        }
        image(shallow, "ok.jpg")

        val result = runBlocking { DirectScanner().scan(volume()) }.entries
        assertEquals(listOf("ok.jpg"), result.map { File(it.ref).name })
    }

    @Test
    fun respects_cancel_flag() {
        image(File(root, "DCIM/Camera"), "a.jpg")
        image(File(root, "DCIM/Camera"), "b.jpg")

        val result = runBlocking {
            DirectScanner().scan(volume(), shouldStop = { true })
        }.entries
        assertTrue(result.isEmpty())
    }

    private companion object {
        val JPEG_HEADER = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) + ByteArray(16)
        val PNG_HEADER = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        ) + ByteArray(16)
    }
}
