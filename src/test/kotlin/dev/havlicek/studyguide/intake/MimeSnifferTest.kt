package dev.havlicek.studyguide.intake

import org.junit.jupiter.api.Test
import java.nio.file.Files
import kotlin.io.path.writeBytes
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MimeSnifferTest {
    @Test
    fun `jpeg png and pdf magic bytes are recognised and nothing else is`() {
        assertEquals(SniffedType.JPEG, MimeSniffer.sniff(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())))
        assertEquals(SniffedType.PNG, MimeSniffer.sniff(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D)))
        assertEquals(SniffedType.PDF, MimeSniffer.sniff("%PDF-1.7".encodeToByteArray()))
        assertNull(MimeSniffer.sniff("this is plain text".encodeToByteArray()))
        assertNull(MimeSniffer.sniff("%PDF".encodeToByteArray()))
        assertNull(MimeSniffer.sniff(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x00)))
    }

    @Test
    fun `a declared type or extension that disagrees with the bytes is a conflict`() {
        assertTrue(MimeSniffer.conflicts(SniffedType.JPEG, "image/png", "photo.png"))
        assertTrue(MimeSniffer.conflicts(SniffedType.JPEG, "image/jpeg", "scan.pdf"))
        assertTrue(MimeSniffer.conflicts(SniffedType.PDF, "application/pdf", "notes.png"))
        assertFalse(MimeSniffer.conflicts(SniffedType.JPEG, "image/jpeg", "photo.jpg"))
        assertFalse(MimeSniffer.conflicts(SniffedType.JPEG, "application/octet-stream", "upload.bin"))
        assertFalse(MimeSniffer.conflicts(SniffedType.PDF, null, null))
        assertFalse(MimeSniffer.conflicts(SniffedType.PNG, "image/png; charset=binary", "x.PNG"))
    }

    @Test
    fun `sniffing a file reads the leading bytes`() {
        val path = Files.createTempFile("sniff", ".bin")
        path.writeBytes(TestFiles.png(8, 8))
        assertEquals(SniffedType.PNG, MimeSniffer.sniff(path))
        Files.deleteIfExists(path)
    }
}
