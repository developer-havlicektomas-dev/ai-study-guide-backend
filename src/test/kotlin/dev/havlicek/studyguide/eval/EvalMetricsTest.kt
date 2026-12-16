package dev.havlicek.studyguide.eval

import dev.havlicek.studyguide.grading.Verdict
import dev.havlicek.studyguide.grading.Verdicts
import dev.havlicek.studyguide.llm.LlmDefaults
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EvalMetricsTest {
    @Test
    fun `CER and WER keep diacritics, collapse whitespace, and define the empty cases`() {
        assertEquals(0.0, TextMetrics.cer("  a \n b  ", "a b"))
        assertEquals(0.0, TextMetrics.wer("a   b", "a b"))
        assertEquals(0.0, TextMetrics.cer("", " \n\t "))
        assertEquals(0.0, TextMetrics.wer("", ""))
        assertEquals(1.0, TextMetrics.cer("", "a"))
        assertEquals(1.0, TextMetrics.wer("a", ""))
        assertTrue(TextMetrics.cer("řeč", "rec") > 0.0)
        assertTrue(TextMetrics.wer("žlutý kůň", "zluty kun") > 0.0)
        assertEquals(0.0, TextMetrics.cer("a\u0301", "\u00e1"))
        assertEquals(0.0, TextMetrics.cer("Příliš", "Příliš"))
        assertEquals(3.0 / 7.0, TextMetrics.cer("sitting", "kitten"))
        assertFalse(TextMetrics.containsFact("Fotosynteza probiha v chloroplastu.", "fotosyntéza"))
        assertTrue(TextMetrics.containsFact("Fotosyntéza  probíhá\nv chloroplastu.", "fotosyntéza probíhá"))
    }

    @Test
    fun `verdicts use the app thresholds`() {
        val correctAt = BigDecimal("0.8")
        val partialAt = BigDecimal("0.4")
        assertEquals(Verdict.INCORRECT, Verdicts.of(BigDecimal("0.0000"), correctAt, partialAt))
        assertEquals(Verdict.INCORRECT, Verdicts.of(BigDecimal("0.3999"), correctAt, partialAt))
        assertEquals(Verdict.PARTIALLY_CORRECT, Verdicts.of(BigDecimal("0.4000"), correctAt, partialAt))
        assertEquals(Verdict.PARTIALLY_CORRECT, Verdicts.of(BigDecimal("0.7999"), correctAt, partialAt))
        assertEquals(Verdict.CORRECT, Verdicts.of(BigDecimal("0.8000"), correctAt, partialAt))
        assertEquals(Verdict.CORRECT, Verdicts.of(BigDecimal.ONE, correctAt, partialAt))
    }

    @Test
    fun `a quote the locator cannot find does not count and a short quote is a miss`() {
        val note = "Photosynthesis happens in the chloroplast of the leaf."
        val hit = GroundingRate.of(listOf("happens in the chloroplast"), dropped = 1, reference = note)
        assertEquals(0.5, hit)
        assertEquals(0.0, GroundingRate.of(listOf("not in the note at all"), dropped = 0, reference = note))
        assertNull(GroundingRate.of(emptyList(), dropped = 0, reference = note))
    }

    @Test
    fun `FREE moves off luna only past the gap and PRO moves only when luna is cheaper inside it`() {
        val worse = rows(lunaCer = 0.20, terraCer = 0.10, lunaCost = "0.01", terraCost = "0.05")
        val ocrWorse = RoutingAdvice.recommend(worse).first { it.job == EvalJob.OCR }
        assertEquals(LlmDefaults.TERRA, ocrWorse.freeModel)
        assertEquals(LlmDefaults.TERRA, ocrWorse.proModel)

        val close = rows(lunaCer = 0.11, terraCer = 0.10, lunaCost = "0.01", terraCost = "0.05")
        val ocrClose = RoutingAdvice.recommend(close).first { it.job == EvalJob.OCR }
        assertEquals(LlmDefaults.LUNA, ocrClose.freeModel)
        assertEquals(LlmDefaults.LUNA, ocrClose.proModel)

        val pricey = rows(lunaCer = 0.11, terraCer = 0.10, lunaCost = "0.08", terraCost = "0.05")
        val ocrPricey = RoutingAdvice.recommend(pricey).first { it.job == EvalJob.OCR }
        assertEquals(LlmDefaults.LUNA, ocrPricey.freeModel)
        assertEquals(LlmDefaults.TERRA, ocrPricey.proModel)
    }

    @Test
    fun `the spend cap stops on the call that would pass it and still writes the report`(@TempDir dir: Path) {
        val cap = SpendCap(BigDecimal("0.10"))
        val played = cap.play(
            listOf(
                BudgetCall("answer", BigDecimal("0.06"), BigDecimal("0.06")),
                BudgetCall("judge", BigDecimal("0.03"), BigDecimal("0.03"), judge = true),
                BudgetCall("later", BigDecimal("0.02"), BigDecimal("0.02")),
            ),
        )
        assertEquals(EvalStatus.OK, played[0].status)
        assertEquals(EvalStatus.OK, played[1].status)
        assertTrue(played[1].judge)
        assertEquals(EvalStatus.SKIPPED_BUDGET, played[2].status)
        assertEquals(BigDecimal("0.090000"), cap.spent)
        assertTrue(cap.stopped)
        assertEquals(0, cap.play(listOf(BudgetCall("after", BigDecimal("0.01"), BigDecimal("0.01")))).first().costUsd.compareTo(BigDecimal.ZERO))

        val exact = SpendCap(BigDecimal("0.10"))
        val landed = exact.play(
            listOf(
                BudgetCall("a", BigDecimal("0.05"), BigDecimal("0.05")),
                BudgetCall("b", BigDecimal("0.05"), BigDecimal("0.05")),
                BudgetCall("c", BigDecimal("0.01"), BigDecimal("0.01")),
            ),
        )
        assertEquals(listOf(EvalStatus.OK, EvalStatus.OK, EvalStatus.SKIPPED_BUDGET), landed.map { it.status })
        assertEquals(BigDecimal("0.100000"), exact.spent)

        val sentinel = "SENTINEL_NOTE_TEXT_xyz"
        val run = EvalRun(
            startedAt = "2026-12-16T00:00:00Z",
            gitSha = "abc123",
            models = listOf(LlmDefaults.LUNA, LlmDefaults.TERRA),
            judgeModel = LlmDefaults.TERRA,
            capUsd = cap.capUsd,
            spentUsd = cap.spent,
            stopped = true,
            jobs = listOf(EvalJob.OCR),
            cases = listOf(
                CaseRow(
                    caseId = "case-1",
                    language = "cs",
                    kind = "pasted",
                    model = LlmDefaults.LUNA,
                    status = EvalStatus.OK,
                    jobs = listOf(
                        JobRow(
                            job = EvalJob.OCR,
                            status = EvalStatus.OK,
                            cer = 0.25,
                            wer = 0.5,
                            costUsd = BigDecimal("0.060000"),
                            judgeCostUsd = BigDecimal("0.030000"),
                            error = sentinel,
                            snippet = sentinel,
                        ),
                    ),
                    error = sentinel,
                ),
                CaseRow(
                    caseId = "case-2",
                    language = "en",
                    kind = "handwritten",
                    model = LlmDefaults.LUNA,
                    status = EvalStatus.SKIPPED_BUDGET,
                    jobs = listOf(JobRow(EvalJob.OCR, EvalStatus.SKIPPED_BUDGET, snippet = sentinel)),
                ),
            ),
            routing = RoutingAdvice.recommend(emptyList()),
        )
        EvalReports.write(run, dir)
        val detailed = Files.readString(dir.resolve("report.md"))
        val summaryMd = Files.readString(dir.resolve("summary.md"))
        val summaryJson = Files.readString(dir.resolve("summary.json"))
        val html = Files.readString(dir.resolve("report.html"))
        assertTrue(detailed.contains("stopped at \$0.090000 of \$0.100000 cap"))
        assertTrue(detailed.contains("SKIPPED_BUDGET"))
        assertTrue(detailed.contains(sentinel))
        assertTrue(html.contains("SKIPPED_BUDGET"))
        assertFalse(html.contains("<script"))
        assertFalse(summaryMd.contains(sentinel), summaryMd)
        assertFalse(summaryJson.contains(sentinel), summaryJson)
        assertTrue(summaryMd.contains("case-1"))
        assertTrue(summaryMd.contains("cs"))
        assertTrue(summaryMd.contains("pasted"))
        assertTrue(summaryJson.contains("\"cer\":0.250000"))
        assertTrue(summaryJson.contains("SKIPPED_BUDGET"))
    }

    private fun rows(lunaCer: Double, terraCer: Double, lunaCost: String, terraCost: String): List<CaseRow> = listOf(
        CaseRow(
            "c",
            "en",
            "printed",
            LlmDefaults.LUNA,
            EvalStatus.OK,
            listOf(JobRow(EvalJob.OCR, EvalStatus.OK, cer = lunaCer, costUsd = BigDecimal(lunaCost))),
        ),
        CaseRow(
            "c",
            "en",
            "printed",
            LlmDefaults.TERRA,
            EvalStatus.OK,
            listOf(JobRow(EvalJob.OCR, EvalStatus.OK, cer = terraCer, costUsd = BigDecimal(terraCost))),
        ),
    )
}
