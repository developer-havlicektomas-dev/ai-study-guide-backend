package dev.havlicek.studyguide.intake

import com.drew.imaging.ImageMetadataReader
import com.drew.metadata.exif.ExifIFD0Directory
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.awt.Color
import java.awt.image.BufferedImage
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.io.path.writeBytes
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ImageNormalizerTest {
    @TempDir
    lateinit var temp: Path

    private lateinit var normalizer: ImageNormalizer

    @BeforeEach
    fun setup() {
        normalizer = ImageNormalizer(UploadProperties(tempDir = temp.toAbsolutePath().toString(), imageLongEdge = 1600))
    }

    @Test
    fun `exif orientation is applied and the segment is stripped`() {
        val width = 40
        val height = 20
        val jpeg = TestFiles.jpeg(width, height) { image ->
            val graphics = image.createGraphics()
            graphics.color = Color.RED
            graphics.fillRect(0, 0, width / 2, height)
            graphics.color = Color.BLUE
            graphics.fillRect(width / 2, 0, width / 2, height)
            graphics.dispose()
        }
        val path = temp.resolve("oriented.jpg")
        path.writeBytes(TestFiles.withExifOrientation(jpeg, 6))
        val before = ImageMetadataReader.readMetadata(path.toFile()).getFirstDirectoryOfType(ExifIFD0Directory::class.java)
        assertEquals(6, before?.getInteger(ExifIFD0Directory.TAG_ORIENTATION))

        normalizer.normalize(path, SniffedType.JPEG)

        val after = ImageIO.read(path.toFile())
        assertEquals(height, after.width)
        assertEquals(width, after.height)
        // 90° clockwise turns the red left half into the top half. Sample inside the region, away from the edge.
        val top = after.getRGB(height / 2, 4)
        val bottom = after.getRGB(height / 2, width - 4)
        assertTrue(Color(top).red > 200 && Color(top).blue < 40, "top pixel was ${Color(top)}")
        assertTrue(Color(bottom).blue > 200 && Color(bottom).red < 40, "bottom pixel was ${Color(bottom)}")
        assertNull(ImageMetadataReader.readMetadata(path.toFile()).getFirstDirectoryOfType(ExifIFD0Directory::class.java))
    }

    @Test
    fun `the long edge is scaled down to about 1600 pixels`() {
        val path = temp.resolve("wide.png")
        path.writeBytes(TestFiles.png(3200, 800))
        normalizer.normalize(path, SniffedType.PNG)
        val image = ImageIO.read(path.toFile())
        assertEquals(1600, image.width)
        assertEquals(400, image.height)
    }

    @Test
    fun `a small image keeps its size and loses any exif`() {
        val path = temp.resolve("small.jpg")
        path.writeBytes(TestFiles.withExifOrientation(TestFiles.jpeg(30, 10), 1))
        normalizer.normalize(path, SniffedType.JPEG)
        val image = ImageIO.read(path.toFile())
        assertEquals(30, image.width)
        assertEquals(10, image.height)
        assertNull(ImageMetadataReader.readMetadata(path.toFile()).getFirstDirectoryOfType(ExifIFD0Directory::class.java))
    }
}
