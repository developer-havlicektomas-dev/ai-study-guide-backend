package dev.havlicek.studyguide.intake

import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO

/** PDFs and images built in memory. Nothing here is a checked-in binary. */
object TestFiles {
    /** One page per entry. A null entry is a page with no text layer. */
    fun pdf(vararg lines: String?): ByteArray {
        val out = ByteArrayOutputStream()
        PDDocument().use { doc ->
            val font = PDType1Font(Standard14Fonts.FontName.HELVETICA)
            for (line in lines) {
                val page = PDPage()
                doc.addPage(page)
                if (line != null) {
                    PDPageContentStream(doc, page).use { stream ->
                        stream.beginText()
                        stream.setFont(font, 12f)
                        stream.newLineAtOffset(72f, 700f)
                        stream.showText(line)
                        stream.endText()
                    }
                }
            }
            doc.save(out)
        }
        return out.toByteArray()
    }

    fun jpeg(width: Int, height: Int, paint: (BufferedImage) -> Unit = { fill(it, Color(180, 40, 40)) }): ByteArray =
        raster(width, height, "jpg", paint)

    fun png(width: Int, height: Int, paint: (BufferedImage) -> Unit = { fill(it, Color(40, 80, 180)) }): ByteArray =
        raster(width, height, "png", paint)

    /** Inserts a minimal EXIF APP1 segment (orientation tag only) just after the JPEG SOI. */
    fun withExifOrientation(jpeg: ByteArray, orientation: Int): ByteArray {
        require(jpeg.size >= 2 && jpeg[0] == 0xFF.toByte() && jpeg[1] == 0xD8.toByte()) { "not a jpeg" }
        val exif = exifApp1(orientation)
        val out = ByteArray(jpeg.size + exif.size)
        out[0] = jpeg[0]
        out[1] = jpeg[1]
        System.arraycopy(exif, 0, out, 2, exif.size)
        System.arraycopy(jpeg, 2, out, 2 + exif.size, jpeg.size - 2)
        return out
    }

    private fun raster(width: Int, height: Int, format: String, paint: (BufferedImage) -> Unit): ByteArray {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        paint(image)
        val out = ByteArrayOutputStream()
        check(ImageIO.write(image, format, out)) { "no writer for $format" }
        return out.toByteArray()
    }

    private fun fill(image: BufferedImage, color: Color) {
        val graphics = image.createGraphics()
        try {
            graphics.color = color
            graphics.fillRect(0, 0, image.width, image.height)
        } finally {
            graphics.dispose()
        }
    }

    private fun exifApp1(orientation: Int): ByteArray {
        val tiff = byteArrayOf(
            'I'.code.toByte(), 'I'.code.toByte(), 0x2A, 0x00,
            0x08, 0x00, 0x00, 0x00,
            0x01, 0x00,
            0x12, 0x01,
            0x03, 0x00,
            0x01, 0x00, 0x00, 0x00,
            (orientation and 0xFF).toByte(), ((orientation ushr 8) and 0xFF).toByte(), 0x00, 0x00,
            0x00, 0x00, 0x00, 0x00,
        )
        val payload = byteArrayOf(0x45, 0x78, 0x69, 0x66, 0x00, 0x00) + tiff
        val length = payload.size + 2
        return byteArrayOf(
            0xFF.toByte(), 0xE1.toByte(),
            ((length ushr 8) and 0xFF).toByte(), (length and 0xFF).toByte(),
        ) + payload
    }
}
