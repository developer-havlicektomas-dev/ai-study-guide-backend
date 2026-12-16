package dev.havlicek.studyguide.eval

import tools.jackson.databind.JsonNode
import tools.jackson.dataformat.yaml.YAMLMapper
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.name
import kotlin.streams.asSequence

/**
 * Reads `<EVAL_SAMPLES_DIR>/<case-id>/case.yaml` plus one input.
 * Folders whose names start with `_` or `.` are skipped (`_template`).
 * A broken file or a missing input becomes an error row. Unknown YAML keys are not read.
 */
object CaseLoader {
    private val yaml = YAMLMapper.builder().build()
    private val IMAGE = Regex("""page-\d+\.(jpg|jpeg|png)""", RegexOption.IGNORE_CASE)

    fun load(root: Path): List<LoadedCase> {
        if (!Files.isDirectory(root)) return listOf(LoadedCase(id = root.name, error = "samples directory is missing"))
        return Files.list(root).use { stream ->
            stream.asSequence()
                .filter { it.isDirectory() }
                .filter { folder -> !folder.name.startsWith("_") && !folder.name.startsWith(".") }
                .map { folder -> readCase(folder) }
                .sortedBy { it.id }
                .toList()
        }
    }

    fun select(cases: List<LoadedCase>, ids: List<String>?, maxCases: Int?): List<LoadedCase> {
        val wanted = ids?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet().orEmpty()
        val filtered = if (wanted.isEmpty()) cases else cases.filter { it.id in wanted }
        if (maxCases == null) return filtered
        return filtered.take(maxCases.coerceAtLeast(0))
    }

    private fun readCase(folder: Path): LoadedCase {
        val id = folder.name
        val spec = folder.resolve("case.yaml")
        if (!Files.isRegularFile(spec)) return LoadedCase(id = id, error = "missing case.yaml")
        val node = try {
            yaml.readTree(spec.toFile())
        } catch (_: Exception) {
            return LoadedCase(id = id, error = "broken case.yaml")
        }
        if (!node.isObject) return LoadedCase(id = id, error = "case.yaml is not a map")
        return try {
            val expectedName = node.text("expectedText")
            val expected = when {
                expectedName == null -> null
                else -> {
                    val file = folder.resolve(expectedName).normalize()
                    if (!file.startsWith(folder.normalize()) || !Files.isRegularFile(file)) {
                        return LoadedCase(id = id, error = "expected text file is missing")
                    }
                    Files.readString(file)
                }
            }
            val input = when (val found = readInput(folder)) {
                is InputRead.Ok -> found.input
                InputRead.Missing -> return LoadedCase(
                    id = id,
                    language = node.text("language"),
                    kind = node.text("kind"),
                    error = "missing input",
                )
                InputRead.Multiple -> return LoadedCase(
                    id = id,
                    language = node.text("language"),
                    kind = node.text("kind"),
                    error = "more than one input",
                )
            }
            LoadedCase(
                id = id,
                language = node.text("language"),
                kind = node.text("kind"),
                subject = node.text("subject"),
                level = node.text("level"),
                notes = node.text("notes"),
                expectedText = expected,
                mustCover = node.strings("mustCover"),
                freeText = node.freeText(),
                askQuestions = node.strings("askQuestions"),
                input = input,
            )
        } catch (_: Exception) {
            LoadedCase(id = id, error = "broken case.yaml")
        }
    }

    private fun readInput(folder: Path): InputRead {
        val images = Files.list(folder).use { stream ->
            stream.asSequence()
                .filter { Files.isRegularFile(it) && IMAGE.matches(it.name) }
                .sortedBy { it.name }
                .toList()
        }
        val pdf = folder.resolve("input.pdf")
        val text = folder.resolve("input.txt")
        val hasPdf = Files.isRegularFile(pdf)
        val hasText = Files.isRegularFile(text)
        val kinds = listOfNotNull(
            images.takeIf { it.isNotEmpty() }?.let { "images" },
            "pdf".takeIf { hasPdf },
            "text".takeIf { hasText },
        )
        return when {
            kinds.size > 1 -> InputRead.Multiple
            images.isNotEmpty() -> InputRead.Ok(CaseInput.Images(images))
            hasPdf -> InputRead.Ok(CaseInput.Pdf(pdf))
            hasText -> InputRead.Ok(CaseInput.Pasted(Files.readString(text)))
            else -> InputRead.Missing
        }
    }

    private sealed interface InputRead {
        data class Ok(val input: CaseInput) : InputRead
        data object Missing : InputRead
        data object Multiple : InputRead
    }

    private fun JsonNode.text(field: String): String? {
        val value = path(field)
        if (value.isMissingNode || value.isNull || !value.isString) return null
        return value.asString().trim().ifEmpty { null }
    }

    private fun JsonNode.strings(field: String): List<String> {
        val value = path(field)
        if (!value.isArray) return emptyList()
        return value.mapNotNull { item ->
            if (!item.isString) null else item.asString().trim().ifEmpty { null }
        }
    }

    private fun JsonNode.freeText(): List<FreeTextCase> {
        val value = path("freeTextAnswers")
        if (!value.isArray) return emptyList()
        return value.mapNotNull { item ->
            if (!item.isObject) return@mapNotNull null
            val question = item.text("question") ?: return@mapNotNull null
            val answer = item.text("answer") ?: return@mapNotNull null
            FreeTextCase(question, answer, item.score("expectedScore"))
        }
    }

    private fun JsonNode.score(field: String): Double? {
        val value = path(field)
        if (value.isMissingNode || value.isNull) return null
        if (value.isNumber) return value.asDouble()
        if (value.isString) return value.asString().trim().toDoubleOrNull()
        return null
    }
}
