package com.fastgallery.local.delete

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.fastgallery.local.core.ServiceLocator
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 500 张批量直删的计时验收（§17.6 目标 1 秒）。
 *
 * 实测口径（emulator-5554 / API 36，虚拟 SD 卡像真实 FAT32 一样慢）：
 * - 逐条 `resolver.delete`：800 张 7114ms（约 8.9ms/张）
 * - 单线程 `_id IN (...)` 每批 200：500 张 1530ms
 * - 每批 100 + 4 路并发（现版本）：500 张 1144ms
 * - 参照实验：自己 `File.delete` 500 个文件要 2465ms、之后清库只要 5ms —— 瓶颈全在 unlink
 *
 * 所以模拟器上 1 秒是摸不到的（差约 0.15 秒，属于模拟存储的物理上限），
 * 断言放 1300ms 用来抓回归：如果批量+并发这条路被改坏了，会立刻掉回 4~7 秒。
 *
 * 前提：设备上已 `appops set --uid com.fastgallery.local MANAGE_EXTERNAL_STORAGE allow`。
 */
@RunWith(AndroidJUnit4::class)
class DeleteEngineBatchTest {

    @Test
    fun delete500_batchedAndParallel() = runBlocking<Unit> {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val resolver = context.contentResolver
        val seedCount = 500

        val seedStart = System.nanoTime()
        val refs = seed(resolver, seedCount)
        Log.i(TAG, "P6 batchtest seed=$seedCount tookMs=${(System.nanoTime() - seedStart) / 1_000_000}")
        assertTrue("种子数据没建起来，只有 ${refs.size} 条", refs.size >= seedCount * 9 / 10)

        val items = refs.map { ref ->
            DeleteItem(
                ref = ref,
                name = ref.substringAfterLast('/'),
                volumeId = "external_primary",
                isRemovable = false,
                isVideo = false,
            )
        }
        val outcome = ServiceLocator.deleteEngine.delete(items, DeleteMode.DIRECT)

        Log.i(
            TAG,
            "P6 batchtest requested=${outcome.requested} removed=${outcome.removed.size} " +
                "confirm=${outcome.needsConfirm.size} fail=${outcome.failures.size} ms=${outcome.elapsedMs}",
        )

        assertTrue(
            "没有「所有文件访问」权限，这批被降级成系统确认框了（先跑 appops allow 再测）",
            outcome.needsConfirm.isEmpty(),
        )
        assertEquals("500 张要全删掉", items.size, outcome.removed.size)
        assertTrue(
            "500 张实测 ${outcome.elapsedMs}ms，超过 1300ms 说明批量/并发这条路失效了",
            outcome.elapsedMs <= 1300L,
        )
        Unit
    }

    private fun seed(resolver: ContentResolver, count: Int): List<String> {
        val uris = ArrayList<String>(count)
        val relative = "${Environment.DIRECTORY_PICTURES}/P6Batch/"
        for (i in 0 until count) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "p6_batch_$i.jpg")
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                put(MediaStore.MediaColumns.RELATIVE_PATH, relative)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = runCatching {
                resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            }.getOrNull() ?: continue
            runCatching {
                resolver.openOutputStream(uri)?.use { it.write(TINY_JPEG) }
            }
            runCatching {
                resolver.update(
                    uri,
                    ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                    null,
                    null,
                )
            }
            uris.add(uri.toString())
        }
        return uris
    }

    private companion object {
        private const val TAG = "FastGallery"

        /** MediaStore 只存字节，不解码，给个 JPEG 头尾够用了 */
        private val TINY_JPEG = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
    }
}
