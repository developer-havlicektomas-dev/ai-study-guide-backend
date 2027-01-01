package dev.havlicek.studyguide.llm

import org.junit.jupiter.api.Test
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import java.math.BigDecimal
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ModelProfilesTest {
    private val profiles = ModelProfiles(LlmProperties())

    @Test
    fun `each job and plan resolves to the default model and effort`() {
        val luna = LlmDefaults.LUNA
        val terra = LlmDefaults.TERRA
        assertEquals(luna to "none", chat(LlmJob.OCR, Plan.FREE))
        assertEquals(terra to "none", chat(LlmJob.OCR, Plan.PRO))
        assertEquals(luna to "low", chat(LlmJob.GENERATE, Plan.FREE))
        assertEquals(terra to "low", chat(LlmJob.GENERATE, Plan.PRO))
        assertEquals(luna to "none", chat(LlmJob.GRADE, Plan.FREE))
        assertEquals(terra to "none", chat(LlmJob.GRADE, Plan.PRO))
        assertEquals(luna to "low", chat(LlmJob.ASK, Plan.FREE))
        assertEquals(terra to "low", chat(LlmJob.ASK, Plan.PRO))
        assertEquals(luna to "none", chat(LlmJob.EXPLAIN, Plan.FREE))
        assertEquals(terra to "none", chat(LlmJob.EXPLAIN, Plan.PRO))
        assertEquals(1024, profiles.resolve(LlmJob.EXPLAIN, Plan.FREE).maxOutputTokens)
        assertEquals(Duration.ofSeconds(90), profiles.resolve(LlmJob.EXPLAIN, Plan.PRO).timeout)
        assertEquals(LlmDefaults.EMBEDDING, profiles.resolve(LlmJob.EMBED, Plan.FREE).model)
        assertEquals(LlmDefaults.EMBEDDING, profiles.resolve(LlmJob.EMBED, Plan.PRO).model)
        assertNull(profiles.resolve(LlmJob.EMBED, Plan.FREE).effort)
        assertNull(profiles.resolve(LlmJob.EMBED, Plan.PRO).maxOutputTokens)
        assertEquals(Duration.ofSeconds(60), profiles.resolve(LlmJob.GRADE, Plan.FREE).timeout)
        assertEquals(2048, profiles.resolve(LlmJob.GRADE, Plan.PRO).maxOutputTokens)
    }

    @Test
    fun `a pin replaces the chat model and leaves effort, tokens, timeout and embeddings`() {
        EvalModelPin.use("gpt-pin") {
            val grade = profiles.resolve(LlmJob.GRADE, Plan.FREE)
            assertEquals("gpt-pin", grade.model)
            assertEquals("none", grade.effort)
            assertEquals(2048, grade.maxOutputTokens)
            assertEquals(Duration.ofSeconds(60), grade.timeout)
            assertEquals(LlmDefaults.EMBEDDING, profiles.resolve(LlmJob.EMBED, Plan.PRO).model)
            EvalModelPin.use(LlmDefaults.TERRA) {
                assertEquals(LlmDefaults.TERRA, profiles.resolve(LlmJob.ASK, Plan.FREE).model)
                assertEquals("low", profiles.resolve(LlmJob.ASK, Plan.FREE).effort)
            }
            assertEquals("gpt-pin", profiles.resolve(LlmJob.OCR, Plan.PRO).model)
        }
        assertEquals(LlmDefaults.LUNA, profiles.resolve(LlmJob.OCR, Plan.FREE).model)
    }

    @Test
    fun `a config override replaces only the fields it sets`() {
        val props = LlmProperties(
            profiles = mapOf(
                LlmJob.GRADE to mapOf(Plan.FREE to ProfileOverride(model = "gpt-override", maxOutputTokens = 111)),
                LlmJob.ASK to mapOf(Plan.PRO to ProfileOverride(effort = "high")),
                LlmJob.OCR to mapOf(Plan.FREE to ProfileOverride(timeout = Duration.ofSeconds(15))),
                LlmJob.EMBED to mapOf(Plan.PRO to ProfileOverride(model = "text-embedding-3-large", effort = "low")),
            ),
        )
        val profiles = ModelProfiles(props)
        val grade = profiles.resolve(LlmJob.GRADE, Plan.FREE)
        assertEquals("gpt-override", grade.model)
        assertEquals("none", grade.effort)
        assertEquals(111, grade.maxOutputTokens)
        assertEquals(Duration.ofSeconds(60), grade.timeout)
        val ask = profiles.resolve(LlmJob.ASK, Plan.PRO)
        assertEquals(LlmDefaults.TERRA, ask.model)
        assertEquals("high", ask.effort)
        assertEquals(Duration.ofSeconds(15), profiles.resolve(LlmJob.OCR, Plan.FREE).timeout)
        assertEquals(LlmDefaults.TERRA, profiles.resolve(LlmJob.OCR, Plan.PRO).model)
        val embed = profiles.resolve(LlmJob.EMBED, Plan.PRO)
        assertEquals("text-embedding-3-large", embed.model)
        assertNull(embed.effort)
    }

    @Test
    fun `profile overrides bind from studyguide llm profiles`() {
        ApplicationContextRunner()
            .withUserConfiguration(EnableLlmProps::class.java)
            .withPropertyValues(
                "studyguide.llm.profiles.GRADE.FREE.model=gpt-override",
                "studyguide.llm.profiles.ASK.PRO.effort=high",
                "studyguide.llm.profiles.OCR.FREE.max-output-tokens=123",
                "studyguide.llm.profiles.GENERATE.FREE.timeout=15s",
                "studyguide.llm.prices.gpt-6-luna.input-per-million=0.20",
                "studyguide.llm.long-context-price-factor=1.0",
            )
            .run { ctx ->
                val props = ctx.getBean(LlmProperties::class.java)
                val profiles = ModelProfiles(props)
                assertEquals("gpt-override", profiles.resolve(LlmJob.GRADE, Plan.FREE).model)
                assertEquals("none", profiles.resolve(LlmJob.GRADE, Plan.FREE).effort)
                assertEquals("high", profiles.resolve(LlmJob.ASK, Plan.PRO).effort)
                assertEquals(LlmDefaults.TERRA, profiles.resolve(LlmJob.ASK, Plan.PRO).model)
                assertEquals(123, profiles.resolve(LlmJob.OCR, Plan.FREE).maxOutputTokens)
                assertEquals(Duration.ofSeconds(15), profiles.resolve(LlmJob.GENERATE, Plan.FREE).timeout)
                assertEquals(LlmDefaults.EMBEDDING, profiles.resolve(LlmJob.EMBED, Plan.FREE).model)
                assertEquals(0, BigDecimal("0.20").compareTo(props.prices.getValue("gpt-6-luna").inputPerMillion))
                assertEquals(0, BigDecimal.ONE.compareTo(props.longContextPriceFactor))
            }
    }

    private fun chat(job: LlmJob, plan: Plan): Pair<String, String?> {
        val profile = profiles.resolve(job, plan)
        return profile.model to profile.effort
    }

    @EnableConfigurationProperties(LlmProperties::class)
    class EnableLlmProps
}
