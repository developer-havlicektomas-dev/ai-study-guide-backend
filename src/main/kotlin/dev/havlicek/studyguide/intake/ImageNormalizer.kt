package dev.havlicek.studyguide.intake

import com.drew.imaging.ImageMetadataReader
import com.drew.metadata.exif.ExifIFD0Directory
import dev.havlicek.studyguide.api.ApiException
import dev.havlicek.studyguide.api.ErrorCode
import org.springframework.stereotype.Component
import java.awt.Color
import java.awt.geom.AffineTransform
import java.awt.image.BufferedImage
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Prepares an image for Phase 5 OCR: apply EXIF orientation, scale the long edge down to about
 * [UploadProperties.imageLongEdge], and re-encode. Re-encoding is what drops the EXIF segment
 * (the original bytes are never written back). The hash recorded on the document is the upload, not this file.
 */
@Component
class ImageNormalizer(private val props: UploadProperties) {
    fun normalize(path: Path, type: SniffedType) {
        val orientation = readOrientation(path)
        val decoded = try {
            ImageIO.read(path.toFile())
        } catch (e: IOException) {
            null
        } ?: throw ApiException(ErrorCode.INVALID_REQUEST, "Image could not be read")
        val oriented = if (orientation <= 1) decoded else orient(decoded, orientation)
        val scaled = scale(oriented, props.imageLongEdge)
        val partial = path.resolveSibling("normalized.partial")
        try {
            when (type) {
                SniffedType.JPEG -> writeJpeg(scaled, partial)
                SniffedType.PNG -> {
                    if (!ImageIO.write(scaled, "png", partial.toFile())) {
                        throw ApiException(ErrorCode.INVALID_REQUEST, "Image could not be encoded")
                    }
                }
                SniffedType.PDF -> throw IllegalArgumentException("PDF is not an image")
            }
            Files.move(partial, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: ApiException) {
            Files.deleteIfExists(partial)
            throw e
        } catch (e: Exception) {
            Files.deleteIfExists(partial)
            throw ApiException(ErrorCode.INVALID_REQUEST, "Image could not be encoded")
        }
    }

    private fun readOrientation(path: Path): Int = try {
        val directory = ImageMetadataReader.readMetadata(path.toFile())
            .getFirstDirectoryOfType(ExifIFD0Directory::class.java)
        if (directory == null || !directory.containsTag(ExifIFD0Directory.TAG_ORIENTATION)) 1
        else directory.getInteger(ExifIFD0Directory.TAG_ORIENTATION) ?: 1
    } catch (e: Exception) {
        1
    }

    private fun scale(image: BufferedImage, longEdge: Int): BufferedImage {
        val longest = max(image.width, image.height)
        if (longest <= longEdge) return image
        val factor = longEdge.toDouble() / longest
        val width = max(1, (image.width * factor).roundToInt())
        val height = max(1, (image.height * factor).roundToInt())
        val type = if (image.colorModel.hasAlpha()) BufferedImage.TYPE_INT_ARGB else BufferedImage.TYPE_INT_RGB
        val out = BufferedImage(width, height, type)
        val graphics = out.createGraphics()
        try {
            graphics.drawImage(image, 0, 0, width, height, null)
        } finally {
            graphics.dispose()
        }
        return out
    }

    /**
     * EXIF orientation 1..8. The transform matches the usual JPEG orientation table:
     * 6 is 90° clockwise, 8 is 90° counter-clockwise, 3 is 180°.
     */
    private fun orient(image: BufferedImage, orientation: Int): BufferedImage {
        val width = image.width
        val height = image.height
        val swap = orientation in 5..8
        val type = if (image.colorModel.hasAlpha()) BufferedImage.TYPE_INT_ARGB else BufferedImage.TYPE_INT_RGB
        val out = BufferedImage(if (swap) height else width, if (swap) width else height, type)
        val graphics = out.createGraphics()
        try {
            graphics.setRenderingHint(
                java.awt.RenderingHints.KEY_INTERPOLATION,
                java.awt.RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR,
            )
            graphics.transform(transform(orientation, width, height))
            graphics.drawImage(image, 0, 0, null)
        } finally {
            graphics.dispose()
        }
        return out
    }

    private fun transform(orientation: Int, width: Int, height: Int): AffineTransform = AffineTransform().apply {
        when (orientation) {
            2 -> {
                scale(-1.0, 1.0)
                translate(-width.toDouble(), 0.0)
            }
            3 -> {
                translate(width.toDouble(), height.toDouble())
                rotate(Math.PI)
            }
            4 -> {
                scale(1.0, -1.0)
                translate(0.0, -height.toDouble())
            }
            5 -> {
                rotate(-Math.PI / 2)
                scale(-1.0, 1.0)
            }
            6 -> {
                translate(height.toDouble(), 0.0)
                rotate(Math.PI / 2)
            }
            7 -> {
                scale(-1.0, 1.0)
                translate(-height.toDouble(), 0.0)
                translate(0.0, width.toDouble())
                rotate(3 * Math.PI / 2)
            }
            8 -> {
                translate(0.0, width.toDouble())
                rotate(3 * Math.PI / 2)
            }
        }
    }

    private fun writeJpeg(image: BufferedImage, target: Path) {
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
        if (!writers.hasNext()) throw ApiException(ErrorCode.INVALID_REQUEST, "Image could not be encoded")
        val writer = writers.next()
        try {
            Files.newOutputStream(target).use { output ->
                ImageIO.createImageOutputStream(output).use { stream ->
                    writer.output = stream
                    val params = writer.defaultWriteParam
                    params.compressionMode = ImageWriteParam.MODE_EXPLICIT
                    params.compressionQuality = JPEG_QUALITY
                    writer.write(null, IIOImage(rgb, null, null), params)
                }
            }
        } finally {
            writer.dispose()
        }
    }

    companion object {
        private const val JPEG_QUALITY = 0.85f
    }
}
