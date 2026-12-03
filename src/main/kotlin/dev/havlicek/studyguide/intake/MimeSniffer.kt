package dev.havlicek.studyguide.intake

import java.nio.file.Files
import java.nio.file.Path

/** What the leading bytes actually are. The header and the file name are claims, not evidence. */
enum class SniffedType(val mime: String, val kind: SourceKind) {
    JPEG("image/jpeg", SourceKind.IMAGE),
    PNG("image/png", SourceKind.IMAGE),
    PDF("application/pdf", SourceKind.PDF),
}

/**
 * Magic-byte sniff. JPEG is `FF D8 FF`, PNG is `89 50 4E 47`, PDF is `%PDF-`.
 * A known Content-Type or a known extension that disagrees with those bytes is a conflict.
 * `application/octet-stream`, a missing type, and an unknown extension are not claims.
 */
object MimeSniffer {
    fun sniff(path: Path): SniffedType? {
        val header = ByteArray(8)
        val read = Files.newInputStream(path).use { it.read(header) }
        if (read <= 0) return null
        return sniff(header, read)
    }

    fun sniff(header: ByteArray, length: Int = header.size): SniffedType? {
        if (length >= 3 &&
            header[0] == 0xFF.toByte() &&
            header[1] == 0xD8.toByte() &&
            header[2] == 0xFF.toByte()
        ) {
            return SniffedType.JPEG
        }
        if (length >= 4 &&
            header[0] == 0x89.toByte() &&
            header[1] == 0x50.toByte() &&
            header[2] == 0x4E.toByte() &&
            header[3] == 0x47.toByte()
        ) {
            return SniffedType.PNG
        }
        if (length >= 5 &&
            header[0] == '%'.code.toByte() &&
            header[1] == 'P'.code.toByte() &&
            header[2] == 'D'.code.toByte() &&
            header[3] == 'F'.code.toByte() &&
            header[4] == '-'.code.toByte()
        ) {
            return SniffedType.PDF
        }
        return null
    }

    /** True when a declared type or a known extension names a different format than [sniffed]. */
    fun conflicts(sniffed: SniffedType, contentType: String?, filename: String?): Boolean {
        val claims = listOfNotNull(fromContentType(contentType), fromFilename(filename))
        return claims.any { it != sniffed }
    }

    fun fromContentType(contentType: String?): SniffedType? {
        val raw = contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        if (raw.isEmpty()) return null
        return when (raw) {
            "image/jpeg", "image/jpg", "image/pjpeg" -> SniffedType.JPEG
            "image/png", "image/x-png" -> SniffedType.PNG
            "application/pdf", "application/x-pdf" -> SniffedType.PDF
            else -> null
        }
    }

    fun fromFilename(filename: String?): SniffedType? {
        val base = filename?.substringAfterLast('/')?.substringAfterLast('\\')?.trim().orEmpty()
        val dot = base.lastIndexOf('.')
        if (dot <= 0 || dot == base.lastIndex - 1) return null
        return when (base.substring(dot + 1).lowercase()) {
            "jpg", "jpeg" -> SniffedType.JPEG
            "png" -> SniffedType.PNG
            "pdf" -> SniffedType.PDF
            else -> null
        }
    }
}
