package dev.havlicek.studyguide.eval

import dev.havlicek.studyguide.StudyGuideApplication
import dev.havlicek.studyguide.auth.AppUserRepository
import dev.havlicek.studyguide.grading.FreeTextGrader
import dev.havlicek.studyguide.grading.GradingProperties
import dev.havlicek.studyguide.ingestion.OcrService
import dev.havlicek.studyguide.ingestion.PdfPageRenderer
import dev.havlicek.studyguide.ingestion.PdfTextExtractor
import dev.havlicek.studyguide.intake.DocumentStore
import dev.havlicek.studyguide.intake.ImageNormalizer
import dev.havlicek.studyguide.intake.UploadProperties
import dev.havlicek.studyguide.llm.CostCalculator
import dev.havlicek.studyguide.llm.LlmDefaults
import dev.havlicek.studyguide.llm.LlmGateway
import dev.havlicek.studyguide.llm.ModelProfiles
import dev.havlicek.studyguide.retrieval.AskService
import dev.havlicek.studyguide.retrieval.EmbedDocumentHandler
import dev.havlicek.studyguide.study.StudyGenerator
import dev.havlicek.studyguide.study.StudyProperties
import org.springframework.boot.SpringApplication
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.jdbc.core.simple.JdbcClient
import java.math.BigDecimal
import java.nio.file.Path

/**
 * `./gradlew evalStudy`. Not part of `build`. Needs OPENAI_API_KEY and EVAL_SAMPLES_DIR.
 * The context is not a web server. Job workers, the billing poller and the upload sweeper stay off.
 * `studyguide.llm.environment=EVAL` books every call on the shared dev/eval budget.
 */
data class EvalConfig(
    val samplesDir: Path,
    val models: List<String>,
    val judgeModel: String,
    val capUsd: BigDecimal,
    val caseIds: List<String>?,
    val maxCases: Int?,
    val jobs: List<EvalJob>,
    val embeddings: String,
    val reportDir: Path,
) {
    companion object {
        fun fromEnv(): EvalConfig {
            val samples = env("EVAL_SAMPLES_DIR") ?: error("EVAL_SAMPLES_DIR is not set")
            val models = (env("EVAL_MODELS") ?: "${LlmDefaults.LUNA},${LlmDefaults.TERRA}")
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            if (models.isEmpty()) error("EVAL_MODELS is empty")
            val jobs = parseJobs(env("EVAL_JOBS"))
            val cap = env("EVAL_MAX_USD")?.toBigDecimalOrNull() ?: BigDecimal("0.10")
            if (cap.signum() < 0) error("EVAL_MAX_USD must be >= 0")
            val max = env("EVAL_MAX_CASES")?.toIntOrNull()
            val ids = env("EVAL_CASES")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
            return EvalConfig(
                samplesDir = Path.of(samples),
                models = models,
                judgeModel = env("EVAL_JUDGE_MODEL") ?: LlmDefaults.TERRA,
                capUsd = cap,
                caseIds = ids,
                maxCases = max,
                jobs = jobs,
                embeddings = AskEmbeddings.mode(env("EVAL_EMBEDDINGS")),
                reportDir = Path.of(env("EVAL_REPORT_DIR") ?: "build/eval-report"),
            )
        }

        private fun parseJobs(raw: String?): List<EvalJob> {
            val names = (raw ?: "ocr,generate,grade,ask").split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
            val parsed = names.map { name ->
                when (name) {
                    "ocr" -> EvalJob.OCR
                    "generate" -> EvalJob.GENERATE
                    "grade" -> EvalJob.GRADE
                    "ask" -> EvalJob.ASK
                    else -> error("EVAL_JOBS has unknown job '$name'")
                }
            }
            return EvalJob.entries.filter { it in parsed }
        }

        private fun env(name: String): String? = System.getenv(name)?.trim()?.ifEmpty { null }
    }
}

fun main() {
    val config = EvalConfig.fromEnv()
    val application = SpringApplication(StudyGuideApplication::class.java)
    val context = application.run(
        "--spring.main.web-application-type=none",
        "--spring.docker.compose.enabled=false",
        "--studyguide.llm.environment=EVAL",
        "--studyguide.jobs.worker-count=0",
        "--studyguide.uploads.sweeper-enabled=false",
        "--studyguide.revenuecat.processor-enabled=false",
        "--studyguide.ask.embeddings=${config.embeddings}",
    )
    try {
        val run = harness(context).run(config)
        EvalReports.write(run, config.reportDir)
        println("eval report: ${config.reportDir.toAbsolutePath()}")
        if (run.stopped) {
            println("stopped at \$${run.spentUsd.money()} of \$${run.capUsd.money()} cap")
        } else {
            println("spent \$${run.spentUsd.money()} of \$${run.capUsd.money()} cap")
        }
    } finally {
        SpringApplication.exit(context)
    }
}

private fun harness(context: ConfigurableApplicationContext) = EvalHarness(
    users = context.getBean(AppUserRepository::class.java),
    documents = context.getBean(DocumentStore::class.java),
    jdbc = context.getBean(JdbcClient::class.java),
    ocr = context.getBean(OcrService::class.java),
    images = context.getBean(ImageNormalizer::class.java),
    pdfs = context.getBean(PdfTextExtractor::class.java),
    renderer = context.getBean(PdfPageRenderer::class.java),
    generator = context.getBean(StudyGenerator::class.java),
    grader = context.getBean(FreeTextGrader::class.java),
    ask = context.getBean(AskService::class.java),
    embedder = context.getBean(EmbedDocumentHandler::class.java),
    gateway = context.getBean(LlmGateway::class.java),
    profiles = context.getBean(ModelProfiles::class.java),
    costs = context.getBean(CostCalculator::class.java),
    grading = context.getBean(GradingProperties::class.java),
    studyProps = context.getBean(StudyProperties::class.java),
    uploads = context.getBean(UploadProperties::class.java),
)
