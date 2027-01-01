package dev.havlicek.studyguide

import dev.havlicek.studyguide.llm.DevBudgetGuardExtension
import dev.havlicek.studyguide.llm.LlmDefaults
import dev.havlicek.studyguide.llm.LlmGuard
import dev.havlicek.studyguide.llm.Plan
import dev.havlicek.studyguide.llm.assumeDevBudgetOpen
import dev.havlicek.studyguide.study.PageSource
import dev.havlicek.studyguide.study.StudyGenerationRequest
import dev.havlicek.studyguide.study.StudyGenerator
import dev.havlicek.studyguide.study.StudyKind
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.ActiveProfiles
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * One short Czech biology note through GENERATE on luna (FREE) and terra (PRO).
 * Excluded from `./gradlew build`. Run with `./gradlew liveTest` when OPENAI_API_KEY is set.
 */
@Tag("live")
@EnabledIfEnvironmentVariable(named = "OPENAI_API_KEY", matches = ".+")
@SpringBootTest
@ActiveProfiles("test")
@ExtendWith(DevBudgetGuardExtension::class)
class StudyGenerationLiveTest(
    @Autowired private val generator: StudyGenerator,
    @Autowired private val guard: LlmGuard,
    @Autowired private val users: dev.havlicek.studyguide.auth.AppUserRepository,
) {
    @BeforeEach
    fun skipWhenDevBudgetClosed() = assumeDevBudgetOpen(guard)

    @Test
    @Timeout(3, unit = TimeUnit.MINUTES)
    fun `five czech questions are grounded on luna`() = assertGrounded(Plan.FREE, LlmDefaults.LUNA)

    @Test
    @Timeout(3, unit = TimeUnit.MINUTES)
    fun `five czech questions are grounded on terra`() = assertGrounded(Plan.PRO, LlmDefaults.TERRA)

    private fun assertGrounded(plan: Plan, model: String) {
        val userId = users.upsertByFirebaseUid("live-study-$plan-" + UUID.randomUUID(), null)
        val result = generator.generate(
            StudyGenerationRequest(
                studySetId = UUID.randomUUID(),
                userId = userId,
                plan = plan,
                jobId = null,
                pages = listOf(PageSource(UUID.randomUUID(), 1, 1, NOTE, "Fotosyntéza")),
                kinds = setOf(StudyKind.EXPLANATION, StudyKind.QUIZ),
                quizSize = 5,
                difficulty = "MEDIUM",
                language = "cs",
            ),
        )
        assertEquals(model, result.model)
        assertEquals("low", result.effort)
        assertEquals("grounded", result.answerType)
        assertEquals(5, result.quiz.size)
        assertTrue(result.explanation != null && result.explanation.text.isNotBlank())
        val citations = result.quiz.map { it.citation } + result.explanation!!.keyConcepts.map { it.citation }
        assertTrue(citations.isNotEmpty())
        citations.forEach { citation ->
            assertEquals(NOTE.substring(citation.start, citation.end), citation.quote)
            assertTrue(NOTE.contains(citation.quote))
        }
    }

    companion object {
        val NOTE: String = """
            Fotosyntéza probíhá v chloroplastech zelených rostlin.
            Chloroplasty obsahují zelené barvivo chlorofyl, které zachytává světlo.
            Světelná fáze vyrábí ATP a NADPH z energie světla.
            Temnostní fáze v Calvinově cyklu skládá z oxidu uhličitého cukr.
            Kyslík se uvolňuje při rozkladu vody ve světelné fázi.
            Bez chlorofylu rostlina nedokáže zachytit světlo pro fotosyntézu.
        """.trimIndent()
    }
}
