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
}
