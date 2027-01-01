package dev.havlicek.studyguide.privacy

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.logging.LoggingInitializationContext
import org.springframework.boot.logging.LoggingSystem
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.Environment
import org.springframework.core.env.StandardEnvironment
import org.springframework.test.context.ActiveProfiles
import org.junit.jupiter.api.extension.ExtendWith
import tools.jackson.databind.json.JsonMapper
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Boots the application the way `bootRun` does, with `LOG_FORMAT=json` as an environment property,
 * and requires a real ECS console line. Calling the post-processor by hand is not enough: Boot 4 only
 * loads it from `META-INF/spring.factories`.
 */
@SpringBootTest(properties = ["spring.ai.openai.api-key=test-placeholder", "LOG_FORMAT=json"])
@ActiveProfiles("test")
@ExtendWith(OutputCaptureExtension::class)
@Timeout(45, unit = TimeUnit.SECONDS)
class JsonLogFormatTest(
    @Autowired private val environment: Environment,
) {
    @Test
    fun `LOG_FORMAT json prints an ecs console line`(output: CapturedOutput) {
        assertEquals("ecs", environment.getProperty("logging.structured.format.console"))
        // The first context in this JVM initializes logback and later contexts leave that encoder in place.
        // A fresh bootRun process is that first context. Rebuild the encoder from this environment so the
        // assertion still holds when another test booted earlier.
        val system = LoggingSystem.get(javaClass.classLoader)
        system.cleanUp()
        system.initialize(LoggingInitializationContext(environment as ConfigurableEnvironment), null, null)
        val probe = "json-log-probe-${System.nanoTime()}"
        LoggerFactory.getLogger(JsonLogFormatTest::class.java).info(probe)
        val line = (output.out + output.err).lineSequence()
            .firstOrNull { it.contains(probe) && it.trimStart().startsWith("{") }
        assertNotNull(line, "expected a JSON console line containing $probe, got: ${output.out.take(500)}")
        val node = JsonMapper.builder().build().readTree(line)
        assertEquals(probe, node.path("message").asString())
        assertTrue(node.has("@timestamp"), line)
        assertTrue(node.has("ecs.version") || node.path("ecs").path("version").isString, line)
    }

    companion object {
        @JvmStatic
        @AfterAll
        fun restorePlainConsole() {
            System.clearProperty("CONSOLE_LOG_STRUCTURED_FORMAT")
            val system = LoggingSystem.get(JsonLogFormatTest::class.java.classLoader)
            system.cleanUp()
            system.initialize(LoggingInitializationContext(StandardEnvironment()), null, null)
        }
    }
}
