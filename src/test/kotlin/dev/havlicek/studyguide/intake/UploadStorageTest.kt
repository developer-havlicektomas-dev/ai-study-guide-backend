package dev.havlicek.studyguide.intake

import dev.havlicek.studyguide.api.ApiException
import dev.havlicek.studyguide.api.ErrorCode
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

class UploadStorageTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `the limit is enforced mid-stream and the partial file is deleted`() {
        val storage = storage()
        val id = UUID.randomUUID()
        val total = 50_000
        val payload = ByteArray(total) { 0x61 }
        val counting = CountingInputStream(ByteArrayInputStream(payload))
        val max = 1_000L
        try {
            storage.writeBounded(id, counting, max)
            fail("expected the copy to stop")
        } catch (e: ApiException) {
            assertEquals(ErrorCode.PAYLOAD_TOO_LARGE, e.code)
        }
        assertTrue(counting.readBytes < total, "the rest of the stream was still consumed (${counting.readBytes})")
        assertTrue(counting.readBytes <= max + UploadStorage.BUFFER_BYTES)
        assertFalse(storage.exists(id))
        assertFalse(Files.exists(storage.location(id).resolve(UploadStorage.PARTIAL_NAME)))
    }

    @Test
    fun `a file exactly at the limit is kept and one extra byte is not`() {
        val storage = storage()
        val ok = UUID.randomUUID()
        val written = storage.writeBounded(ok, ByteArrayInputStream(ByteArray(32) { 1 }), 32)
        assertEquals(32L, written.size)
        assertEquals(64, written.sha256.length)
        assertTrue(storage.exists(ok))

        val over = UUID.randomUUID()
        try {
            storage.writeBounded(over, ByteArrayInputStream(ByteArray(33) { 1 }), 32)
            fail("expected the extra byte to be rejected")
        } catch (e: ApiException) {
            assertEquals(ErrorCode.PAYLOAD_TOO_LARGE, e.code)
        }
        assertFalse(storage.exists(over))
    }

    @Test
    fun `directories are private and a crashed leftover older than 15 minutes is removed`() {
        val storage = storage()
        storage.ensureBase()
        val basePerms = Files.getPosixFilePermissions(temp.toAbsolutePath().normalize())
        assertEquals(
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE),
            basePerms,
        )

        val crashed = UUID.randomUUID()
        storage.writeBounded(crashed, ByteArrayInputStream("leftover".encodeToByteArray()), 100)
        val filePerms = Files.getPosixFilePermissions(storage.location(crashed).resolve(UploadStorage.FILE_NAME))
        assertEquals(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), filePerms)
        storage.markModified(crashed, Instant.now().minus(Duration.ofMinutes(20)))

        val fresh = UUID.randomUUID()
        storage.writeBounded(fresh, ByteArrayInputStream("keep".encodeToByteArray()), 100)

        val removed = storage.deleteOlderThan(Instant.now().minus(Duration.ofMinutes(15)))
        assertEquals(listOf(crashed), removed)
        assertFalse(storage.exists(crashed))
        assertTrue(storage.exists(fresh))
        assertTrue(storage.delete(fresh))
        assertFalse(storage.exists(fresh))
    }

    private fun storage() = UploadStorage(UploadProperties(tempDir = temp.toAbsolutePath().toString()))

    private class CountingInputStream(private val delegate: InputStream) : InputStream() {
        var readBytes: Long = 0
            private set

        override fun read(): Int {
            val value = delegate.read()
            if (value >= 0) readBytes++
            return value
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = delegate.read(b, off, len)
            if (n > 0) readBytes += n
            return n
        }
    }
}
