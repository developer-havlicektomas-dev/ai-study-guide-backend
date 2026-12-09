package dev.havlicek.studyguide.study

import dev.havlicek.studyguide.ImageReading
import dev.havlicek.studyguide.grading.GradeDraft
import dev.havlicek.studyguide.llm.OcrPageReading
import dev.havlicek.studyguide.llm.OcrPrompts
import org.junit.jupiter.api.Test
import org.springframework.ai.converter.BeanOutputConverter
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * OpenAI strict mode rejects an object schema whose `required` array is missing or does not
 * name every property. BeanOutputConverter omits `required` for Kotlin properties that have defaults.
 */
class StrictJsonSchemaTest {
    private val json = JsonMapper()

    @Test
    fun `study draft schema requires every property at every object`() {
        val schema = json.readTree(BeanOutputConverter(StudyDraft::class.java).jsonSchema)
        assertStrictObjects(schema)
        assertEquals(
            setOf("sufficient", "insufficientReason", "title", "overview", "keyConcepts", "quiz"),
            requiredKeys(schema),
        )
        assertEquals(setOf("term", "definition", "chunkId", "quote"), requiredKeys(objectSchema(schema, "keyConcepts")))
        assertEquals(
            setOf("question", "options", "correctIndex", "explanation", "chunkId", "quote"),
            requiredKeys(objectSchema(schema, "quiz")),
        )
    }

    @Test
    fun `study draft json still binds through the structured-output converter`() {
        val raw = """
            {"sufficient":true,"insufficientReason":"","title":"Fotosyntéza","overview":"Chloroplasts capture light.",
             "keyConcepts":[{"term":"Chlorofyl","definition":"Green pigment.","chunkId":"D1-P1-C1","quote":"zelené barvivo"}],
             "quiz":[{"question":"What captures light?","options":["chlorophyll","water","soil","air"],"correctIndex":1,
                      "explanation":"The note says so.","chunkId":"D1-P1-C1","quote":"zelené barvivo"}]}
        """.trimIndent()
        val draft = BeanOutputConverter(StudyDraft::class.java).convert(raw)
        assertEquals(true, draft.sufficient)
        assertEquals("Fotosyntéza", draft.title)
        assertEquals("D1-P1-C1", draft.keyConcepts.single().chunkId)
        assertEquals("zelené barvivo", draft.keyConcepts.single().quote)
        assertEquals(1, draft.quiz.single().correctIndex)
        assertEquals(4, draft.quiz.single().options.size)
        assertTrue(!draft.toString().contains("zelené"))
    }

    @Test
    fun `flashcard and test schemas require every property at every object`() {
        val cards = json.readTree(BeanOutputConverter(FlashcardDraft::class.java).jsonSchema)
        assertStrictObjects(cards)
        assertEquals(setOf("sufficient", "insufficientReason", "title", "cards"), requiredKeys(cards))
        assertEquals(setOf("front", "back", "chunkId", "quote"), requiredKeys(objectSchema(cards, "cards")))

        val test = json.readTree(BeanOutputConverter(TestDraft::class.java).jsonSchema)
        assertStrictObjects(test)
        assertEquals(setOf("sufficient", "insufficientReason", "title", "mcq", "trueFalse", "shortAnswer"), requiredKeys(test))
        assertEquals(
            setOf("question", "options", "correctIndex", "explanation", "chunkId", "quote"),
            requiredKeys(objectSchema(test, "mcq")),
        )
        assertEquals(
            setOf("question", "correct", "explanation", "chunkId", "quote"),
            requiredKeys(objectSchema(test, "trueFalse")),
        )
        assertEquals(
            setOf("question", "modelAnswer", "rubric", "chunkId", "quote"),
            requiredKeys(objectSchema(test, "shortAnswer")),
        )
    }

