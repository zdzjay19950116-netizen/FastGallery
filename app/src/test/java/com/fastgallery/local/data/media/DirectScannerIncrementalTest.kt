package com.fastgallery.local.data.media

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * SD4：增量扫描 + 剪枝扫描的行为钉死（计划书 §4.4 第 1、2 条）。
 *
 * 重点验证三件事：
 * 1. 整盘没动 → 什么都不重扫（`dirUpserts` 空），结果仍从索引全量吐出；
 * 2. 只有某个目录变了 → 只重扫这一个目录（+ 它的祖先），**别的子树从索引铺回来，条目不能少**；
 * 3. 目录里删了文件 → 重扫该目录后条目要跟着少，不能把旧行又吐回来。
 */
class DirectScannerIncrementalTest {

    private lateinit var root: File

    @Before
    fun setUp() {
        root = Files.createTempDirectory("fg-inc").toFile()
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun volume() = VolumeInfo(
        id = "8348-141F",
        mediaStoreName = "8348-141F",
        description = "SD",
        rootPath = root.absolutePath,
        isRemovable = true,
        isMounted = true,
    )

    private fun image(dir: File, name: String) {
        dir.mkdirs()
        File(dir, name).writeBytes(JPEG_HEADER)
    }

    private fun relative(entry: MediaEntry): String =
        entry.ref.removePrefix(root.absolutePath + File.separator).replace('\\', '/')

    /** 第一次全量扫描 + 由它的差集拼出索引快照（等价于 Repository 落库后再读出来） */
    private fun firstScanWithIndex(): Pair<DirectScanner, ScanIndexSnapshot> {
        val scanner = DirectScanner()
        val first = runBlocking { scanner.scan(volume(), mode = ScanMode.FULL, index = null) }
        val index = ScanIndexSnapshot.of(first.dirUpserts, first.mediaUpserts)
        return scanner to index
    }

    private fun seed() {
        image(File(root, "DCIM/Camera"), "a.jpg")
        // 目录 mtime 粒度按秒（FAT 更粗），改内容前必须跨过整秒，否则"变了"测不出来
        val camera = File(root, "DCIM/Camera")
        assertTrue(camera.setLastModified(camera.lastModified() - 3_000L))
        image(File(root, "DCIM/Camera/Sub"), "c.jpg")
        image(File(root, "Pictures"), "d.jpg")
    }

    @Test
    fun unchanged_tree_rewrites_nothing() {
        seed()
        val (scanner, index) = firstScanWithIndex()

        val second = runBlocking {
            scanner.scan(volume(), mode = ScanMode.INCREMENTAL, index = index)
        }

        assertEquals("整盘没动，不该有任何目录被重扫", emptyList<String>(), second.replacedFolders)
        assertEquals("也不该写任何 dir_index 行", emptyList<String>(), second.dirUpserts.map { it.path })
        assertEquals("也不该删任何目录", emptyList<String>(), second.removedFolders)
        assertEquals(
            setOf("DCIM/Camera/a.jpg", "DCIM/Camera/Sub/c.jpg", "Pictures/d.jpg"),
            second.entries.map(::relative).toSet(),
        )
    }

    @Test
    fun fast_verify_flags_the_touched_folder_only() {
        seed()
        val (scanner, index) = firstScanWithIndex()

        val clean = runBlocking { scanner.verifyFast(volume(), index) }
        assertTrue("没动过就该 ok", clean.ok)
        assertEquals(5, clean.checked) // "" / DCIM / DCIM/Camera / DCIM/Camera/Sub / Pictures

        val camera = File(root, "DCIM/Camera")
        camera.setLastModified(camera.lastModified() + 5_000L)
        val dirty = runBlocking { scanner.verifyFast(volume(), index) }
        assertFalse(dirty.ok)
        assertTrue("只该报 DCIM/Camera 变了：${dirty.changed}", dirty.changed.contains("DCIM/Camera"))
        assertEquals(1, dirty.changed.size)
    }

    @Test
    fun added_file_rescans_only_that_folder_and_keeps_pruned_subtrees() {
        seed()
        val (scanner, index) = firstScanWithIndex()

        val camera = File(root, "DCIM/Camera")
        assertTrue(camera.setLastModified(camera.lastModified() + 3_000L))
        image(camera, "e.jpg")

        // 等价于 Repository 从 verifyFast 的 changed 算出的祖先链
        val pruneTo = setOf("", "DCIM", "DCIM/Camera")
        val result = runBlocking {
            scanner.scan(
                volume = volume(),
                mode = ScanMode.INCREMENTAL,
                index = index,
                pruneTo = pruneTo,
            )
        }

        assertEquals("只该重扫 DCIM/Camera", listOf("DCIM/Camera"), result.replacedFolders)
        assertEquals(listOf("DCIM/Camera"), result.dirUpserts.map { it.path })
        // 剪掉的子树（Camera/Sub、Pictures）必须从索引铺回来，条目一张都不能少
        assertEquals(
            setOf("DCIM/Camera/a.jpg", "DCIM/Camera/e.jpg", "DCIM/Camera/Sub/c.jpg", "Pictures/d.jpg"),
            result.entries.map(::relative).toSet(),
        )
        // 复用：a.jpg 的 size/mtime 没变，不该被重新嗅探（e.jpg 是新文件，必须嗅）
        assertTrue("旧文件应复用：reused=${result.mediaUpserts.size}", result.mediaUpserts.size == 2)
        assertEquals("没有目录消失", emptyList<String>(), result.removedFolders)
    }

    @Test
    fun deleted_file_disappears_after_rescan() {
        seed()
        val (scanner, index) = firstScanWithIndex()

        val camera = File(root, "DCIM/Camera")
        assertTrue(camera.setLastModified(camera.lastModified() + 3_000L))
        assertTrue(File(camera, "a.jpg").delete())

        val result = runBlocking {
            scanner.scan(
                volume = volume(),
                mode = ScanMode.INCREMENTAL,
                index = index,
                pruneTo = setOf("", "DCIM", "DCIM/Camera"),
            )
        }

        assertEquals(
            "删掉的文件不能从索引里又吐回来",
            setOf("DCIM/Camera/Sub/c.jpg", "Pictures/d.jpg"),
            result.entries.map(::relative).toSet(),
        )
        assertEquals(listOf("DCIM/Camera"), result.replacedFolders)
    }

    private companion object {
        val JPEG_HEADER = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) + ByteArray(16)
    }
}
