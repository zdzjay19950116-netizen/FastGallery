package com.fastgallery.local.image

import java.io.File
import java.io.RandomAccessFile

/**
 * 文件头（魔数）判定。只信扩展名会被国产 ROM 坑：`.webp` 常被标成 image/jpeg、
 * `.avif` 被标成 application/octet-stream（§7.2）。卡上直扫时用这里做复核。
 *
 * P2 只判定"是不是能显示的图片"，具体解码仍由 P1 定版的 Coil/avif-coder 负责。
 */
object FormatSniffer {

    enum class Kind { JPEG, PNG, WEBP, GIF, BMP, AVIF, HEIC, UNKNOWN }

    private const val HEADER_SIZE = 64

    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif", "avif", "heic", "heif", "bmp")

    private val HEIC_BRANDS = setOf("heic", "heix", "heim", "heis", "mif1", "msf1", "hevc", "hevx")

    fun looksLikeImageByName(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in IMAGE_EXTENSIONS
    }

    /** 读文件前 64 字节判定；读不了（权限/损坏/被占用）返回 UNKNOWN，不抛异常 */
    fun sniff(file: File): Kind {
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val available = raf.length()
                if (available <= 0L) {
                    Kind.UNKNOWN
                } else {
                    val size = minOf(available, HEADER_SIZE.toLong()).toInt()
                    val bytes = ByteArray(size)
                    var read = 0
                    while (read < size) {
                        val n = raf.read(bytes, read, size - read)
                        if (n <= 0) break
                        read += n
                    }
                    if (read < 2) Kind.UNKNOWN else sniff(bytes.copyOf(read))
                }
            }
        } catch (t: Throwable) {
            Kind.UNKNOWN
        }
    }

    fun sniff(bytes: ByteArray): Kind {
        if (bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()) {
            return Kind.JPEG
        }
        if (startsWith(bytes, PNG_MAGIC)) return Kind.PNG
        if (startsWith(bytes, GIF_MAGIC)) return Kind.GIF
        if (startsWith(bytes, RIFF_MAGIC) && bytes.size >= 12 &&
            bytes.copyOfRange(8, 12).contentEquals(WEBP_MAGIC)
        ) {
            return Kind.WEBP
        }
        if (startsWith(bytes, BMP_MAGIC)) return Kind.BMP
        if (bytes.size >= 12 && String(bytes, 4, 4, Charsets.UTF_8) == "ftyp") {
            val brand = String(bytes, 8, 4, Charsets.UTF_8)
            if (brand.startsWith("avi")) return Kind.AVIF // avif / avis（动图 AVIF brand 是 avis）
            if (brand in HEIC_BRANDS) return Kind.HEIC
        }
        // 兜底：部分封装把 brand 放在兼容列表里，扫前 32 字节的 ASCII 找 avif/avis
        val head = String(bytes, 0, minOf(bytes.size, 32), Charsets.UTF_8)
        if (head.contains("avif") || head.contains("avis")) return Kind.AVIF
        return Kind.UNKNOWN
    }

    private fun startsWith(bytes: ByteArray, magic: ByteArray): Boolean {
        if (bytes.size < magic.size) return false
        for (i in magic.indices) {
            if (bytes[i] != magic[i]) return false
        }
        return true
    }

    private val PNG_MAGIC = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    private val GIF_MAGIC = byteArrayOf(0x47, 0x49, 0x46, 0x38)
    private val RIFF_MAGIC = byteArrayOf(0x52, 0x49, 0x46, 0x46)
    private val WEBP_MAGIC = byteArrayOf(0x57, 0x45, 0x42, 0x50)
    private val BMP_MAGIC = byteArrayOf(0x42, 0x4D)
}
