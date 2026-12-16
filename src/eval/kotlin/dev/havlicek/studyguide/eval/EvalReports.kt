package dev.havlicek.studyguide.eval

import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale

/**
 * Writes `report.md`, `report.html`, `summary.md` and `summary.json`.
 * The summary files are numbers, ids, language and kind only. Snippets and error text stay in the
 * detailed report, which lives under `build/` and is not committed.
 */
object EvalReports {
    fun write(run: EvalRun, directory: Path) {
        Files.createDirectories(directory)
        val aggregates = Aggregates.table(run.cases, run.models, run.jobs)
        Files.writeString(directory.resolve("report.md"), markdown(run, aggregates, detailed = true))
        Files.writeString(directory.resolve("report.html"), html(run, aggregates))
        Files.writeString(directory.resolve("summary.md"), markdown(run, aggregates, detailed = false))
        Files.writeString(directory.resolve("summary.json"), summaryJson(run, aggregates))
    }

    fun markdown(run: EvalRun, aggregates: List<JobAggregate>, detailed: Boolean): String = buildString {
        appendLine("# Eval run")
        appendLine()
        if (run.stopped) {
            appendLine("> stopped at \$${run.spentUsd.money()} of \$${run.capUsd.money()} cap. Remaining work is SKIPPED_BUDGET.")
            appendLine()
        }
        appendLine("| | |")
        appendLine("| --- | --- |")
        appendLine("| Date | ${run.startedAt} |")
        appendLine("| Git | ${run.gitSha} |")
        appendLine("| Models | ${run.models.joinToString(", ")} |")
        appendLine("| Judge | ${run.judgeModel} |")
        appendLine("| Cap | \$${run.capUsd.money()} |")
        appendLine("| Spent | \$${run.spentUsd.money()} |")
        appendLine("| Cases | ${run.cases.map { it.caseId }.distinct().joinToString(", ").ifEmpty { "–" }} |")
        appendLine()
        appendLine("## Model × job")
        appendLine()
        appendLine("Metric columns use paired cases only: a case counts when every model has an OK row for that job. **N all** and **Cost all** count every finished row, including a case another model did not finish.")
        appendLine()
        appendLine("| Model | Job | N paired | N all | CER | WER | mustCover | Grounding | Judge | Grade \\|diff\\| | Verdict | Ask grounded | Ask language | Ask supported | p50 ms | p95 ms | Tokens in | Tokens out | Cost (paired) | Cost all | Judge cost | Cost/case |")
        appendLine("| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |")
        for (row in aggregates) {
            appendLine(
                "| ${row.model} | ${row.job.name.lowercase()} | ${row.n} | ${row.nAll} | ${pct(row.cer)} | ${pct(row.wer)} | ${pct(row.mustCover)} | ${pct(row.grounding)} | ${num(row.judgeMean)} | ${num(row.gradeAbsDiff)} | ${pct(row.verdictMatch)} | ${pct(row.askGrounded)} | ${pct(row.askLanguageOk)} | ${pct(row.askSupported)} | ${row.latencyP50 ?: "–"} | ${row.latencyP95 ?: "–"} | ${row.inputTokens} | ${row.outputTokens} | ${row.costUsd.money()} | ${row.costAll.money()} | ${row.judgeCostUsd.money()} | ${row.costPerCase?.money() ?: "–"} |",
            )
        }
        appendLine()
        appendLine("## Cases")
        appendLine()
        if (detailed) {
            appendLine("| Case | Language | Kind | Model | Job | Status | CER | mustCover | Grounding | Judge | Grade \\|diff\\| | Verdict | Ask grounded | Ask language | Ask supported | Cost | Judge cost | Error | Snippet |")
            appendLine("| --- | --- | --- | --- | --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- | --- |")
        } else {
            appendLine("| Case | Language | Kind | Model | Job | Status | CER | WER | mustCover | Grounding | Judge | Grade \\|diff\\| | Verdict | Ask grounded | Ask language | Ask supported | p50 | p95 | Tokens in | Tokens out | Cost | Judge cost |")
            appendLine("| --- | --- | --- | --- | --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |")
        }
        for (case in run.cases) {
            if (case.jobs.isEmpty()) {
                appendLine(caseLine(case, null, detailed))
            } else {
                for (job in case.jobs) appendLine(caseLine(case, job, detailed))
            }
        }
        appendLine()
        val grades = gradeLines(run)
        if (grades.isNotEmpty()) {
            appendLine("## Grading")
            appendLine()
            appendLine("| Case | Model | Index | Expected score | Score | Expected verdict | Verdict |")
            appendLine("| --- | --- | ---: | ---: | ---: | --- | --- |")
            grades.forEach { appendLine(it) }
            appendLine()
        }
        appendLine("## Routing (advisory)")
        appendLine()
        appendLine("Comparison uses paired cases only (N paired): a case counts when every model has an OK row for that job. FREE stays on gpt-6-luna unless luna is worse by more than 2 pp CER, 10 pp mustCover or grounding, 0.5 judge points, or 0.15 grading |diff|. PRO stays on gpt-6.1-terra unless luna is inside that tolerance and cheaper per paired case (answer cost, not judge cost). This does not change the app.")
        appendLine()
        appendLine("| Job | FREE | PRO | N paired | Why |")
        appendLine("| --- | --- | --- | ---: | --- |")
        for (row in run.routing) {
            appendLine("| ${row.job.name.lowercase()} | ${row.freeModel} | ${row.proModel} | ${row.pairedN} | ${escapeCell(row.reason)} |")
        }
        appendLine()
    }

