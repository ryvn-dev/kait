@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.RateLimitException
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Turn
import dev.ryvn.kait.Usage
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.resume
import dev.ryvn.kait.store.jdbc.JdbcDialect
import dev.ryvn.kait.store.jdbc.JdbcExecutionStore
import dev.ryvn.kait.test.FakeModel
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.postgresql.ds.PGSimpleDataSource
import org.sqlite.SQLiteDataSource
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

@Serializable
private data class Trip(val city: String)

/** The turn routes with `idempotencyKeys`: a start request sent again with its `Idempotency-Key`, over a JDBC store. */
abstract class IdempotencyKeyRoutes {
    protected abstract val dialect: JdbcDialect

    protected abstract val tablePrefix: String

    protected abstract fun newDataSource(): DataSource

    protected open fun prepareStorage() {}

    protected abstract fun disposeStorage()

    private val modelCalls = AtomicInteger()
    private val booked = CopyOnWriteArrayList<String>()

    @Volatile
    private var inModel: suspend (call: Int) -> Unit = {}

    @Volatile
    private var beforeRecord: (suspend (id: String) -> Unit)? = null

    @BeforeEach
    fun createTables() {
        prepareStorage()
        runBlocking { newStore().createSchema() }
    }

    @AfterEach
    fun dropTables() = disposeStorage()

    private fun newStore() = JdbcExecutionStore(newDataSource(), dialect, tablePrefix)

    /** Ends every run lease, as the time after their process stopped does. */
    private fun endLeases() = newDataSource().connection.use { connection ->
        connection.createStatement().use { it.executeUpdate("UPDATE ${tablePrefix}run_leases SET until_ms = 0 WHERE nonce IS NOT NULL") }
    }

    /** An agent that answers with the number of its model call, and books a trip, after an approval, when asked to "Book". */
    private fun agent(store: ExecutionStore?): Agent<String> = createAgent<String> {
        model = FakeModel { request ->
            val call = modelCalls.incrementAndGet()
            inModel(call)
            val message = request.messages.filterIsInstance<Message.User>().last().text
            val booking = request.messages.filterIsInstance<Message.ToolOutput>().lastOrNull()
            if (message == "Book" && booking == null) {
                val arguments = buildJsonObject { put("city", "Oslo") }
                ModelResponse(Message.Assistant("", listOf(ToolCall("c1", "book", arguments))), Usage(1, 1), FinishReason.ToolCalls)
            } else {
                ModelResponse(Message.Assistant("$call: ${booking?.text ?: message}"), Usage(1, 1), FinishReason.Stop)
            }
        }
        maxRetries = 0
        executionStore = store
        tools {
            writeTool<Trip>(
                "book", "Book a trip", allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { trip, user -> "book:$user:${trip.city}" },
                approval = requireApproval(
                    principal = { _, user -> user }, tenant = { _, _ -> "demo" }, domainVersion = { _, _ -> "1" },
                    approvers = { _, _ -> true }, expiresIn = 30.minutes,
                ),
            ) { trip, _, _ ->
                booked += trip.city
                "booked ${trip.city}"
            }
        }
    }

    /** [store] whose records of keys call [before] with their id first. */
    private fun recording(store: JdbcExecutionStore, before: suspend (String) -> Unit): ExecutionStore = object : RunLeases by store {
        override suspend fun saveRun(runId: String, status: RunStatus, state: JsonElement, expectedVersion: Long): Long {
            before(runId)
            return store.saveRun(runId, status, state, expectedVersion)
        }
    }

    /** For each of [paths] one process: an agent and its routes, over its own store object on the shared database. */
    private fun ApplicationTestBuilder.serve(
        vararg paths: String = arrayOf("/turns"),
        keyed: Boolean = true,
    ) = application {
        install(Kait) {
            principalId = { call -> call.request.headers["X-User"] }
            heartbeatInterval = null
        }
        routing {
            for (path in paths) {
                val store = newStore()
                kaitTurns(
                    agent(store), context = { call -> call.request.headers["X-User"]!! }, path = path, approvalsPath = "$path-approvals",
                    idempotencyKeys = if (!keyed) null else beforeRecord?.let { recording(store, it) } ?: store,
                )
            }
        }
    }

