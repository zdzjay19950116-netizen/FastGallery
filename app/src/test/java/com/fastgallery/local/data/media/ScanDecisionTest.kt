package com.fastgallery.local.data.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SD4：增量判定的边界钉死（计划书 §4.4 第 1、2 条）。
 *
 * 这些判定决定"要不要跳过整个目录 / 要不要重新 sniff 一个文件"，
 * 漏判会算错张数，误判会白扫一遍，所以每条边界都单独钉。
 */
class ScanDecisionTest {

    private val known = ScanDecision.DirFingerprint(mtime = 1_700_000_000L, fileCount = 20, dirCount = 3)

    @Test
    fun no_index_row_never_skips() {
        assertFalse(ScanDecision.dirUnchanged(null, known.mtime, 20, 3))
    }

    @Test
    fun mtime_change_always_rescans() {
        assertFalse(ScanDecision.dirUnchanged(known, known.mtime + 1, 20, 3))
        // 快速窗口也一样：mtime 变了就是变了，不看计数
        assertFalse(ScanDecision.dirUnchanged(known, known.mtime + 1, 20, 3, fastWindow = true))
    }

    @Test
    fun full_check_requires_all_three_values() {
        assertTrue(ScanDecision.dirUnchanged(known, known.mtime, 20, 3))
        assertFalse("文件数变了（同 2 秒内删一张又加一张）", ScanDecision.dirUnchanged(known, known.mtime, 21, 3))
        assertFalse("子目录数变了", ScanDecision.dirUnchanged(known, known.mtime, 20, 4))
    }

    @Test
    fun fast_window_only_compares_mtime() {
        assertTrue(ScanDecision.dirUnchanged(known, known.mtime, 999, 999, fastWindow = true))
    }

    @Test
    fun file_reusable_needs_size_and_modified() {
        assertTrue(ScanDecision.fileReusable(1024L, 1_700_000_000L, 1024L, 1_700_000_000L))
        assertFalse("同大小不同时间（覆盖写过）", ScanDecision.fileReusable(1024L, 1_700_000_000L, 1024L, 1_700_000_010L))
        assertFalse("大小变了", ScanDecision.fileReusable(1024L, 1_700_000_000L, 2048L, 1_700_000_000L))
        assertFalse("库里没有这一行", ScanDecision.fileReusable(null, null, 1024L, 1_700_000_000L))
    }

    @Test
    fun fast_window_boundaries() {
        val now = 1_700_000_000_000L
        assertFalse("从没扫过", ScanDecision.withinFastWindow(0L, now))
        assertTrue(ScanDecision.withinFastWindow(now - 5_000L, now))
        assertTrue("窗口最后 1 毫秒仍算窗口内", ScanDecision.withinFastWindow(now - ScanDecision.FAST_WINDOW_MS + 1, now))
        assertFalse("刚好满 10 分钟", ScanDecision.withinFastWindow(now - ScanDecision.FAST_WINDOW_MS, now))
        assertFalse("时间回拨（lastScanAt 在未来）", ScanDecision.withinFastWindow(now + 1_000L, now))
    }

    @Test
    fun fast_window_is_ten_minutes() {
        assertEquals(10 * 60 * 1000L, ScanDecision.FAST_WINDOW_MS)
    }
}