    private fun gradeLines(run: EvalRun): List<String> = buildList {
        for (case in run.cases) {
            val job = case.jobs.find { it.job == EvalJob.GRADE } ?: continue
            for (answer in job.grades) {
                add(
                    "| ${escapeCell(case.caseId)} | ${case.model ?: "–"} | ${answer.index} | ${answer.expectedScore?.points() ?: "–"} | ${answer.score?.points() ?: "–"} | ${answer.expectedVerdict ?: "–"} | ${answer.verdict ?: "–"} |",
                )
            }
        }
    }

    fun summaryJson(run: EvalRun, aggregates: List<JobAggregate>): String {
        val cases = run.cases.map { case ->
            jsonObject(
                listOf(
                    "id" to jsonString(case.caseId),
                    "language" to jsonStringOrNull(case.language),
                    "kind" to jsonStringOrNull(case.kind),
                    "model" to jsonStringOrNull(case.model),
                    "status" to jsonString(case.status.name),
                    "jobs" to jsonArray(case.jobs.map { job -> jobJson(job) }),
                ),
            )
        }
        val jobs = aggregates.map { row ->
            jsonObject(
                listOf(
                    "model" to jsonString(row.model),
                    "job" to jsonString(row.job.name),
                    "nPaired" to row.n.toString(),
                    "nAll" to row.nAll.toString(),
                    "cer" to jsonDouble(row.cer),
                    "wer" to jsonDouble(row.wer),
                    "mustCover" to jsonDouble(row.mustCover),
                    "grounding" to jsonDouble(row.grounding),
                    "judgeMean" to jsonDouble(row.judgeMean),
                    "judgeCorrect" to jsonDouble(row.judgeCorrect),
                    "judgeUnambiguous" to jsonDouble(row.judgeUnambiguous),
                    "judgeGrounded" to jsonDouble(row.judgeGrounded),
                    "judgeDistractors" to jsonDouble(row.judgeDistractors),
                    "judgeLanguage" to jsonDouble(row.judgeLanguage),
                    "gradeAbsDiff" to jsonDouble(row.gradeAbsDiff),
                    "verdictMatch" to jsonDouble(row.verdictMatch),
                    "askGrounded" to jsonDouble(row.askGrounded),
                    "askLanguageOk" to jsonDouble(row.askLanguageOk),
                    "askSupported" to jsonDouble(row.askSupported),
                    "latencyP50" to (row.latencyP50?.toString() ?: "null"),
                    "latencyP95" to (row.latencyP95?.toString() ?: "null"),
                    "inputTokens" to row.inputTokens.toString(),
                    "outputTokens" to row.outputTokens.toString(),
                    "costUsd" to row.costUsd.money(),
                    "costAll" to row.costAll.money(),
                    "judgeCostUsd" to row.judgeCostUsd.money(),
                    "costPerCase" to (row.costPerCase?.money() ?: "null"),
                ),
            )
        }
        val routing = run.routing.map { row ->
            jsonObject(
                listOf(
                    "job" to jsonString(row.job.name),
                    "freeModel" to jsonString(row.freeModel),
                    "proModel" to jsonString(row.proModel),
                    "pairedN" to row.pairedN.toString(),
                ),
            )
        }
        return jsonObject(
            listOf(
                "startedAt" to jsonString(run.startedAt),
                "gitSha" to jsonString(run.gitSha),
                "stopped" to run.stopped.toString(),
                "spentUsd" to run.spentUsd.money(),
                "capUsd" to run.capUsd.money(),
                "models" to jsonArray(run.models.map { jsonString(it) }),
                "judgeModel" to jsonString(run.judgeModel),
                "cases" to jsonArray(cases),
                "jobs" to jsonArray(jobs),
                "routing" to jsonArray(routing),
            ),
        )
    }