    private suspend fun HttpClient.send(
        path: String,
        message: String = "Hello",
        key: String? = "k-1",
        user: String = "alice",
        body: String = """{"message":"$message"}""",
    ): HttpResponse = post(path) {
        header("X-User", user)
        key?.let { header("Idempotency-Key", it) }
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

    private fun JsonObject.text(key: String): String = getValue(key).jsonPrimitive.content

    private suspend fun HttpResponse.error(): JsonObject = json().getValue("error").jsonObject

    private val HttpResponse.replayed: String? get() = headers["Idempotent-Replayed"]

    private suspend fun approve(client: HttpClient, waiting: HttpResponse) {
        val approvalId = waiting.json().getValue("approvals").jsonArray.single().jsonObject.text("approvalId")
        val decided = client.send("/turns/t1/decisions", body = """{"approvalId":"$approvalId","decision":"approve"}""", key = null)
        assertEquals(HttpStatusCode.OK, decided.status, decided.bodyAsText())
    }

    @Test
    fun `the same request with the same key runs one turn and gets the same answer, as JSON and as a stream`() = testApplication {
        serve()

        val first = client.send("/turns/t1")
        val again = client.send("/turns/t1", key = "\"k-1\"")
        val streamed = client.send("/turns/t1/stream")

        assertEquals(HttpStatusCode.OK, first.status, first.bodyAsText())
        assertEquals("1: Hello", first.json().text("text"))
        assertNull(first.replayed)
        assertEquals(HttpStatusCode.OK to first.bodyAsText(), again.status to again.bodyAsText())
        assertEquals("true", again.replayed)
        assertEquals(": connected\n\nevent: turn\ndata: ${first.bodyAsText()}\n\n", streamed.bodyAsText())
        assertEquals("true", streamed.replayed)
        assertEquals(1, modelCalls.get())
    }

    @Test
    fun `a streamed turn keeps its answer for the same request as JSON`() = testApplication {
        serve()

        val streamed = client.send("/turns/t1/stream")
        val again = client.send("/turns/t1")

        assertNull(streamed.replayed)
        assertContains(streamed.bodyAsText(), "event: turn\ndata: ${again.bodyAsText()}\n\n")
        assertEquals("1: Hello", again.json().text("text"))
        assertEquals(1, modelCalls.get())
    }

    @Test
    fun `while the first request runs the turn, the same one is 409 turn_running with Retry-After, then gets the answer`() = testApplication {
        serve()
        val running = CompletableDeferred<Unit>()
        val asked = CompletableDeferred<Unit>()
        inModel = {
            running.complete(Unit)
            asked.await()
        }

        val (first, meanwhile, streamed) = coroutineScope {
            val first = async { client.send("/turns/t1") }
            running.await()
            val meanwhile = client.send("/turns/t1")
            val streamed = client.send("/turns/t1/stream")
            asked.complete(Unit)
            Triple(first.await(), meanwhile, streamed)
        }

        assertEquals(HttpStatusCode.Conflict, meanwhile.status)
        assertEquals("turn_running", meanwhile.error().text("type"))
        assertTrue(meanwhile.error().getValue("retryable").jsonPrimitive.boolean)
        assertTrue(meanwhile.headers[HttpHeaders.RetryAfter]!!.toInt() in 1..30, meanwhile.headers.toString())
        assertContains(streamed.bodyAsText(), "event: error\ndata: {\"error\":{\"type\":\"turn_running\"")
        assertNull(streamed.headers[HttpHeaders.RetryAfter])
        assertEquals(first.bodyAsText(), client.send("/turns/t1").bodyAsText())
        assertEquals(1, modelCalls.get())
    }

    @Test
    fun `without a key a second start is turn_running while the turn is at work and execution_conflict while it waits, neither retryable`() = testApplication {
        serve(keyed = false)
        val running = CompletableDeferred<Unit>()
        val asked = CompletableDeferred<Unit>()
        inModel = {
            running.complete(Unit)
            asked.await()
        }

        val (first, atWork, streamed) = coroutineScope {
            val first = async { client.send("/turns/t1", message = "Book", key = null) }
            running.await()
            val atWork = client.send("/turns/t1", message = "Book", key = null)
            val streamed = client.send("/turns/t1/stream", message = "Book", key = null)
            asked.complete(Unit)
            Triple(first.await(), atWork, streamed)
        }
        val waiting = client.send("/turns/t1", message = "Book", key = null)

        assertEquals("awaiting_approval", first.json().text("status"))
        assertEquals(HttpStatusCode.Conflict to "turn_running", atWork.status to atWork.error().text("type"))
        assertContains(streamed.bodyAsText(), "event: error\ndata: {\"error\":{\"type\":\"turn_running\"")
        assertEquals(HttpStatusCode.Conflict to "execution_conflict", waiting.status to waiting.error().text("type"))
        for (refused in listOf(atWork, waiting)) {
            assertFalse(refused.error().getValue("retryable").jsonPrimitive.boolean, refused.bodyAsText())
            assertNull(refused.headers[HttpHeaders.RetryAfter])
        }
        assertEquals(1, modelCalls.get())
    }

    @Test
    fun `equal requests that arrive at once run one turn`() = testApplication {
        serve("/a", "/b")

        val answers = coroutineScope { List(6) { async { client.send(if (it % 2 == 0) "/a/t1" else "/b/t1") } }.awaitAll() }

        val bodies = answers.map { "${it.status.value} ${it.bodyAsText()}" }
        assertEquals(1, modelCalls.get(), bodies.toString())
        val answer = client.send("/a/t1").bodyAsText()
        assertTrue(answers.any { it.status == HttpStatusCode.OK }, bodies.toString())
        for (each in answers) {
            if (each.status == HttpStatusCode.OK) {
                assertEquals(answer, each.bodyAsText())
            } else {
                assertEquals("turn_running", each.error().text("type"), bodies.toString())
            }
        }
    }

    @Test
    fun `equal requests between the end of the turn and the save of its answer are turn_running, never run_finished`() = testApplication {
        val (first, meanwhile) = whileTheAnswerIsSaved { client.send("/turns/t1") }

        assertStillAtWork(meanwhile)
        val again = client.send("/turns/t1")
        assertEquals(first.bodyAsText() to "true", again.bodyAsText() to again.replayed)
        assertEquals(1, modelCalls.get())
    }

    @Test
    fun `equal requests while a resume request saves the answer are turn_running, never run_finished`() = testApplication {
        val (resumed, meanwhile) = whileTheAnswerIsSaved("Book") {
            approve(client, client.send("/turns/t1", message = "Book"))
            client.send("/turns/t1/resume", key = null)
        }

        assertStillAtWork(meanwhile)
        val again = client.send("/turns/t1", message = "Book")
        assertEquals(resumed.bodyAsText() to "true", again.bodyAsText() to again.replayed)
        assertEquals(listOf("Oslo"), booked)
    }

    /** What [run] answers, and what the start request with [message] gets, as JSON and as a stream, while [run] saves its answer. */
    private suspend fun ApplicationTestBuilder.whileTheAnswerIsSaved(
        message: String = "Hello",
        run: suspend () -> HttpResponse,
    ): Pair<HttpResponse, List<HttpResponse>> {
        val saving = CompletableDeferred<Unit>()
        val asked = CompletableDeferred<Unit>()
        beforeRecord = { id ->
            if (id.startsWith("kait-idempotency-answer:")) {
                saving.complete(Unit)
                asked.await()
            }
        }
        serve()
        return coroutineScope {
            val first = async { run() }
            saving.await()
            val meanwhile = listOf("/turns/t1", "/turns/t1/stream").map { client.send(it, message = message) }
            asked.complete(Unit)
            first.await() to meanwhile
        }
    }

    private suspend fun assertStillAtWork(answers: List<HttpResponse>) {
        val (json, stream) = answers
        assertEquals(HttpStatusCode.Conflict to "turn_running", json.status to json.error().text("type"), json.bodyAsText())
        assertTrue(json.error().getValue("retryable").jsonPrimitive.boolean)
        assertTrue(json.headers[HttpHeaders.RetryAfter]!!.toInt() in 1..30, json.headers.toString())
        assertContains(stream.bodyAsText(), "event: error\ndata: {\"error\":{\"type\":\"turn_running\"")
    }

    @Test
    fun `a turn that ends just before the same request would go on with it answers with its end`() = testApplication {
        val (first, again) = endingWhileAsked("/turns/t1")

        assertEquals(HttpStatusCode.OK, first.status, first.bodyAsText())
        assertEquals(first.bodyAsText() to "true", again.bodyAsText() to again.replayed)
    }

    @Test
    fun `a turn that ends just before the same stream request would go on with it ends that stream with its end`() = testApplication {
        val (first, again) = endingWhileAsked("/turns/t1/stream")

        assertEquals(HttpStatusCode.OK, first.status, first.bodyAsText())
        assertEquals(": connected\n\nevent: turn\ndata: ${first.bodyAsText()}\n\n", again.bodyAsText())
    }

    /** The answers to a request and to the same one on [path], whose turn ends after the second request found it at work. */
    private suspend fun ApplicationTestBuilder.endingWhileAsked(path: String): Pair<HttpResponse, HttpResponse> {
        val running = CompletableDeferred<Unit>()
        val asked = CompletableDeferred<Unit>()
        val ended = CompletableDeferred<HttpResponse>()
        val links = AtomicInteger()
        inModel = {
            running.complete(Unit)
            asked.await()
        }
        beforeRecord = { id ->
            if (id.startsWith("kait-idempotency-turn:") && links.incrementAndGet() == 2) {
                asked.complete(Unit)
                ended.await()
            }
        }
        serve()
        return coroutineScope {
            val first = async { client.send("/turns/t1").also { ended.complete(it) } }
            running.await()
            val again = client.send(path)
            first.await() to again
        }
    }

    @Test
    fun `a store that fails to keep the answer costs the first request nothing, and the next one runs nothing`() = testApplication {
        beforeRecord = { id -> if (id.startsWith("kait-idempotency-answer:")) throw IOException("full") }
        serve()

        val first = client.send("/turns/t1")
        val again = client.send("/turns/t1")

        assertEquals("1: Hello", first.json().text("text"))
        assertEquals("run_finished", again.error().text("type"))
        assertEquals(1, modelCalls.get())
    }

    @Test
    fun `a key that a busy database did not take is 409 turn_running, to be sent again, and runs nothing`() = testApplication {
        val busy = AtomicInteger(1)
        beforeRecord = { id ->
            if (id.startsWith("kait-idempotency-key:") && busy.getAndDecrement() > 0) {
                throw ExecutionConflictException(id, ExecutionConflictReason.StaleVersion)
            }
        }
        serve()

        val refused = client.send("/turns/t1")

        assertEquals(HttpStatusCode.Conflict to "turn_running", refused.status to refused.error().text("type"), refused.bodyAsText())
        assertTrue(refused.error().getValue("retryable").jsonPrimitive.boolean)
        assertEquals("1: Hello", client.send("/turns/t1").json().text("text"))
    }

    @Test
    fun `a key sent with another message, conversation or run id is 422 KAIT-E290 and runs nothing`() = testApplication {
        serve()
        client.send("/turns/t1")

        val others = listOf(
            client.send("/turns/t1", message = "Other"),
            client.send("/turns/t1", body = """{"message":"Hello","conversationId":"c1"}"""),
            client.send("/turns/t2"),
            client.send("/turns/t2/stream"),
        )

        for (other in others) {
            assertEquals(HttpStatusCode.UnprocessableEntity, other.status, other.bodyAsText())
            val error = other.error()
            assertEquals("idempotency_key_reused" to "KAIT-E290", error.text("type") to error.text("code"))
            assertFalse(error.getValue("retryable").jsonPrimitive.boolean)
            assertContains(error.text("message"), "use a new key for a new request")
        }
        assertEquals(1, modelCalls.get())
        assertEquals(HttpStatusCode.OK, client.send("/turns/t2", key = "k-2").status)
    }

    @Test
    fun `another principal's equal key is another key`() = testApplication {
        serve()

        assertEquals("1: Hello", client.send("/turns/t1").json().text("text"))
        assertEquals("2: Hello", client.send("/turns/t1", user = "bob").json().text("text"))
        assertEquals("2: Hello", client.send("/turns/t1", user = "bob").json().text("text"))
        assertEquals(HttpStatusCode.UnprocessableEntity, client.send("/turns/t1", user = "bob", message = "Other").status)
    }

    @Test
    fun `the same request goes on with the turn of a process that stopped, and its answer is kept`() = testApplication {
        serve("/gone", "/turns")
        val stuck = CompletableDeferred<Unit>()
        val never = CompletableDeferred<Unit>()
        inModel = { call ->
            if (call == 1) {
                stuck.complete(Unit)
                never.await()
            }
        }

        coroutineScope {
            val gone = async { client.send("/gone/t1") }
            stuck.await()
            assertEquals("turn_running", client.send("/turns/t1").error().text("type"))
            endLeases()

            val answer = client.send("/turns/t1")

            assertEquals(HttpStatusCode.OK, answer.status, answer.bodyAsText())
            assertEquals("2: Hello", answer.json().text("text"))
            assertNull(answer.replayed)
            never.complete(Unit)
            assertEquals(HttpStatusCode.Conflict, gone.await().status, "the first process lost the turn")
            val again = client.send("/turns/t1")
            assertEquals(answer.bodyAsText() to "true", again.bodyAsText() to again.replayed)
        }
        assertEquals(2, modelCalls.get())
    }

    @Test
    fun `a turn that waits answers with its approvals, and after a resume with the answer it ended with`() = testApplication {
        serve()

        val waiting = client.send("/turns/t1", message = "Book")
        val stillWaiting = client.send("/turns/t1", message = "Book")
        approve(client, waiting)
        val resumed = client.send("/turns/t1/resume", key = null)
        val again = client.send("/turns/t1", message = "Book")

        assertEquals("awaiting_approval", waiting.json().text("status"))
        assertEquals(waiting.bodyAsText(), stillWaiting.bodyAsText())
        assertEquals("2: booked Oslo", resumed.json().text("text"), resumed.bodyAsText())
        assertEquals(resumed.bodyAsText() to "true", again.bodyAsText() to again.replayed)
        assertEquals(listOf("Oslo"), booked)
        assertEquals(2, modelCalls.get())
    }

    @Test
    fun `a failure that finished the turn is answered again, and one that kept it is tried again`() = testApplication {
        serve()
        inModel = { call -> if (call == 1) throw ProviderException(400, "bad") else if (call == 2) throw RateLimitException() }

        val failed = client.send("/turns/t1")
        val failedAgain = client.send("/turns/t1")
        val limited = client.send("/turns/t2", key = "k-2")
        val passed = client.send("/turns/t2", key = "k-2")

        assertEquals(HttpStatusCode.BadGateway, failed.status, failed.bodyAsText())
        assertEquals(failed.status to failed.bodyAsText(), failedAgain.status to failedAgain.bodyAsText())
        assertEquals("true", failedAgain.replayed)
        assertEquals(HttpStatusCode.TooManyRequests, limited.status, limited.bodyAsText())
        assertTrue(limited.error().getValue("retryable").jsonPrimitive.boolean, "sending it again with its key is safe")
        assertEquals("3: Hello", passed.json().text("text"), passed.bodyAsText())
        assertEquals(3, modelCalls.get())
    }

    @Test
    fun `a stopped turn stays stopped when its start request comes again`() = testApplication {
        serve()

        suspend fun stopped(runId: String, key: String, resumable: Boolean): List<HttpResponse> {
            val running = CompletableDeferred<Unit>()
            val asked = CompletableDeferred<Unit>()
            inModel = {
                running.complete(Unit)
                asked.await()
            }
            val first = coroutineScope {
                val first = async { client.send("/turns/$runId", message = "Book", key = key) }
                running.await()
                client.send("/turns/$runId/stop", body = """{"resumable":$resumable}""", key = null)
                asked.complete(Unit)
                first.await()
            }
            inModel = {}
            return listOf(first, client.send("/turns/$runId", message = "Book", key = key))
        }

        val (first, again) = stopped("t1", "k-1", resumable = false)
        val (rested, restedAgain) = stopped("t2", "k-2", resumable = true)

        assertEquals("stopped" to "false", first.json().text("status") to first.json().text("resumable"), first.bodyAsText())
        assertEquals(first.bodyAsText() to "true", again.bodyAsText() to again.replayed)
        assertEquals("stopped" to "true", rested.json().text("status") to rested.json().text("resumable"), rested.bodyAsText())
        assertEquals(rested.bodyAsText(), restedAgain.bodyAsText())
        assertEquals(2, modelCalls.get())
        assertEquals("awaiting_approval", client.send("/turns/t2/resume", key = null).json().text("status"))
        assertEquals("awaiting_approval", client.send("/turns/t2", message = "Book", key = "k-2").json().text("status"))
    }

    @Test
    fun `a stop that finishes a waiting turn is the answer its start request gets again`() = testApplication {
        serve()
        client.send("/turns/t1", message = "Book")

        val stopped = client.send("/turns/t1/stop", body = "{}", key = null)
        val again = client.send("/turns/t1", message = "Book")

        assertEquals("stopped", stopped.json().text("status"), stopped.bodyAsText())
        assertEquals(stopped.bodyAsText() to "true", again.bodyAsText() to again.replayed)
    }

    @Test
    fun `a turn that a job outside the routes finished is 409 run_finished, never a second turn`() = testApplication {
        serve()
        inModel = { call -> if (call == 1) throw RateLimitException() }
        client.send("/turns/t1")

        val ended = agent(newStore()).resume(turnRunIdFor("alice", "t1"), "alice", turnOwnerFor("alice"))
        val again = client.send("/turns/t1")
        val streamed = client.send("/turns/t1/stream")

        assertTrue(ended is Turn.Completed)
        assertEquals(HttpStatusCode.Conflict to "run_finished", again.status to again.error().text("type"))
        assertContains(streamed.bodyAsText(), "run_finished")
        assertEquals(2, modelCalls.get())
    }

    @Test
    fun `a run id used without the key is refused as it is without one, and the key stays free`() = testApplication {
        serve()
        val first = client.send("/turns/t1", key = null)

        val without = client.send("/turns/t1", key = null)
        val with = client.send("/turns/t1")

        assertEquals(HttpStatusCode.OK, first.status)
        assertEquals("run_finished", without.error().text("type"))
        assertEquals(without.status to without.bodyAsText(), with.status to with.bodyAsText())
        assertEquals(HttpStatusCode.OK, client.send("/turns/t2").status)
    }

    @Test
    fun `two keys for one run id run one turn, the second refused as a used run id`() = testApplication {
        serve()
        client.send("/turns/t1", key = "k-1")

        val other = client.send("/turns/t1", key = "k-2")

        assertEquals("run_finished", other.error().text("type"))
        assertEquals("true", client.send("/turns/t1", key = "k-1").replayed)
        assertEquals(1, modelCalls.get())
    }

    @Test
    fun `routes without idempotencyKeys ignore the header, whatever it holds`() = testApplication {
        serve(keyed = false)

        assertEquals(HttpStatusCode.OK, client.send("/turns/t1", key = "").status)
        val again = client.send("/turns/t1", key = "")

        assertEquals("run_finished", again.error().text("type"))
        assertEquals(HttpStatusCode.OK, client.send("/turns/t2", key = "x".repeat(300)).status)
    }

    @Test
    fun `a key is new again once the finished runs are deleted`() = testApplication {
        serve()
        client.send("/turns/t1")

        newStore().deleteFinishedRuns(before = Instant.now().plusSeconds(60), limit = 100)

        val later = client.send("/turns/t1")
        assertEquals("2: Hello" to null, later.json().text("text") to later.replayed)
        assertEquals("2: Hello", client.send("/turns/t1").json().text("text"))
    }

    @Test
    fun `the records of a key are finished runs that do not hold the key in plain text`() = testApplication {
        serve()
        client.send("/turns/t1", key = "secret-key")

        val key = IdempotencyKeys(newStore()).requestOf(Caller("alice", anonymous = false, tenant = null).scoped("secret-key"))

        assertEquals(turnRunIdFor("alice", "t1"), key?.runId)
        val states = newDataSource().connection.use { connection ->
            connection.createStatement().use { statement ->
                val rows = statement.executeQuery("SELECT run_id, status, payload FROM ${tablePrefix}runs")
                generateSequence { if (rows.next()) Triple(rows.getString(1), rows.getString(2), rows.getString(3)) else null }.toList()
            }
        }
        val records = states.filter { it.first.startsWith("kait-idempotency-") }
        assertEquals(listOf("answer", "key", "turn"), records.map { it.first.substringAfter("idempotency-").substringBefore(':') }.sorted())
        assertEquals(setOf(RunStatus.Finished.name.lowercase()), records.map { it.second.lowercase() }.toSet())
        assertFalse(states.toString().contains("secret-key"))
    }
}

class SqliteIdempotencyKeyRoutesTest : IdempotencyKeyRoutes() {
    private val directory: File = Files.createTempDirectory("kait-ktor-keys").toFile()

