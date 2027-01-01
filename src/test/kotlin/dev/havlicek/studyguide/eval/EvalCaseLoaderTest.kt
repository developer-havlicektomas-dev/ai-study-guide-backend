package dev.havlicek.studyguide.eval

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EvalCaseLoaderTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `full, minimal, unknown keys, a broken file, and template folders`() {
        write(
            "full",
            """
            language: cs
            kind: handwritten
            subject: biology
            level: high-school
            expectedText: expected.txt
            mustCover: ["fotosyntéza probíhá v chloroplastech", "RuBisCO"]
            freeTextAnswers:
              - question: "Kde probíhá světelná fáze?"
                answer: "Ve stromatu."
                expectedScore: 0.0
            askQuestions: ["Co je RuBisCO?"]
            notes: "blurry, phone photo"
            futureFlag: true
            """.trimIndent(),
            "input.txt" to "Lorem notes",
            "expected.txt" to "Lorem notes",
        )
        write("minimal", "language: en\n", "input.txt" to "Lorem notes")
        write("broken", ":\n  - [ this is not yaml\n", "input.txt" to "Lorem notes")
        write("no-input", "language: cs\nkind: pasted\n")
        write("missing-expected", "language: cs\nexpectedText: gone.txt\n", "input.txt" to "Lorem notes")
        write("_template", "language: cs\n", "input.txt" to "do not load")
        write(".hidden", "language: cs\n", "input.txt" to "do not load")

        val cases = CaseLoader.load(root).associateBy { it.id }
        assertEquals(setOf("broken", "full", "minimal", "missing-expected", "no-input"), cases.keys)

        val full = cases.getValue("full")
        assertNull(full.error)
        assertEquals("cs", full.language)
        assertEquals("handwritten", full.kind)
        assertEquals("biology", full.subject)
        assertEquals(listOf("fotosyntéza probíhá v chloroplastech", "RuBisCO"), full.mustCover)
        assertEquals(0.0, full.freeText.single().expectedScore)
        assertEquals(listOf("Co je RuBisCO?"), full.askQuestions)
        assertEquals("Lorem notes", full.expectedText)
        assertIs<CaseInput.Pasted>(full.input)

        val minimal = cases.getValue("minimal")
        assertNull(minimal.error)
        assertEquals("en", minimal.language)
        assertTrue(minimal.mustCover.isEmpty())
        assertTrue(minimal.freeText.isEmpty())
        assertNull(minimal.expectedText)

        assertEquals("broken case.yaml", cases.getValue("broken").error)
        assertEquals("missing input", cases.getValue("no-input").error)
        assertEquals("expected text file is missing", cases.getValue("missing-expected").error)

        val selected = CaseLoader.select(cases.values.toList(), listOf("minimal", "missing"), 1)
        assertEquals(listOf("minimal"), selected.map { it.id })
    }

    @Test
    fun `page images are the input and a second input kind is an error`() {
        val dir = Files.createDirectories(root.resolve("pages"))
        Files.writeString(dir.resolve("case.yaml"), "language: cs\nkind: handwritten\n")
        Files.write(dir.resolve("page-02.png"), byteArrayOf(1))
        Files.write(dir.resolve("page-01.jpg"), byteArrayOf(2))
        val images = CaseLoader.load(root).first { it.id == "pages" }
        val input = assertIs<CaseInput.Images>(images.input)
        assertEquals(listOf("page-01.jpg", "page-02.png"), input.files.map { it.fileName.toString() })

        Files.writeString(dir.resolve("input.txt"), "also text")
        val mixed = CaseLoader.load(root).first { it.id == "pages" }
        assertEquals("more than one input", mixed.error)
    }

    private fun write(id: String, yaml: String, vararg files: Pair<String, String>) {
        val dir = Files.createDirectories(root.resolve(id))
        Files.writeString(dir.resolve("case.yaml"), yaml)
        files.forEach { (name, text) -> Files.writeString(dir.resolve(name), text) }
    }
}