    private fun jobJson(job: JobRow): String = jsonObject(
        listOf(
            "job" to jsonString(job.job.name),
            "status" to jsonString(job.status.name),
            "cer" to jsonDouble(job.cer),
            "wer" to jsonDouble(job.wer),
            "mustCover" to jsonDouble(job.mustCover),
            "mustCoverMethod" to jsonStringOrNull(job.mustCoverMethod),
            "grounding" to jsonDouble(job.grounding),
            "judgeMean" to jsonDouble(job.judgeMean),
            "judgeCorrect" to jsonDouble(job.judgeCorrect),
            "judgeUnambiguous" to jsonDouble(job.judgeUnambiguous),
            "judgeGrounded" to jsonDouble(job.judgeGrounded),
            "judgeDistractors" to jsonDouble(job.judgeDistractors),
            "judgeLanguage" to jsonDouble(job.judgeLanguage),
            "gradeAbsDiff" to jsonDouble(job.gradeAbsDiff),
            "verdictMatch" to jsonDouble(job.verdictMatch),
            "grades" to jsonArray(job.grades.map { grade ->
                jsonObject(
                    listOf(
                        "index" to grade.index.toString(),
                        "expectedScore" to (grade.expectedScore?.points() ?: "null"),
                        "score" to (grade.score?.points() ?: "null"),
                        "expectedVerdict" to jsonStringOrNull(grade.expectedVerdict),
                        "verdict" to jsonStringOrNull(grade.verdict),
                    ),
                )
            }),
            "askGrounded" to jsonDouble(job.askGrounded),
            "askLanguageOk" to jsonDouble(job.askLanguageOk),
            "askSupported" to jsonDouble(job.askSupported),
            "latencyP50" to (TextMetrics.percentile(job.latencyMs, 0.50)?.toString() ?: "null"),
            "latencyP95" to (TextMetrics.percentile(job.latencyMs, 0.95)?.toString() ?: "null"),
            "inputTokens" to job.inputTokens.toString(),
            "outputTokens" to job.outputTokens.toString(),
            "reasoningTokens" to job.reasoningTokens.toString(),
            "costUsd" to job.costUsd.money(),
            "judgeCostUsd" to job.judgeCostUsd.money(),
        ),
    )

    private fun caseLine(case: CaseRow, job: JobRow?, detailed: Boolean): String {
        val id = escapeCell(case.caseId)
        val language = case.language ?: "–"
        val kind = case.kind ?: "–"
        val model = case.model ?: "–"
        if (job == null) {
            return if (detailed) {
                "| $id | $language | $kind | $model | – | ${case.status.name} | – | – | – | – | – | – | – | – | – | – | – | ${escapeCell(case.error)} | – |"
            } else {
                "| $id | $language | $kind | $model | – | ${case.status.name} | – | – | – | – | – | – | – | – | – | – | – | – | – | – | – | – |"
            }
        }
        val p50 = TextMetrics.percentile(job.latencyMs, 0.50)?.toString() ?: "–"
        val p95 = TextMetrics.percentile(job.latencyMs, 0.95)?.toString() ?: "–"
        return if (detailed) {
            "| $id | $language | $kind | $model | ${job.job.name.lowercase()} | ${job.status.name} | ${pct(job.cer)} | ${pct(job.mustCover)} | ${pct(job.grounding)} | ${num(job.judgeMean)} | ${num(job.gradeAbsDiff)} | ${pct(job.verdictMatch)} | ${pct(job.askGrounded)} | ${pct(job.askLanguageOk)} | ${pct(job.askSupported)} | ${job.costUsd.money()} | ${job.judgeCostUsd.money()} | ${escapeCell(job.error ?: case.error)} | ${escapeCell(job.snippet)} |"
        } else {
            "| $id | $language | $kind | $model | ${job.job.name.lowercase()} | ${job.status.name} | ${pct(job.cer)} | ${pct(job.wer)} | ${pct(job.mustCover)} | ${pct(job.grounding)} | ${num(job.judgeMean)} | ${num(job.gradeAbsDiff)} | ${pct(job.verdictMatch)} | ${pct(job.askGrounded)} | ${pct(job.askLanguageOk)} | ${pct(job.askSupported)} | $p50 | $p95 | ${job.inputTokens} | ${job.outputTokens} | ${job.costUsd.money()} | ${job.judgeCostUsd.money()} |"
        }
    }

