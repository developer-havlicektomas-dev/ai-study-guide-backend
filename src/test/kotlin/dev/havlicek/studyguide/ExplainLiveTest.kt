package dev.havlicek.studyguide

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import dev.havlicek.studyguide.auth.AppUserRepository
import dev.havlicek.studyguide.llm.CostCalculator
import dev.havlicek.studyguide.llm.DevBudgetGuardExtension
import dev.havlicek.studyguide.llm.LlmDefaults
import dev.havlicek.studyguide.llm.LlmGateway
import dev.havlicek.studyguide.llm.LlmGuard
import dev.havlicek.studyguide.llm.LlmJob
import dev.havlicek.studyguide.llm.LlmRequest
import dev.havlicek.studyguide.llm.ModelProfiles
import dev.havlicek.studyguide.llm.Plan
import dev.havlicek.studyguide.llm.assumeDevBudgetOpen
import dev.havlicek.studyguide.study.ExplainProblem
import dev.havlicek.studyguide.study.ExplainSession
import dev.havlicek.studyguide.study.ExplainSink
import dev.havlicek.studyguide.study.ExplainUsage
import dev.havlicek.studyguide.study.StudyLanguage
import dev.havlicek.studyguide.study.StudyPrompts
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.extension.ExtendWith
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.ActiveProfiles
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * One tiny streamed explanation on luna. Excluded from `./gradlew build`.
 * Run with `./gradlew liveTest` when OPENAI_API_KEY is set.
 * Max output tokens are capped so the call stays short; the assertion that matters is TTFT.
 */
@Tag("live")
@EnabledIfEnvironmentVariable(named = "OPENAI_API_KEY", matches = ".+")
@SpringBootTest(
    properties = [
        "studyguide.llm.profiles.EXPLAIN.FREE.model=gpt-6-luna",
        "studyguide.llm.profiles.EXPLAIN.FREE.effort=none",
        "studyguide.llm.profiles.EXPLAIN.FREE.max-output-tokens=128",
        "studyguide.llm.profiles.EXPLAIN.FREE.timeout=60s",
    ],
)
@ActiveProfiles("test")
@ExtendWith(DevBudgetGuardExtension::class)
class ExplainLiveTest(
    @Autowired private val gateway: LlmGateway,
    @Autowired private val profiles: ModelProfiles,
    @Autowired private val costs: CostCalculator,
    @Autowired private val guard: LlmGuard,
    @Autowired private val users: AppUserRepository,
    @Autowired private val jdbc: JdbcClient,
) {
    @BeforeEach
    fun skipWhenDevBudgetClosed() = assumeDevBudgetOpen(guard)

    @Test
    @Timeout(2, unit = TimeUnit.MINUTES)
    fun `streamed explanation on luna logs a ttft under two seconds`() {
        val userId = users.upsertByFirebaseUid("live-explain-" + UUID.randomUUID(), null)
        val logger = LoggerFactory.getLogger(ExplainSession::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().also { it.start(); logger.addAppender(it) }
        try {
            val language = StudyLanguage.languageName("en")
            val profile = profiles.resolve(LlmJob.EXPLAIN, Plan.FREE)
            assertEquals(LlmDefaults.LUNA, profile.model)
            assertEquals(128, profile.maxOutputTokens)
            val sink = LiveSink()
            val session = ExplainSession(
                gateway.stream(
                    LlmRequest(
                        userId = userId,
                        plan = Plan.FREE,
                        job = LlmJob.EXPLAIN,
                        userText = StudyPrompts.explain("Photosynthesis", language, NOTE),
                        systemText = StudyPrompts.explainSystem(language),
                    ),
                ),
                profile,
                costs,
                UUID.randomUUID(),
                userId,
                sink,
            )
            session.start()
            assertTrue(sink.finished.await(90, TimeUnit.SECONDS), "stream did not finish")
            val failure = sink.problem.get()
            assertTrue(failure == null, failure?.code ?: "")
            val usage = sink.usage.get() ?: error("missing usage")
            val text = sink.text.toString()
            assertTrue(text.isNotBlank())
            assertEquals(LlmDefaults.LUNA, usage.model)
            assertTrue(usage.ttftMs >= 0)
            assertTrue(usage.ttftMs < 2_000, "ttftMs=${usage.ttftMs}")
            assertTrue(usage.inputTokens > 0)
            assertTrue(usage.outputTokens > 0)
            val logged = appender.list.joinToString("\n") { it.formattedMessage }
            assertTrue(logged.contains("ttftMs="))
            assertTrue(!logged.contains("chloroplasts"))
            val rows = jdbc.sql(
                """
                SELECT operation, model FROM llm_usage WHERE user_id = :id
                """.trimIndent(),
            ).param("id", userId).query { rs, _ -> rs.getString("operation") to rs.getString("model") }.list()
            assertEquals(listOf("EXPLAIN" to LlmDefaults.LUNA), rows)
        } finally {
            logger.detachAppender(appender)
            jdbc.sql("DELETE FROM app_user WHERE id = :id").param("id", userId).update()
        }
    }

    private class LiveSink : ExplainSink {
        val text = StringBuilder()
        val usage = AtomicReference<ExplainUsage?>(null)
        val problem = AtomicReference<ExplainProblem?>(null)
        val finished = CountDownLatch(1)

        override fun delta(text: String) {
            this.text.append(text)
        }

        override fun done(body: Any) {
            this.usage.set(body as ExplainUsage)
            finished.countDown()
        }

        override fun failure(problem: ExplainProblem) {
            this.problem.set(problem)
            finished.countDown()
        }

        override fun onClientGone(action: () -> Unit) = Unit
    }

    companion object {
        val NOTE: String = """
            Photosynthesis happens in chloroplasts.
            Chlorophyll captures light for the plant.
            The Calvin cycle builds sugar.
        """.trimIndent()
    }
}
