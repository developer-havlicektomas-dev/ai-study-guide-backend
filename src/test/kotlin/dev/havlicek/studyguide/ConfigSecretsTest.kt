package dev.havlicek.studyguide

import org.junit.jupiter.api.Test
import java.io.File
import kotlin.math.ln
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Guard for the public repo: fails the build if any application*.yml/yaml/properties contains something that looks
 * like a key or a hard-coded secret. Secrets may only come from `${ENV}` placeholders without a default.
 * gitleaks (secretScan, pre-commit hook, CI) is the second line of defence.
 */
class ConfigSecretsTest {

    @Test
    fun `no application config file contains a secret`() {
        val files = listOf("src/main/resources", "src/test/resources")
            .map(::File).filter(File::isDirectory)
            .flatMap { dir -> dir.walkTopDown().filter { it.isFile && it.name.matches(CONFIG_FILE) }.toList() }
        assertTrue(files.any { it.name == "application.yml" }, "application.yml not found (run from the project dir)")
        val findings = files.flatMap { f -> SecretDetector.scan(f.readText()).map { "${f.path}:$it" } }
        if (findings.isNotEmpty()) fail("Possible secrets in config (use \${ENV} placeholders):\n" + findings.joinToString("\n"))
    }

    @Test
    fun `the detector catches typical leaks`() {
        // built at runtime so this test file itself contains no key-shaped literal
        val fakeOpenAi = "sk-" + "proj-" + "Ab3dE5gH7jK9mN1pQ3sT5vW7yZ9bC2eF4hJ6kL8"
        val fakeGithub = "gh" + "p_" + "aB3dE5gH7jK9mN1pQ3sT5vW7yZ9bC2eF4hJ6"
        val samples = listOf(
            "spring.ai.openai.api-key: $fakeOpenAi",
            "    api-key: \${OPENAI_API_KEY:$fakeOpenAi}",
            "token: $fakeGithub",
            "    password: hunter2",
            "  webhook-auth: \${REVENUECAT_WEBHOOK_AUTH:abc}",
            "-----BEGIN " + "PRIVATE KEY-----",
            "  some-value: Zx81Lk0PqA7sYvB2nW4eR6tU9iO3pM5jH1gF",
        )
        samples.forEach { assertEquals(1, SecretDetector.scan(it).size, "not detected: $it") }
    }

    @Test
    fun `placeholders and plain config are fine`() {
        val ok = """
            spring:
              datasource:
                url: ${'$'}{DB_URL:jdbc:postgresql://localhost:5432/ai_study_guide}
                password: ${'$'}{DB_PASSWORD:}
              ai.openai.api-key: ${'$'}{OPENAI_API_KEY}
            # a comment mentioning password: whatever
            studyguide.dev.api-key: ${'$'}{DEV_API_KEY:}
            management.endpoints.web.exposure.include: health
        """.trimIndent()
        assertEquals(emptyList(), SecretDetector.scan(ok))
    }

    companion object {
        private val CONFIG_FILE = Regex("""application.*\.(ya?ml|properties)""")
    }
}

object SecretDetector {
    private val KNOWN = listOf(
        Regex("""sk-[A-Za-z0-9_-]{16,}"""),                      // OpenAI
        Regex("""\b(ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{30,}"""),   // GitHub tokens
        Regex("""github_pat_[A-Za-z0-9_]{20,}"""),
        Regex("""\bAKIA[0-9A-Z]{16}\b"""),                        // AWS
        Regex("""\bAIza[0-9A-Za-z_-]{30,}"""),                    // Google API key
        Regex("""\bxox[abposr]-[A-Za-z0-9-]{10,}"""),             // Slack
        Regex("""\b(sk|rk)_(live|test)_[A-Za-z0-9]{16,}"""),      // Stripe-style / RevenueCat secret keys
        Regex("""\beyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}"""), // JWT
        Regex("""-----BEGIN [A-Z ]*PRIVATE KEY-----"""),
    )
    private val SENSITIVE_NAME = Regex("""(password|passwd|secret|token|api[-_]?key|credential|private[-_]?key|auth)""", RegexOption.IGNORE_CASE)
    private val KEY_VALUE = Regex("""^\s*([A-Za-z0-9_.\-\[\]]+)\s*[:=]\s*(.*?)\s*$""")
    private val PLACEHOLDER_NO_DEFAULT = Regex("""^["']?\$\{[A-Z0-9_]+:?}["']?$""")
    private val LONG_TOKEN = Regex("""[A-Za-z0-9+/_=-]{32,}""")

    /** Returns "line: reason" for every suspicious line. */
    fun scan(text: String): List<String> = text.lines().mapIndexedNotNull { i, raw ->
        val line = raw.substringBefore(" #").takeUnless { raw.trimStart().startsWith("#") } ?: return@mapIndexedNotNull null
        val reason = when {
            KNOWN.any { it.containsMatchIn(line) } -> "known key format"
            else -> KEY_VALUE.find(line)?.let { m ->
                val (name, value) = m.destructured
                when {
                    SENSITIVE_NAME.containsMatchIn(name.substringAfterLast('.')) && value.isNotEmpty() && !PLACEHOLDER_NO_DEFAULT.matches(value) ->
                        "'$name' must be an \${ENV} placeholder without a default"
                    LONG_TOKEN.findAll(value).any { entropy(it.value) > 4.0 } -> "high-entropy value"
                    else -> null
                }
            }
        }
        reason?.let { "${i + 1}: $it" }
    }

    private fun entropy(s: String): Double {
        val counts = s.groupingBy { it }.eachCount().values
        return -counts.sumOf { c -> val p = c.toDouble() / s.length; p * ln(p) / ln(2.0) }
    }
}
