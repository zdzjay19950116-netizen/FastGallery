package com.fastgallery.local.delete

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** §17.6：批量直删的切分口径必须可测，别等 500 张跑 4 秒才发现是拼串拼错 */
class DeleteBatchingTest {

    @Test
    fun collectionOf_stripsTrailingId() {
        assertEquals(
            "content://media/external/images/media",
            DeleteBatching.collectionOf("content://media/external/images/media/1234"),
        )
    }

    @Test
    fun collectionOf_keepsVolumeSegment() {
        assertEquals(
            "content://media/external_primary/images/media",
            DeleteBatching.collectionOf("content://media/external_primary/images/media/9"),
        )
    }

    @Test
    fun idOf_parsesNumericSuffix() {
        assertEquals(1234L, DeleteBatching.idOf("content://media/external/images/media/1234"))
    }

    @Test
    fun idOf_returnsNullForNonNumeric() {
        assertNull(DeleteBatching.idOf("content://media/external/images/media"))
        assertNull(DeleteBatching.idOf("content://media/external/images/media/abc"))
    }

    @Test
    fun idOf_returnsNullForFilePath() {
        assertNull(DeleteBatching.idOf("/storage/0000-0000/DCIM/Camera/IMG_0001.jpg"))
    }

    @Test
    fun selectionOf_buildsInList() {
        assertEquals("_id IN (7,8,9)", DeleteBatching.selectionOf(listOf(7L, 8L, 9L)))
        assertEquals("_id IN (42)", DeleteBatching.selectionOf(listOf(42L)))
    }
}
