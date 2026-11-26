package com.fastgallery.local.image

import java.io.File
import java.io.RandomAccessFile

/**
 * 文件头（魔数）判定。只信扩展名会被国产 ROM 坑：`.webp` 常被标成 image/jpeg、
 * `.avif` 被标成 application/octet-stream（§7.2）。卡上直扫时用这里做复核。
 *
 * P2 判定"能不能显示的图片"，P5 加上视频（mp4/mkv/avi/webm/ts），具体解码仍由系统/外部播放器负责。
 */
object FormatSniffer {

    enum class Kind {
        JPEG, PNG, WEBP, GIF, BMP, AVIF, HEIC,
        MP4, MKV, AVI, WEBM, TS,
        UNKNOWN;

        val isVideo: Boolean
            get() = this == MP4 || this == MKV || this == AVI || this == WEBM || this == TS

        val isImage: Boolean
            get() = !isVideo && this != UNKNOWN
    }

    private const val HEADER_SIZE = 64

    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif", "avif", "heic", "heif", "bmp")

    /** §5.5 的视频扩展名白名单，与直扫的"扩展名初筛"一致 */
    private val VIDEO_EXTENSIONS = setOf(
        "mp4", "m4v", "mov", "3gp", "3g2", "mkv", "webm", "avi", "ts", "m2ts", "mts",
    )

    private val HEIC_BRANDS = setOf("heic", "heix", "heim", "heis", "mif1", "msf1", "hevc", "hevx")

    fun looksLikeImageByName(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in IMAGE_EXTENSIONS
    }

    fun looksLikeVideoByName(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in VIDEO_EXTENSIONS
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
        // RIFF 容器有两种：WEBP（图片）与 AVI（视频），前面已经判过 WEBP
        if (startsWith(bytes, RIFF_MAGIC) && bytes.size >= 12 &&
            bytes.copyOfRange(8, 12).contentEquals(AVI_MAGIC)
        ) {
            return Kind.AVI
        }
        // Matroska 家族：EBML 头，docType 在同一段头部里，靠 webm 关键字区分
        if (startsWith(bytes, EBML_MAGIC)) {
            val head = String(bytes, 0, minOf(bytes.size, EBML_HEAD), Charsets.UTF_8)
            return if (head.contains("webm")) Kind.WEBM else Kind.MKV
        }
        // MPEG-TS：同步字节 0x47 每 188 字节出现一次（只读 64 字节时只看首字节 + 第二个包位置）
        if (bytes[0] == 0x47.toByte() && bytes.size >= 2 &&
            (bytes.size <= 188 || bytes[188] == 0x47.toByte())
        ) {
            return Kind.TS
        }
        if (bytes.size >= 12 && String(bytes, 4, 4, Charsets.UTF_8) == "ftyp") {
            val brand = String(bytes, 8, 4, Charsets.UTF_8)
            if (brand.startsWith("avi")) return Kind.AVIF // avif / avis（动图 AVIF brand 是 avis）
            if (brand in HEIC_BRANDS) return Kind.HEIC
            // 其余 ftyp 都是 ISO-BMFF 视频：isom/mp42/qt/3gp4/M4V…（品牌太多，不逐个枚举）
            return Kind.MP4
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
    private val AVI_MAGIC = byteArrayOf(0x41, 0x56, 0x49, 0x20)
    private val BMP_MAGIC = byteArrayOf(0x42, 0x4D)
    private val EBML_MAGIC = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte())

    /** EBML 的 docType 在头部前 40 字节内（"webm" / "matroska"） */
    private const val EBML_HEAD = 40
}
