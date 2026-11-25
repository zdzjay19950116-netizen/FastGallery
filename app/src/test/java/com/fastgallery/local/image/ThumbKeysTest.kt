package com.fastgallery.local.image

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class ThumbKeysTest {

    @Test
    fun diskName_isDeterministic() {
        val a = ThumbKeys.diskName("content://media/1", 300, 100L)
        val b = ThumbKeys.diskName("content://media/1", 300, 100L)
        assertEquals(a, b)
        assertEquals(40 + ThumbKeys.DISK_SUFFIX.length, a.length)
    }

    @Test
    fun diskName_changesWithSizeAndModified() {
        assertNotEquals(
            ThumbKeys.diskName("content://media/1", 300, 100L),
            ThumbKeys.diskName("content://media/1", 260, 100L),
        )
        // 同名覆盖/编辑保存后路径不变，只有 modified 变了：必须换键，否则会取到旧图
        assertNotEquals(
            ThumbKeys.diskName("content://media/1", 300, 100L),
            ThumbKeys.diskName("content://media/1", 300, 200L),
        )
    }

    @Test
    fun memoryKey_matchesSpec() {
        assertEquals("id:300:100", ThumbKeys.memoryKey("id", 300, 100L))
    }
}
