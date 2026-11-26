package com.fastgallery.local.image

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** 卡上直扫靠魔数复核，不能只信扩展名（§7.2） */
class FormatSnifferTest {

    private fun tempFile(bytes: ByteArray): File {
        val file = Files.createTempFile("fg-sniff", ".dat").toFile()
        file.writeBytes(bytes)
        file.deleteOnExit()
        return file
    }

    private fun bytes(vararg head: Any, fill: Int = 32): ByteArray {
        val out = ByteArray(fill)
        var offset = 0
        for (item in head) {
            val chunk = when (item) {
                is ByteArray -> item
                is String -> item.toByteArray()
                is Number -> byteArrayOf(item.toByte())
                else -> error("unsupported")
            }
            chunk.copyInto(out, offset)
            offset += chunk.size
        }
        return out
    }

    @Test
    fun detects_jpeg_png_gif_webp_by_magic_even_with_wrong_extension() {
        assertEquals(FormatSniffer.Kind.JPEG, FormatSniffer.sniff(tempFile(bytes(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), "JFIF"))))
        assertEquals(
            FormatSniffer.Kind.PNG,
            FormatSniffer.sniff(tempFile(bytes(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))),
        )
        assertEquals(FormatSniffer.Kind.GIF, FormatSniffer.sniff(tempFile(bytes("GIF89a"))))
        assertEquals(
            FormatSniffer.Kind.WEBP,
            FormatSniffer.sniff(tempFile(bytes("RIFF", byteArrayOf(0, 0, 0, 0), "WEBPVP8 "))),
        )
    }

    @Test
    fun detects_avif_and_heic_ftyp_brands() {
        val avif = bytes(byteArrayOf(0, 0, 0, 0x20), "ftypavif", "mif1")
        assertEquals(FormatSniffer.Kind.AVIF, FormatSniffer.sniff(tempFile(avif)))

        val animatedAvif = bytes(byteArrayOf(0, 0, 0, 0x20), "ftypavis")
        assertEquals(FormatSniffer.Kind.AVIF, FormatSniffer.sniff(tempFile(animatedAvif)))

        val heic = bytes(byteArrayOf(0, 0, 0, 0x18), "ftypheic", "mif1")
        assertEquals(FormatSniffer.Kind.HEIC, FormatSniffer.sniff(tempFile(heic)))
    }

    @Test
    fun unknown_content_is_not_an_image() {
        assertEquals(FormatSniffer.Kind.UNKNOWN, FormatSniffer.sniff(tempFile(bytes("not an image at all"))))
    }

    @Test
    fun extension_prefilter() {
        assertTrue(FormatSniffer.looksLikeImageByName("IMG_0001.JPG"))
        assertTrue(FormatSniffer.looksLikeImageByName("photo.avif"))
        assertTrue(FormatSniffer.looksLikeImageByName("anim.webp"))
        assertFalse(FormatSniffer.looksLikeImageByName("clip.mp4"))
        assertFalse(FormatSniffer.looksLikeImageByName("readme"))
    }

    @Test
    fun detects_video_containers_by_magic() {
        // mp4 / mov / 3gp 都是 ISO-BMFF，靠 ftyp 的 brand 家族判定
        val mp4 = bytes(byteArrayOf(0, 0, 0, 0x18), "ftypisom", "mp42")
        assertEquals(FormatSniffer.Kind.MP4, FormatSniffer.sniff(tempFile(mp4)))

        val quickTime = bytes(byteArrayOf(0, 0, 0, 0x14), "ftypqt  ")
        assertEquals(FormatSniffer.Kind.MP4, FormatSniffer.sniff(tempFile(quickTime)))

        val mkv = bytes(byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()), "matroska")
        assertEquals(FormatSniffer.Kind.MKV, FormatSniffer.sniff(tempFile(mkv)))

        val webm = bytes(byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()), "webm")
        assertEquals(FormatSniffer.Kind.WEBM, FormatSniffer.sniff(tempFile(webm)))

        // AVI 与 WEBP 共用 RIFF 头，靠偏移 8 的 FourCC 区分
        val avi = bytes("RIFF", byteArrayOf(0, 0, 0, 0), "AVI LIST")
        assertEquals(FormatSniffer.Kind.AVI, FormatSniffer.sniff(tempFile(avi)))

        val ts = bytes(0x47, 0x40, 0x11, 0x10)
        assertEquals(FormatSniffer.Kind.TS, FormatSniffer.sniff(tempFile(ts)))
    }

    @Test
    fun video_kinds_are_flagged_as_video_not_image() {
        assertTrue(FormatSniffer.Kind.MP4.isVideo)
        assertFalse(FormatSniffer.Kind.MP4.isImage)
        assertTrue(FormatSniffer.Kind.JPEG.isImage)
        assertFalse(FormatSniffer.Kind.AVIF.isVideo)

        assertTrue(FormatSniffer.looksLikeVideoByName("VID_2024.MP4"))
        assertTrue(FormatSniffer.looksLikeVideoByName("movie.mkv"))
        assertTrue(FormatSniffer.looksLikeVideoByName("clip.3gp"))
        assertFalse(FormatSniffer.looksLikeVideoByName("IMG_0001.JPG"))
    }
}