    override val dialect: JdbcDialect = JdbcDialect.Sqlite

    override val tablePrefix: String = "kait_"

    override fun newDataSource(): DataSource = SQLiteDataSource().apply { url = "jdbc:sqlite:${File(directory, "runs.db").path}" }

    override fun disposeStorage() {
        directory.deleteRecursively()
    }
}

class PostgresIdempotencyKeyRoutesTest : IdempotencyKeyRoutes() {
    private val databaseUrl: String? = System.getenv("KAIT_TEST_POSTGRES_URL")?.takeIf { it.isNotBlank() }

    override val dialect: JdbcDialect = JdbcDialect.PostgreSql

    override val tablePrefix: String = "kait_keys_" + UUID.randomUUID().toString().replace("-", "").take(12) + "_"

    override fun prepareStorage() {
        assumeTrue(databaseUrl != null, "KAIT_TEST_POSTGRES_URL is not set, so the PostgreSQL idempotency key routes were not run.")
    }

    override fun newDataSource(): DataSource = PGSimpleDataSource().apply { setURL(databaseUrl) }

    override fun disposeStorage() {
        if (databaseUrl == null) return
        newDataSource().connection.use { connection ->
            val tables = connection.metaData.getTables(null, null, "$tablePrefix%", arrayOf("TABLE")).use { found ->
                generateSequence { if (found.next()) found.getString("TABLE_NAME") else null }.toList()
            }
            connection.createStatement().use { statement -> tables.forEach { statement.execute("DROP TABLE IF EXISTS $it CASCADE") } }
        }
    }
}

/** The `Idempotency-Key` header itself, and the registration of the option. */
class IdempotencyKeyHeaderTest {
    private fun key(vararg values: String): String? = idempotencyKeyIn(values.toList())?.let { it.key ?: "refused: ${it.problem}" }

