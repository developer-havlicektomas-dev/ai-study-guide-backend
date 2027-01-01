package dev.havlicek.studyguide.intake

import dev.havlicek.studyguide.api.ApiException
import dev.havlicek.studyguide.api.ErrorCode
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.io.InputStream
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest
import java.time.Instant
import java.util.Comparator
import java.util.UUID

data class WrittenUpload(val path: Path, val size: Long, val sha256: String)

/**
 * One private directory per document under [UploadProperties.tempDir].
 * The copy stops as soon as the byte count passes the caller's limit and the partial file is removed
 * in the same call — the servlet multipart ceiling is only a backstop above that limit.
 * Directories are `0700` and files are `0600` where the filesystem supports POSIX permissions.
 */
@Component
class UploadStorage(props: UploadProperties) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val base: Path = Path.of(props.tempDir).toAbsolutePath().normalize()
    private val posix = FileSystems.getDefault().supportedFileAttributeViews().contains("posix")

    fun ensureBase() {
        Files.createDirectories(base)
        restrictDirectory(base)
    }

    fun location(id: UUID): Path = jobDir(id)

    fun exists(id: UUID): Boolean = Files.exists(jobDir(id))

    fun childIds(): List<UUID> {
        if (!Files.isDirectory(base)) return emptyList()
        return Files.newDirectoryStream(base).use { stream ->
            stream.mapNotNull { child ->
                runCatching { UUID.fromString(child.fileName.toString()) }.getOrNull()
            }.toList()
        }
    }

    /**
     * Copies [input] into `{temp}/{id}/original`. Throws [ErrorCode.PAYLOAD_TOO_LARGE] without keeping
     * the partial file when the stream crosses [maxBytes]. The hash is of the bytes actually stored.
     */
    fun writeBounded(id: UUID, input: InputStream, maxBytes: Long): WrittenUpload {
        require(maxBytes >= 1)
        val dir = createJobDir(id)
        val partial = dir.resolve(PARTIAL_NAME)
        val target = dir.resolve(FILE_NAME)
        try {
            val written = copyBounded(partial, input, maxBytes)
            Files.move(partial, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            restrictFile(target)
            return WrittenUpload(target, written.size, written.sha256)
        } catch (e: Exception) {
            deleteTree(dir)
            throw e
        }
    }

    /** Deletes the document directory. True when it is gone (including when it was already gone). */
    fun delete(id: UUID): Boolean {
        val dir = jobDir(id)
        return try {
            deleteTree(dir)
            !Files.exists(dir)
        } catch (e: Exception) {
            log.warn("could not delete upload directory {}", id)
            !Files.exists(dir)
        }
    }

    /** Removes child directories last modified before [cutoff]. The names that were UUIDs are returned. */
    fun deleteOlderThan(cutoff: Instant): List<UUID> {
        if (!Files.isDirectory(base)) return emptyList()
        val removed = mutableListOf<UUID>()
        Files.newDirectoryStream(base).use { stream ->
            for (child in stream) {
                val modified = Files.getLastModifiedTime(child).toInstant()
                if (!modified.isBefore(cutoff)) continue
                val id = runCatching { UUID.fromString(child.fileName.toString()) }.getOrNull()
                try {
                    deleteTree(child)
                } catch (e: Exception) {
                    log.warn("could not sweep upload directory {}", child.fileName)
                    continue
                }
                if (id != null && !Files.exists(child)) removed += id
            }
        }
        return removed
    }

    /** `0600` on the stored file. Image normalization rewrites it, so intake seals again afterwards. */
    fun seal(id: UUID) {
        val file = jobDir(id).resolve(FILE_NAME)
        if (Files.exists(file)) restrictFile(file)
    }

    fun markModified(id: UUID, whenModified: Instant) {
        val dir = jobDir(id)
        val time = FileTime.from(whenModified)
        Files.setLastModifiedTime(dir, time)
        val file = dir.resolve(FILE_NAME)
        if (Files.exists(file)) Files.setLastModifiedTime(file, time)
    }

    private fun copyBounded(target: Path, input: InputStream, maxBytes: Long): WrittenUpload {
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        Files.newOutputStream(target).use { out ->
            val buffer = ByteArray(BUFFER_BYTES)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                if (size + n > maxBytes) {
                    throw ApiException(
                        ErrorCode.PAYLOAD_TOO_LARGE,
                        "File exceeds the upload limit of $maxBytes bytes",
                        mapOf("maxBytes" to maxBytes),
                    )
                }
                digest.update(buffer, 0, n)
                out.write(buffer, 0, n)
                size += n
            }
        }
        restrictFile(target)
        return WrittenUpload(target, size, digest.digest().toHex())
    }

    private fun createJobDir(id: UUID): Path {
        ensureBase()
        val dir = jobDir(id)
        Files.createDirectories(dir)
        restrictDirectory(dir)
        return dir
    }

    private fun jobDir(id: UUID): Path {
        val dir = base.resolve(id.toString()).normalize()
        if (!dir.startsWith(base)) throw IllegalArgumentException("upload path escaped the temp directory")
        return dir
    }

    private fun deleteTree(root: Path) {
        if (!root.normalize().startsWith(base)) return
        if (Files.isSymbolicLink(root)) {
            Files.deleteIfExists(root)
            return
        }
        if (!Files.exists(root)) return
        Files.walk(root).use { walk ->
            walk.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    private fun restrictDirectory(path: Path) {
        if (!posix) return
        Files.setPosixFilePermissions(
            path,
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE),
        )
    }

    private fun restrictFile(path: Path) {
        if (!posix || !Files.exists(path)) return
        Files.setPosixFilePermissions(
            path,
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
        )
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    companion object {
        const val FILE_NAME = "original"
        const val PARTIAL_NAME = "original.partial"
        /** Visible to the mid-stream test so the bound stays in one place. */
        const val BUFFER_BYTES = 8192
    }
}
