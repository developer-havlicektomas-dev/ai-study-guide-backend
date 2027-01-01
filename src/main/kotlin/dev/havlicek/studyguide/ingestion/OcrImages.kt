package dev.havlicek.studyguide.ingestion

import dev.havlicek.studyguide.jobs.JobPermanentException
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import kotlin.math.max

/**
 * Bytes actually sent to OCR. Intake already scales uploads to the long-edge limit; this only
 * rescales a file that is still larger, and it never writes the result to disk.
 */
internal object OcrImages {
    fun prepare(path: Path, mimeType: String, longEdge: Int): Pair<ByteArray, String> {
        val image = try {
            ImageIO.read(path.toFile())
        } catch (_: Exception) {
            null
        } ?: throw JobPermanentException("Image could not be read", "INVALID_REQUEST")
        if (max(image.width, image.height) <= longEdge) {
            return Files.readAllBytes(path) to mimeType
        }
        val scaled = scaleLongEdge(image, longEdge)
        return when (mimeType) {
            "image/jpeg" -> jpeg(scaled) to "image/jpeg"
            "image/png" -> png(scaled) to "image/png"
            else -> throw JobPermanentException("OCR image must be JPEG or PNG", "INVALID_REQUEST")
        }
    }

    private fun png(image: BufferedImage): ByteArray {
        val out = ByteArrayOutputStream()
        if (!ImageIO.write(image, "png", out)) throw JobPermanentException("Image could not be encoded", "INVALID_REQUEST")
        return out.toByteArray()
    }

    private fun jpeg(image: BufferedImage): ByteArray {
        val rgb = if (image.type == BufferedImage.TYPE_INT_RGB) image else {
            val copy = BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_RGB)
            val graphics = copy.createGraphics()
            try {
                graphics.color = Color.WHITE
                graphics.fillRect(0, 0, image.width, image.height)
                graphics.drawImage(image, 0, 0, null)
            } finally {
                graphics.dispose()
            }
            copy
        }
        val writers = ImageIO.getImageWritersByFormatName("jpeg")
        if (!writers.hasNext()) throw JobPermanentException("Image could not be encoded", "INVALID_REQUEST")
        val writer = writers.next()
        try {
            val out = ByteArrayOutputStream()
            ImageIO.createImageOutputStream(out).use { stream ->
                writer.output = stream
                val params = writer.defaultWriteParam
                params.compressionMode = ImageWriteParam.MODE_EXPLICIT
                params.compressionQuality = 0.85f
                writer.write(null, IIOImage(rgb, null, null), params)
            }
            return out.toByteArray()
        } finally {
            writer.dispose()
        }
    }
}