    @Test
    fun `a key is a quoted string or the same characters without the quotes`() {
        assertNull(key())
        assertEquals("8e03978e-40d5-43e8-bc93-6894a57f9324", key("\"8e03978e-40d5-43e8-bc93-6894a57f9324\""))
        assertEquals("8e03978e-40d5-43e8-bc93-6894a57f9324", key(" 8e03978e-40d5-43e8-bc93-6894a57f9324 "))
        assertEquals("a \"b\" \\ c, d", key("\"a \\\"b\\\" \\\\ c, d\""))
        assertEquals("x".repeat(255), key("x".repeat(255)))
        assertEquals("x".repeat(255), key("\"${"x".repeat(255)}\""))
    }

    @Test
    fun `any other header says what is wrong with it and what to send`() {
        val refused = mapOf(
            listOf("a", "b") to "was sent 2 times",
            listOf("") to "is empty",
            listOf("\"\"") to "is empty",
            listOf("\"  \"") to "is empty",
            listOf("x".repeat(256)) to "has 256 characters, and at most 255 are taken",
            listOf("\"open") to "starts with a double quote and is not one text in double quotes",
            listOf("\"") to "starts with a double quote and is not one text in double quotes",
            listOf("\"a\"b") to "starts with a double quote and is not one text in double quotes",
            listOf("\"a\", \"b\"") to "starts with a double quote and is not one text in double quotes",
            listOf("\"a\\n\"") to "starts with a double quote and is not one text in double quotes",
            listOf("\"a\\\"") to "starts with a double quote and is not one text in double quotes",
            listOf("a b") to "has a space, a comma or a double quote",
            listOf("a,b") to "has a space, a comma or a double quote",
            listOf("a\"b") to "has a space, a comma or a double quote",
            listOf("clé") to "has a character that is not printable ASCII",
            listOf("a\tb") to "has a character that is not printable ASCII",
        )
        for ((values, problem) in refused) {
            val answer = key(*values.toTypedArray())!!
            assertContains(answer, "refused: Header Idempotency-Key $problem", message = values.toString())
            assertContains(answer, "Send one new random value, such as a UUID")
        }
    }