    @Test
    fun `true false and short answer json binds through the structured-output converter`() {
        val raw = """
            {"sufficient":true,"insufficientReason":"","title":"Cells",
             "mcq":[{"question":"What do they produce?","options":["ATP","water","soil","air"],"correctIndex":0,
                     "explanation":"The note says ATP.","chunkId":"D1-P1-C1","quote":"produce ATP"}],
             "trueFalse":[{"question":"Mitochondria produce ATP.","correct":true,"explanation":"The note says so.",
                           "chunkId":"D1-P1-C1","quote":"produce ATP"}],
             "shortAnswer":[{"question":"What do mitochondria produce?","modelAnswer":"ATP",
                             "rubric":["ATP","energy"],"chunkId":"D1-P1-C1","quote":"produce ATP"}]}
        """.trimIndent()
        val draft = BeanOutputConverter(TestDraft::class.java).convert(raw)
        assertEquals(true, draft.sufficient)
        assertEquals(0, draft.mcq.single().correctIndex)
        assertEquals(true, draft.trueFalse.single().correct)
        assertEquals("Mitochondria produce ATP.", draft.trueFalse.single().question)
        assertEquals("ATP", draft.shortAnswer.single().modelAnswer)
        assertEquals(listOf("ATP", "energy"), draft.shortAnswer.single().rubric)
        assertTrue(!draft.toString().contains("ATP"))
    }

    @Test
    fun `grade schema requires every property and binds a partial score`() {
        val schema = json.readTree(BeanOutputConverter(GradeDraft::class.java).jsonSchema)
        assertStrictObjects(schema)
        assertEquals(setOf("answers"), requiredKeys(schema))
        assertEquals(setOf("questionId", "score", "feedback", "missingPoints"), requiredKeys(objectSchema(schema, "answers")))
        val raw = """
            {"answers":[{"questionId":"11111111-1111-1111-1111-111111111111","score":0.5,
                         "feedback":"The place is wrong.","missingPoints":["thylakoids","ATP"]}]}
        """.trimIndent()
        val draft = BeanOutputConverter(GradeDraft::class.java).convert(raw)
        assertEquals(0.5, draft.answers.single().score)
        assertEquals(listOf("thylakoids", "ATP"), draft.answers.single().missingPoints)
        assertTrue(!draft.toString().contains("thylakoids"))
        assertTrue(!draft.answers.single().toString().contains("The place"))
    }

    @Test
    fun `other structured schemas require every property too`() {
        assertStrictObjects(json.readTree(BeanOutputConverter(OcrPageReading::class.java).jsonSchema))
        assertStrictObjects(json.readTree(BeanOutputConverter(ImageReading::class.java).jsonSchema))
        assertStrictObjects(json.readTree(OcrPrompts.JSON_SCHEMA))
    }

    /** Every JSON-schema object node: required is exactly the property names, and additional properties are forbidden. */
    private fun assertStrictObjects(node: JsonNode) {
        if (node.isArray) {
            for (child in node) assertStrictObjects(child)
            return
        }
        if (!node.isObject) return
        if (node.path("type").asString() == "object" || node.has("properties")) {
            val properties = node.path("properties")
            assertTrue(properties.isObject, "object schema is missing properties: $node")
            val names = properties.propertyNames().toSet()
            val required = node.path("required")
            assertTrue(required.isArray, "object schema is missing required: $node")
            assertEquals(names, strings(required))
            val extra = node.get("additionalProperties")
            assertTrue(extra != null && extra.isBoolean && !extra.asBoolean(), "additionalProperties must be false: $node")
        }
        for (entry in node.properties()) assertStrictObjects(entry.value)
    }

    private fun requiredKeys(node: JsonNode): Set<String> = strings(node.path("required"))

    private fun strings(array: JsonNode): Set<String> = buildSet {
        for (item in array) add(item.asString())
    }

    private fun objectSchema(root: JsonNode, property: String): JsonNode {
        val schema = root.path("properties").path(property).path("items")
        return if (schema.has("properties")) schema else resolve(root, schema)
    }

    private fun resolve(root: JsonNode, node: JsonNode): JsonNode {
        val ref = node.path("\$ref").asString("")
        if (ref.isBlank()) return node
        val name = ref.substringAfterLast('/')
        val defs = root.path("\$defs").takeIf { it.isObject } ?: root.path("definitions")
        return defs.path(name)
    }
}
