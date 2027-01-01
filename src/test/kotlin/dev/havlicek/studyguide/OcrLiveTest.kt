package dev.havlicek.studyguide

import dev.havlicek.studyguide.llm.DevBudgetGuardExtension
import dev.havlicek.studyguide.llm.LlmDefaults
import dev.havlicek.studyguide.llm.LlmGateway
import dev.havlicek.studyguide.llm.LlmGuard
import dev.havlicek.studyguide.llm.OcrPageRequest
import dev.havlicek.studyguide.llm.Plan
import dev.havlicek.studyguide.llm.assumeDevBudgetOpen
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.ActiveProfiles
import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * One English and one Czech page through the OCR gateway. Images are drawn here, not checked in.
 * Excluded from `./gradlew build`; run with `./gradlew liveTest` (needs OPENAI_API_KEY).
 */
@Tag("live")
@EnabledIfEnvironmentVariable(named = "OPENAI_API_KEY", matches = ".+")
@SpringBootTest(properties = ["studyguide.ocr.transport=openai"])
@ActiveProfiles("test")
@ExtendWith(DevBudgetGuardExtension::class)
@Timeout(3, unit = TimeUnit.MINUTES)
class OcrLiveTest(
    @Autowired private val gateway: LlmGateway,
    @Autowired private val guard: LlmGuard,
    @Autowired private val users: dev.havlicek.studyguide.auth.AppUserRepository,
) {
    @BeforeEach
    fun skipWhenDevBudgetClosed() = assumeDevBudgetOpen(guard)

    @Test
    fun `transcribes a small english page and a small czech page`() {
        val userId = users.upsertByFirebaseUid("live-ocr-" + UUID.randomUUID(), null)
        val english = gateway.ocrPage(request(userId, render("The quick brown fox jumps over the lazy dog.")))
        assertEquals(LlmDefaults.LUNA, english.model)
        assertEquals("none", english.effort)
        assertEquals("en", english.entity!!.language)
        assertTrue(
            english.entity.text.contains("fox", ignoreCase = true),
            "english transcription was ${english.entity.text.length} chars",
        )

        val czech = gateway.ocrPage(request(userId, render("Příliš žluťoučký kůň")))
        assertEquals("cs", czech.entity!!.language)
        val text = czech.entity.text
        assertTrue(
            text.contains("žluťoučký") || text.contains("kůň") || text.contains("Příliš"),
            "czech transcription was ${text.length} chars and lost the diacritics",
        )
    }

    private fun request(userId: UUID, png: ByteArray) = OcrPageRequest(
        userId = userId,
        plan = Plan.FREE,
        jobId = null,
        image = png,
        mimeType = "image/png",
    )

    private fun render(text: String): ByteArray {
        val font = font()
        val image = BufferedImage(1400, 280, BufferedImage.TYPE_INT_RGB)
        val graphics = image.createGraphics()
        try {
            graphics.color = Color.WHITE
            graphics.fillRect(0, 0, image.width, image.height)
            graphics.color = Color.BLACK
            graphics.font = font
            graphics.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            graphics.drawString(text, 48, 160)
        } finally {
            graphics.dispose()
        }
        val out = ByteArrayOutputStream()
        check(ImageIO.write(image, "png", out)) { "png writer missing" }
        return out.toByteArray()
    }

    private fun font(): Font {
        val file = listOf(
            "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf",
            "/usr/share/fonts/truetype/liberation/LiberationSans-Regular.ttf",
            "/usr/share/fonts/truetype/noto/NotoSans-Regular.ttf",
        ).map(::File).firstOrNull { it.isFile }
        if (file != null) return Font.createFont(Font.TRUETYPE_FONT, file).deriveFont(64f)
        return Font(Font.SANS_SERIF, Font.PLAIN, 64)
    }
}