    @Test
    fun `a bad key is 400 and runs nothing`() = testApplication {
        val store = InMemoryExecutionStore()
        val calls = AtomicInteger()
        application {
            install(Kait) { principalId = { "alice" } }
            routing { kaitTurns(plain(store, calls), context = { }, idempotencyKeys = store) }
        }

        for (path in listOf("/turns/t1", "/turns/t1/stream")) {
            val refused = client.post(path) {
                header("Idempotency-Key", "x".repeat(256))
                contentType(ContentType.Application.Json)
                setBody("""{"message":"Hello"}""")
            }
            assertEquals(HttpStatusCode.BadRequest, refused.status)
            assertContains(refused.bodyAsText(), "\"type\":\"bad_request\"")
            assertContains(refused.bodyAsText(), "has 256 characters")
        }
        assertEquals(0, calls.get())
    }

    @Test
    fun `keys for an agent whose store cannot tell a turn at work are refused when the route is registered`() {
        val leases = InMemoryExecutionStore()
        val noLeases = object : ExecutionStore by leases {}
        for ((store, keys) in listOf(null to leases, noLeases to leases, leases to noLeases)) {
            val refused = assertFailsWith<KaitConfigurationException> {
                testApplication {
                    application {
                        install(Kait) { principalId = { "alice" } }
                        routing { kaitTurns(plain(store, AtomicInteger()), context = { }, idempotencyKeys = keys) }
                    }
                    startApplication()
                }
            }
            assertEquals("KAIT-E226", refused.code)
            assertContains(refused.message!!, "Set executionStore = store in createAgent { ... }")
            assertContains(refused.message!!, "idempotencyKeys = store")
        }
    }

    private fun plain(store: ExecutionStore?, calls: AtomicInteger): Agent<Unit> = createAgent {
        model = FakeModel {
            calls.incrementAndGet()
            ModelResponse(Message.Assistant("Hi"), Usage(1, 1), FinishReason.Stop)
        }
        executionStore = store
    }
}
