package com.fastgallery.local.data.media

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * SD3：单目录兜底扫描（`DirectScanner.scanFolder`）。
 *
 * 进目录时索引里没有这个目录才会走到它（计划书 §4.3 第 6 条），所以这里要钉死三件事：
 * 1. 只收**本目录**的媒体文件，不递归；
 * 2. 过滤口径与整盘扫描一致（隐藏项 / 非媒体 / 0 字节 / 假魔数都不算）；
 * 3. `dir_index` 指纹的 `fileCount / dirCount` 与整盘扫描同口径（否则下一次增量会误判"目录变了"）。
 */
class DirectScannerFolderTest {

    private lateinit var root: File

    @Before
    fun setUp() {
        root = Files.createTempDirectory("fg-folder").toFile()
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun volume() = VolumeInfo(
        id = "8348-141F",
        mediaStoreName = "8348-141f",
        description = "SD",
        rootPath = root.absolutePath,
        isRemovable = true,
        isMounted = true,
    )

    private fun image(dir: File, name: String, header: ByteArray = JPEG_HEADER) {
        dir.mkdirs()
        File(dir, name).writeBytes(header)
    }

    @Test
    fun scansOnlyThisFolderAndCountsChildrenForFingerprint() = runBlocking {
        val camera = File(root, "DCIM/Camera")
        image(camera, "a.jpg")
        image(camera, "b.jpg")
        File(camera, "notes.txt").writeText("not media")
        image(camera, ".hidden.jpg")
        image(camera, "empty.jpg", ByteArray(0))
        File(camera, "fake.jpg").writeText("definitely not a jpeg")
        // 子目录里的图属于子目录的卡片，不该进本目录的页
        image(File(camera, "Sub"), "c.jpg")

        val result = DirectScanner().scanFolder(volume(), "DCIM/Camera")

        assertEquals(setOf("a.jpg", "b.jpg"), result.entries.map { File(it.ref).name }.toSet())
        assertEquals(setOf("DCIM/Camera"), result.entries.map { it.folderPath }.toSet())
        // 指纹按"原始子项计数"：a / b / notes / .hidden / empty / fake = 6 个文件，Sub = 1 个目录
        assertNotNull(result.dirUpsert)
        assertEquals("DCIM/Camera", result.dirUpsert?.path)
        assertEquals(6, result.dirUpsert?.fileCount)
        assertEquals(1, result.dirUpsert?.dirCount)
        assertEquals(result.mediaUpserts.size, result.entries.size)
    }

    @Test
    fun rootFolderIsAddressableWithEmptyPath() = runBlocking {
        image(root, "1.jpg")
        image(root, "2.webp", WEBP_HEADER)

        val result = DirectScanner().scanFolder(volume(), "")

        assertEquals(setOf("1.jpg", "2.webp"), result.entries.map { File(it.ref).name }.toSet())
        assertEquals("", result.entries.first().folderPath)
        assertEquals("", result.dirUpsert?.path)
        assertTrue(result.mediaUpserts.all { it.folderPath == "" })
    }

    @Test
    fun missingFolderWritesNothing() = runBlocking {
        val result = DirectScanner().scanFolder(volume(), "DCIM/NotThere")
        assertTrue(result.entries.isEmpty())
        assertTrue(result.mediaUpserts.isEmpty())
        assertNull("目录不存在就不写指纹，免得把旧行误删", result.dirUpsert)
    }

    @Test
    fun nomediaFolderWritesNothing() = runBlocking {
        val dir = File(root, "Pictures/Private")
        dir.mkdirs()
        File(dir, ".nomedia").writeText("")
        image(dir, "x.jpg")

        val result = DirectScanner().scanFolder(volume(), "Pictures/Private")

        assertTrue(result.entries.isEmpty())
        assertNull(result.dirUpsert)
    }

    @Test
    fun abortFlagStopsBeforeScanning() = runBlocking {
        image(File(root, "DCIM/Camera"), "a.jpg")
        val result = DirectScanner().scanFolder(volume(), "DCIM/Camera", shouldStop = { true })
        assertTrue(result.aborted)
        assertTrue(result.entries.isEmpty())
    }

    private companion object {
        val JPEG_HEADER = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) + ByteArray(16)
        val WEBP_HEADER = byteArrayOf(0x52, 0x49, 0x46, 0x46) + ByteArray(4) +
            byteArrayOf(0x57, 0x45, 0x42, 0x50) + ByteArray(16)
    }
}
