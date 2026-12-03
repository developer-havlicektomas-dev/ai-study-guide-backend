package dev.havlicek.studyguide.jobs

import dev.havlicek.studyguide.auth.API_KEY_HEADER
import dev.havlicek.studyguide.auth.ApiKeyHasher
import dev.havlicek.studyguide.auth.ApiKeyRepository
import dev.havlicek.studyguide.auth.AppUserRepository
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.annotation.DirtiesContext.ClassMode
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.test.fail

@SpringBootTest(
    properties = [
        "spring.ai.openai.api-key=test-placeholder",
        "studyguide.dev.dummy-jobs-enabled=true",
        "studyguide.jobs.worker-count=2",
        "studyguide.jobs.poll-interval=30ms",
        "studyguide.jobs.lock-timeout=30s",
        "studyguide.jobs.retry-base=20ms",
        "studyguide.jobs.retry-cap=40ms",
        "studyguide.jobs.heartbeat-interval=100ms",
        "studyguide.jobs.event-poll-interval=20ms",
        "studyguide.jobs.shutdown-wait=2s",
    ],
)
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(JobQueueTest.HookConfig::class)
@Timeout(30, unit = TimeUnit.SECONDS)
@DirtiesContext(classMode = ClassMode.AFTER_CLASS)
class JobQueueTest(
    @Autowired private val mvc: MockMvc,
    @Autowired private val users: AppUserRepository,
    @Autowired private val keys: ApiKeyRepository,
    @Autowired private val jobs: JobService,
    @Autowired private val store: JobStore,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val json: JsonMapper,
    @Autowired private val hooks: RecordingFinally,
    @Autowired private val dataSource: DataSource,
) {
    private lateinit var key: String
    private lateinit var userId: UUID

    @BeforeEach
    fun user() {
        key = ApiKeyHasher.generate()
        userId = users.upsertByFirebaseUid("job-" + UUID.randomUUID(), "job@example.com")
        keys.register(userId, key, "test")
    }

    @Test
    fun `two workers never claim the same job`() {
        // Far in the future so the live runner, which claims with the clock, leaves these rows alone.
        // The horizon also matches older queued rows; those are put back afterwards.
        val due = Instant.parse("2099-06-01T00:00:00Z")
        val horizon = due.plusSeconds(1)
        val ids = (1..24).map { store.insert(userId, JobType.DEV_DUMMY, dummyPayload(1, 0, 0), 3, due, null)!! }.toSet()
        val taken = ConcurrentLinkedQueue<UUID>()
        val foreign = ConcurrentLinkedQueue<UUID>()
        val start = CountDownLatch(1)
        val done = CountDownLatch(2)
        try {
            repeat(2) { worker ->
                Thread.ofVirtual().name("claim-$worker").start {
                    start.await()
                    while (true) {
                        val job = store.claim("claim-$worker", horizon) ?: break
                        if (job.id in ids) taken.add(job.id) else foreign.add(job.id)
                    }
                    done.countDown()
                }
            }
            start.countDown()
            assertTrue(done.await(10, TimeUnit.SECONDS), "claim threads did not finish")
            assertEquals(ids, taken.toSet())
            assertEquals(taken.size, taken.toSet().size, "a job was claimed twice: $taken")
        } finally {
            ids.forEach { jdbc.sql("DELETE FROM job WHERE id = :id").param("id", it).update() }
            foreign.forEach { restoreClaim("claim-%", it) }
        }
    }

    @Test
    fun `claim skips a row another transaction still holds`() {
        val due = Instant.parse("2099-06-02T00:00:00Z")
        val horizon = due.plusSeconds(1)
        val first = store.insert(userId, JobType.DEV_DUMMY, dummyPayload(1, 0, 0), 3, due, null)!!
        val second = store.insert(userId, JobType.DEV_DUMMY, dummyPayload(1, 0, 0), 3, due.plusMillis(1), null)!!
        val stolen = mutableListOf<UUID>()
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            connection.prepareStatement("SELECT id FROM job WHERE id = ? FOR UPDATE").use { statement ->
                statement.setObject(1, first)
                statement.executeQuery().use { rs -> assertTrue(rs.next()) }
            }
            val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
            try {
                var gotSecond = false
                val started = System.nanoTime()
                while ((System.nanoTime() - started) / 1_000_000 < 2_000 && !gotSecond) {
                    val claimed = try {
                        pool.submit<ClaimedJob?> { store.claim("skip-locked", horizon) }.get(2, TimeUnit.SECONDS)
                    } catch (e: java.util.concurrent.TimeoutException) {
                        connection.rollback()
                        fail("claim blocked while $first was locked; SKIP LOCKED is not in the claim")
                    }
                    if (claimed == null) break
                    assertNotEquals(first, claimed.id, "claimed the row the other transaction holds")
                    if (claimed.id == second) gotSecond = true else stolen += claimed.id
                }
                assertTrue(gotSecond, "the unlocked row was not claimed")
            } finally {
                connection.rollback()
                pool.shutdownNow()
            }
        }
        jdbc.sql("DELETE FROM job WHERE id = :id").param("id", first).update()
        jdbc.sql("DELETE FROM job WHERE id = :id").param("id", second).update()
        stolen.forEach { restoreClaim("skip-locked", it) }
    }

    @Test
    fun `a dummy job succeeds, reports progress, and runs onFinally once`() {
        val id = postDummy(steps = 3, stepMillis = 0)
        await { jobs.get(userId, id).status == JobStatus.SUCCEEDED && hooks.count(id) == 1 }
        val view = jobs.get(userId, id)
        assertEquals(100, view.progress)
        assertEquals("succeeded", view.message)
        assertEquals(1, view.attempts)
        assertEquals(3, view.maxAttempts)
        assertEquals(3, view.result!!.path("steps").asInt())
        assertEquals(listOf(JobStatus.SUCCEEDED), hooks.statuses(id))
        mvc.get("/api/v1/jobs/$id") { header(API_KEY_HEADER, key) }.andExpect {
            status { isOk() }
            jsonPath("$.status") { value("SUCCEEDED") }
            jsonPath("$.progress") { value(100) }
            jsonPath("$.attempts") { value(1) }
            jsonPath("$.result.steps") { value(3) }
        }
    }

    @Test
    fun `retries stop at max_attempts and onFinally runs once, not per attempt`() {
        val id = postDummy(steps = 1, stepMillis = 0, failTimes = 5)
        await { jobs.get(userId, id).status == JobStatus.FAILED && hooks.count(id) == 1 }
        val view = jobs.get(userId, id)
        assertEquals(3, view.attempts)
        assertEquals("JOB_FAILED", view.error!!.path("code").asString())
        assertTrue(view.error.path("message").asString().contains("dummy failed on purpose"))
        assertEquals(listOf(JobStatus.FAILED), hooks.statuses(id))
        val events = store.eventsAfter(id, 0)
        assertTrue(events.count { it.type == JobEventType.RETRY } >= 1)
        assertEquals(JobEventType.FAILED, events.last().type)
    }

    @Test
    fun `cancel a queued job immediately and a running job cooperatively`() {
        val payload = dummyPayload(steps = 1, stepMillis = 0, failTimes = 0)
        val queued = jobs.enqueue(userId, JobType.DEV_DUMMY, payload, null, runAfter = Instant.now().plusSeconds(3_600))
        assertEquals(JobStatus.QUEUED, jobs.get(userId, queued).status)
        assertEquals(0, jobs.get(userId, queued).attempts)
        mvc.post("/api/v1/jobs/$queued/cancel") { header(API_KEY_HEADER, key) }.andExpect {
            status { isOk() }
            jsonPath("$.status") { value("CANCELLED") }
            jsonPath("$.cancelRequested") { value(true) }
        }
        await { hooks.count(queued) == 1 }
        assertEquals(listOf(JobStatus.CANCELLED), hooks.statuses(queued))

        val running = postDummy(steps = 40, stepMillis = 40)
        await { jobs.get(userId, running).status == JobStatus.RUNNING }
        mvc.post("/api/v1/jobs/$running/cancel") { header(API_KEY_HEADER, key) }.andExpect { status { isOk() } }
        await { jobs.get(userId, running).status == JobStatus.CANCELLED && hooks.count(running) == 1 }
        assertTrue(jobs.get(userId, running).attempts >= 1)
        assertEquals(listOf(JobStatus.CANCELLED), hooks.statuses(running))
        assertEquals(JobEventType.CANCELLED, store.eventsAfter(running, 0).last().type)
    }

    @Test
    fun `cancelling a finished job is 409`() {
        val id = postDummy(steps = 1, stepMillis = 0)
        await { jobs.get(userId, id).status == JobStatus.SUCCEEDED && hooks.count(id) == 1 }
        mvc.post("/api/v1/jobs/$id/cancel") { header(API_KEY_HEADER, key) }.andExpect {
            status { isConflict() }
            content { contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON) }
            jsonPath("$.code") { value("CONFLICT") }
            jsonPath("$.status") { value(409) }
        }
        assertEquals(1, hooks.count(id))
    }

    @Test
    fun `a stuck lock is requeued when attempts remain and failed when they do not`() {
        val requeued = insertStuck(attempts = 1, maxAttempts = 3)
        val exhausted = insertStuck(attempts = 3, maxAttempts = 3)
        await { jobs.get(userId, requeued).status == JobStatus.SUCCEEDED && hooks.count(requeued) == 1 }
        await { jobs.get(userId, exhausted).status == JobStatus.FAILED && hooks.count(exhausted) == 1 }
        assertEquals(2, jobs.get(userId, requeued).attempts)
        assertEquals(listOf(JobStatus.SUCCEEDED), hooks.statuses(requeued))
        val failed = jobs.get(userId, exhausted)
        assertEquals(3, failed.attempts)
        assertEquals("LOCK_TIMEOUT", failed.error!!.path("code").asString())
        assertEquals(listOf(JobStatus.FAILED), hooks.statuses(exhausted))
    }

    @Test
    fun `sse replays ordered events, heartbeats, and resumes from Last-Event-ID`() {
        val id = postDummy(steps = 3, stepMillis = 0)
        val body = readEvents(id)
        val data = parseSse(body).filter { it.event != null }
        assertEquals(
            listOf("queued", "started", "progress", "progress", "progress", "succeeded"),
            data.map { it.event },
        )
        assertTrue(data.zipWithNext().all { (a, b) -> a.id!! < b.id!! })
        assertTrue(data.filter { it.event == "progress" }.joinToString { it.data.orEmpty() }.contains("step 1/3"))
        assertTrue(data.filter { it.event == "progress" }.joinToString { it.data.orEmpty() }.contains("step 3/3"))
        assertEquals("succeeded", data.last().event)
        assertTrue(data.last().data!!.contains("\"steps\":3"))

        val first = data.first().id!!
        val resumed = parseSse(readEvents(id, first.toString())).filter { it.event != null }
        assertTrue(resumed.isNotEmpty())
        assertTrue(resumed.all { it.id!! > first })
        assertEquals("succeeded", resumed.last().event)

        val slow = postDummy(steps = 1, stepMillis = 500)
        val live = readEvents(slow)
        assertTrue(live.contains(":heartbeat") || live.contains(": heartbeat"), live)
        assertEquals("succeeded", parseSse(live).last { it.event != null }.event)
    }

    @Test
    fun `an idempotency key returns the same job for one user only`() {
        val first = postDummy(steps = 2, stepMillis = 0, idempotencyKey = "same-key")
        val again = postDummy(steps = 9, stepMillis = 0, idempotencyKey = "same-key")
        assertEquals(first, again)
        val otherKey = postDummy(steps = 2, stepMillis = 0, idempotencyKey = "other-key")
        assertNotEquals(first, otherKey)
        val (foreignKey, _) = userWithKey("idem-" + UUID.randomUUID())
        val foreign = postDummy(steps = 2, stepMillis = 0, idempotencyKey = "same-key", apiKey = foreignKey)
        assertNotEquals(first, foreign)
        await { jobs.get(userId, first).status == JobStatus.SUCCEEDED }
        assertEquals(2, jobs.get(userId, first).result!!.path("steps").asInt())
    }

    @Test
    fun `another user's job is 404 on get, events and cancel`() {
        val id = postDummy(steps = 1, stepMillis = 0)
        val (otherKey, _) = userWithKey("other-" + UUID.randomUUID())
        mvc.get("/api/v1/jobs/$id") { header(API_KEY_HEADER, otherKey) }.andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("NOT_FOUND") }
            jsonPath("$.detail") { value("Job not found") }
        }
        mvc.get("/api/v1/jobs/$id/events") {
            header(API_KEY_HEADER, otherKey)
            accept = MediaType.TEXT_EVENT_STREAM
        }.andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("NOT_FOUND") }
        }
        mvc.post("/api/v1/jobs/$id/cancel") { header(API_KEY_HEADER, otherKey) }.andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("NOT_FOUND") }
        }
        val missing = UUID.randomUUID()
        mvc.get("/api/v1/jobs/$missing") { header(API_KEY_HEADER, key) }.andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("NOT_FOUND") }
        }
        mvc.get("/api/v1/jobs/$id").andExpect { status { isUnauthorized() } }
        mvc.post("/api/v1/jobs/$id/cancel").andExpect { status { isUnauthorized() } }
    }

    private fun postDummy(steps: Int, stepMillis: Long, failTimes: Int? = null, idempotencyKey: String? = null, apiKey: String = key): UUID {
        val fields = buildString {
            append(""""steps":$steps,"stepMillis":$stepMillis""")
            if (failTimes != null) append(""","failTimes":$failTimes""")
        }
        val body = mvc.post("/api/v1/dev/jobs/dummy") {
            header(API_KEY_HEADER, apiKey)
            if (idempotencyKey != null) header("Idempotency-Key", idempotencyKey)
            contentType = MediaType.APPLICATION_JSON
            content = "{$fields}"
        }.andExpect {
            status { isAccepted() }
            jsonPath("$.jobId") { isNotEmpty() }
        }.andReturn().response.contentAsString
        return UUID.fromString(json.readTree(body).path("jobId").asString())
    }

    private fun readEvents(id: UUID, lastEventId: String? = null): String {
        val result = mvc.get("/api/v1/jobs/$id/events") {
            header(API_KEY_HEADER, key)
            accept = MediaType.TEXT_EVENT_STREAM
            if (lastEventId != null) header("Last-Event-ID", lastEventId)
        }.andExpect {
            request { asyncStarted() }
        }.andReturn()
        return mvc.perform(asyncDispatch(result)).andReturn().response.contentAsString
    }

    private fun insertStuck(attempts: Int, maxAttempts: Int): UUID {
        val id = UUID.randomUUID()
        val lockedAt = OffsetDateTime.ofInstant(Instant.now().minus(Duration.ofHours(1)), ZoneOffset.UTC)
        jdbc.sql(
            """
            INSERT INTO job (
                id, user_id, type, status, payload, attempts, max_attempts, locked_by, locked_at, run_after, progress
            ) VALUES (
                :id, :userId, 'DEV_DUMMY', 'RUNNING', CAST(:payload AS jsonb), :attempts, :maxAttempts,
                'dead-worker', :lockedAt, :lockedAt, 0
            )
            """.trimIndent()
        ).param("id", id).param("userId", userId).param("payload", """{"steps":1,"stepMillis":0,"failTimes":0}""")
            .param("attempts", attempts).param("maxAttempts", maxAttempts).param("lockedAt", lockedAt).update()
        return id
    }

    private fun dummyPayload(steps: Int, stepMillis: Long, failTimes: Int): JsonNode {
        val node = json.createObjectNode()
        node.put("steps", steps)
        node.put("stepMillis", stepMillis)
        node.put("failTimes", failTimes)
        return node
    }

    private fun userWithKey(uid: String): Pair<String, UUID> {
        val apiKey = ApiKeyHasher.generate()
        val id = users.upsertByFirebaseUid(uid, null)
        keys.register(id, apiKey, "test")
        return apiKey to id
    }

    private fun restoreClaim(workerLike: String, id: UUID) {
        jdbc.sql(
            """
            UPDATE job
            SET status = 'QUEUED', attempts = GREATEST(attempts - 1, 0), locked_by = NULL, locked_at = NULL
            WHERE id = :id AND status = 'RUNNING' AND locked_by LIKE :worker
            """.trimIndent()
        ).param("id", id).param("worker", workerLike).update()
    }

    private fun await(probe: () -> Boolean) {
        val deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos()
        while (System.nanoTime() < deadline) {
            if (probe()) return
            Thread.sleep(20)
        }
        fail("condition not met")
    }

    @TestConfiguration
    class HookConfig {
        @Bean
        fun recordingFinally(): RecordingFinally = RecordingFinally()
    }
}

class RecordingFinally : JobFinallyHook {
    private val seen = ConcurrentHashMap<UUID, CopyOnWriteArrayList<JobStatus>>()

    override fun onFinally(job: JobRecord) {
        seen.computeIfAbsent(job.id) { CopyOnWriteArrayList() }.add(job.status)
    }

    fun count(id: UUID): Int = seen[id]?.size ?: 0

    fun statuses(id: UUID): List<JobStatus> = seen[id]?.toList().orEmpty()
}

private data class SseFrame(val id: Long?, val event: String?, val data: String?)

private fun parseSse(raw: String): List<SseFrame> = raw.split("\n\n").mapNotNull { frame ->
    if (frame.isBlank()) return@mapNotNull null
    var id: Long? = null
    var event: String? = null
    val data = StringBuilder()
    for (line in frame.split('\n')) {
        when {
            line.startsWith("id:") -> id = line.substringAfter(':').trim().toLongOrNull()
            line.startsWith("event:") -> event = line.substringAfter(':').trim()
            line.startsWith("data:") -> {
                if (data.isNotEmpty()) data.append('\n')
                data.append(line.substringAfter(':').trim())
            }
        }
    }
    SseFrame(id, event, data.toString().ifEmpty { null })
}