    private fun html(run: EvalRun, aggregates: List<JobAggregate>): String = buildString {
        appendLine("<!DOCTYPE html>")
        appendLine("<html lang=\"en\"><head><meta charset=\"utf-8\"><title>Eval report</title>")
        appendLine("<style>")
        appendLine("body{font-family:Georgia,serif;margin:2rem;color:#1c1917;background:#fafaf9}")
        appendLine("table{border-collapse:collapse;width:100%;margin:1rem 0;font-size:0.9rem}")
        appendLine("th,td{border:1px solid #d6d3d1;padding:0.35rem 0.5rem;text-align:left;vertical-align:top}")
        appendLine("th{background:#e7e5e4}")
        appendLine("blockquote{background:#fef3c7;border-left:4px solid #b45309;margin:1rem 0;padding:0.75rem 1rem}")
        appendLine("</style></head><body>")
        append(markdownToHtml(markdown(run, aggregates, detailed = true)))
        appendLine("</body></html>")
    }

    private fun markdownToHtml(markdown: String): String {
        val lines = markdown.lines()
        val out = StringBuilder()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            when {
                line.startsWith("# ") -> out.append("<h1>").append(escapeHtml(line.removePrefix("# "))).append("</h1>\n")
                line.startsWith("## ") -> out.append("<h2>").append(escapeHtml(line.removePrefix("## "))).append("</h2>\n")
                line.startsWith("> ") -> out.append("<blockquote>").append(inline(line.removePrefix("> "))).append("</blockquote>\n")
                line.startsWith("|") -> {
                    val block = mutableListOf<String>()
                    while (i < lines.size && lines[i].startsWith("|")) {
                        block += lines[i]
                        i++
                    }
                    out.append(table(block))
                    continue
                }
                line.isBlank() -> out.append("\n")
                else -> out.append("<p>").append(inline(line)).append("</p>\n")
            }
            i++
        }
        return out.toString()
    }

    private fun table(lines: List<String>): String {
        val rows = lines.filterNot { it.contains("---") }.map { line ->
            line.trim('|').split("|").map { it.trim() }
        }
        if (rows.isEmpty()) return ""
        val head = rows.first()
        val body = rows.drop(1)
        return buildString {
            append("<table><thead><tr>")
            head.forEach { append("<th>").append(escapeHtml(it)).append("</th>") }
            append("</tr></thead><tbody>")
            body.forEach { row ->
                append("<tr>")
                row.forEach { append("<td>").append(escapeHtml(it)).append("</td>") }
                append("</tr>")
            }
            append("</tbody></table>\n")
        }
    }

    private fun inline(text: String): String {
        val escaped = escapeHtml(text)
        return escaped.replace(Regex("""\*\*(.+?)\*\*"""), "<strong>$1</strong>")
    }

    private fun escapeHtml(text: String): String = text
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")

    private fun escapeCell(text: String?): String = (text ?: "–").replace("|", "/").replace("\n", " ")

    private fun pct(value: Double?): String = if (value == null) "–" else String.format(Locale.US, "%.1f%%", value * 100)

    private fun num(value: Double?): String = if (value == null) "–" else String.format(Locale.US, "%.3f", value)

    private fun jsonDouble(value: Double?): String = if (value == null) "null" else String.format(Locale.US, "%.6f", value)

    private fun jsonString(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun jsonStringOrNull(value: String?): String = if (value == null) "null" else jsonString(value)

    private fun jsonObject(fields: List<Pair<String, String>>): String =
        fields.joinToString(prefix = "{", postfix = "}") { (key, value) -> "\"$key\":$value" }

    private fun jsonArray(items: List<String>): String = items.joinToString(prefix = "[", postfix = "]")
}
