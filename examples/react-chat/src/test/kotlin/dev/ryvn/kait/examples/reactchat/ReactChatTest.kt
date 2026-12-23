package dev.ryvn.kait.examples.reactchat

import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** [localClient] sends `Host: localhost`, which means port 80. */
private val TEST_HOSTS = localHosts(80)

/** The test engine sends no `Host` header, which the app refuses, so tests send one like a browser does. */
private fun ApplicationTestBuilder.localClient() = createClient {
    defaultRequest { header(HttpHeaders.Host, "localhost") }
}

/** Polls [probe] until it returns a value; fails with [what] when [timeoutMillis] passes first. */
private fun <T : Any> pollFor(what: String, timeoutMillis: Long = 5_000, probe: () -> T?): T {
    val deadline = System.currentTimeMillis() + timeoutMillis
    while (true) {
        probe()?.let { return it }
        if (System.currentTimeMillis() > deadline) fail("Timed out after $timeoutMillis ms waiting for $what")
        Thread.sleep(25)
    }
}

private fun RunState.pendingApprovalIds(): List<String> =
    snapshot()["pendingApprovals"]!!.jsonArray.map { it.jsonObject["approvalId"]!!.jsonPrimitive.content }

/** Tool results as the model saw them in its last request; the browser only gets a summary. */
private fun FakeModel.toolResults(): List<String> =
    requests.last().messages.filterIsInstance<Message.ToolOutput>().map { it.text }

private fun pollUntil(what: String, timeoutMillis: Long = 5_000, condition: () -> Boolean) {
    pollFor(what, timeoutMillis) { if (condition()) Unit else null }
}

class ReactChatTest {

    @Test
    fun `chat streams tokens and middle state steps`() = testApplication {
        val store = RunStore()
        application { reactChatModule(store, TEST_HOSTS) }
        val http = localClient()
        val response = http.post("/chat") {
            contentType(ContentType.Application.Json)
            setBody("""{"message":"hello"}""")
        }
        assertEquals(store.latest()?.approvalToken, response.headers[APPROVAL_TOKEN_HEADER])
        assertEquals(store.latest()?.id, response.headers[RUN_ID_HEADER])
        val body = response.bodyAsText()
        assertEquals(false, body.contains(store.latest()!!.approvalToken))
        assertContains(body, "\"type\":\"run_started\"")
        assertContains(body, "\"type\":\"model_step\"")
        assertContains(body, "\"type\":\"token\"")
        assertContains(body, "Offline demo model")
        assertContains(body, "\"type\":\"completed\"")
    }

    @Test
    fun `approval flow pauses then executes after approve`() = testApplication {
        val store = RunStore()
        application { reactChatModule(store, TEST_HOSTS) }
        val http = localClient()
        val chat = CoroutineScope(Dispatchers.Default).async {
            http.post("/chat") {
                contentType(ContentType.Application.Json)
                setBody("""{"message":"check sales and order more chicken"}""")
            }.bodyAsText()
        }
        val run = pollFor("a run awaiting approval") {
            store.latest()?.takeIf { it.snapshot().toString().contains("awaiting_approval") }
        }
        val runId = run.id
        val snapshot = http.get("/runs/$runId").bodyAsText()
        assertContains(snapshot, "\"status\":\"awaiting_approval\"")
        assertContains(snapshot, "create_purchase_order")
        assertContains(snapshot, "\"inspect\"")
        assertContains(snapshot, "\"where\":\"write tool allow check\"")
        assertContains(snapshot, "\"waitingFor\":\"human approval\"")
        assertContains(snapshot, "\"toolCalls\":2")
        assertContains(snapshot, "\"pendingApprovals\":1")
        val approvalId = run.pendingApprovalIds().single()
        val decided = http.post("/runs/$runId/approvals/$approvalId") {
            contentType(ContentType.Application.Json)
            header(APPROVAL_TOKEN_HEADER, run.approvalToken)
            setBody("""{"approved":true}""")
        }
        assertEquals(200, decided.status.value)
        val body = chat.await()
        assertContains(body, "\"type\":\"tool_started\"")
        assertContains(body, "get_sales")
        assertContains(body, "approval_required")
        assertContains(body, "approval_decided")
        assertContains(body, "\"name\":\"create_purchase_order\",\"outcome\":\"Completed\"")
        assertContains(body, "\"type\":\"completed\"")
        val final = http.get("/runs/$runId").bodyAsText()
        assertContains(final, "\"status\":\"completed\"")
        assertContains(final, "\"where\":\"finished\"")
        assertContains(final, "\"modelCalls\":3")
    }

    @Test
    fun `denied approval never executes the write`() = testApplication {
        val store = RunStore()
        val model = offlineModel("order chicken") as FakeModel
        val run = store.start("order chicken") { reactAgent(model) }
        pollUntil("the run awaits approval") { run.snapshot().toString().contains("awaiting_approval") }
        assertContains(run.snapshot().toString(), "awaiting_approval")
        assertEquals(true, store.decide(run.id, run.pendingApprovalIds().single(), false))
        pollUntil("the run completes") { run.snapshot().toString().contains("\"status\":\"completed\"") }
        assertContains(run.snapshot().toString(), "\"name\":\"create_purchase_order\",\"outcome\":\"Rejected\"")
        assertContains(model.toolResults().joinToString(), "a human declined the order")
        assertEquals(false, model.toolResults().any { it.contains("Purchase order created") })
    }

    @Test
    fun `the same order asked again in a new run has the same key`() = testApplication {
        val store = RunStore()
        val orders = List(2) {
            val model = offlineModel("order chicken") as FakeModel
            val run = store.start("order chicken") { reactAgent(model) }
            pollUntil("the run awaits approval") { run.pendingApprovalIds().size == 1 }
            assertEquals(true, store.decide(run.id, run.pendingApprovalIds().single(), true))
            pollUntil("the run completes") { run.snapshot().toString().contains("\"status\":\"completed\"") }
            model.toolResults().single { it.contains("Purchase order created") }
        }
        assertContains(orders.first(), "(key taipei-1:chicken:")
        assertEquals(orders.first(), orders.last())
    }

    @Test
    fun `an out-of-range quantity is denied without asking a human`() = testApplication {
        val store = RunStore()
        val model = FakeModel.ofSteps(
            FakeStep.toolCall(
                "create_purchase_order",
                buildJsonObject {
                    put("storeId", "taipei-1")
                    put("item", "chicken")
                    put("quantity", 0)
                },
            ),
            FakeStep.reply("Done."),
        )
        val run = store.start("order chicken") { reactAgent(model) }
        pollUntil("the run completes") { run.snapshot().toString().contains("\"status\":\"completed\"") }
        val snapshot = run.snapshot().toString()
        assertContains(snapshot, "\"status\":\"completed\"")
        assertContains(model.toolResults().joinToString(), "quantity must be between 1 and 500")
        assertEquals(false, snapshot.contains("approval_required"))
        assertEquals(false, model.toolResults().any { it.contains("Purchase order created") })
    }

    @Test
    fun `index page serves the chat ui`() = testApplication {
        application { reactChatModule(allowedHosts = TEST_HOSTS) }
        val http = localClient()
        val body = http.get("/").bodyAsText()
        assertContains(body, "Kait ReAct Chat")
        assertContains(body, "Middle state")
        assertContains(body, "Human approval required")
    }

    @Test
    fun `approval endpoint rejects a missing or wrong token`() = testApplication {
        val store = RunStore()
        application { reactChatModule(store, TEST_HOSTS) }
        val http = localClient()
        val run = store.start("order chicken") { reactAgent(offlineModel(it)) }
        pollUntil("the run awaits approval") { run.snapshot().toString().contains("awaiting_approval") }
        assertContains(run.snapshot().toString(), "awaiting_approval")
        assertEquals(false, run.snapshot().toString().contains(run.approvalToken))
        val approvalId = run.pendingApprovalIds().single()

        val missing = http.post("/runs/${run.id}/approvals/$approvalId") {
            contentType(ContentType.Application.Json)
            setBody("""{"approved":true}""")
        }
        assertEquals(403, missing.status.value)
        val wrong = http.post("/runs/${run.id}/approvals/$approvalId") {
            contentType(ContentType.Application.Json)
            header(APPROVAL_TOKEN_HEADER, newApprovalToken())
            setBody("""{"approved":true}""")
        }
        assertEquals(403, wrong.status.value)
        val unknownRun = http.post("/runs/not-a-run/approvals/$approvalId") {
            contentType(ContentType.Application.Json)
            header(APPROVAL_TOKEN_HEADER, run.approvalToken)
            setBody("""{"approved":true}""")
        }
        assertEquals(403, unknownRun.status.value)
        assertContains(run.snapshot().toString(), "awaiting_approval")
        assertEquals(false, run.snapshot().toString().contains("Purchase order created"))

        val denied = http.post("/runs/${run.id}/approvals/$approvalId") {
            contentType(ContentType.Application.Json)
            header(APPROVAL_TOKEN_HEADER, run.approvalToken)
            setBody("""{"approved":false}""")
        }
        assertEquals(200, denied.status.value)
    }

    @Test
    fun `finished runs are evicted from the store`() = testApplication {
        val store = RunStore(finishedRetention = Duration.ZERO)
        val run = store.start("hello") { reactAgent(offlineModel(it)) }
        pollUntil("the run is evicted") { store.get(run.id) == null }
        assertContains(run.snapshot().toString(), "\"status\":\"completed\"")
        assertNull(store.get(run.id))
    }

    @Test
    fun `a failed run does not send the raw exception message`() = testApplication {
        val store = RunStore()
        val model = FakeModel.ofSteps(FakeStep.error(IllegalStateException("db password is hunter2")))
        val run = store.start("hello") { reactAgent(model) }
        pollUntil("the run fails") { run.snapshot().toString().contains("\"status\":\"failed\"") }
        val snapshot = run.snapshot().toString()
        assertContains(snapshot, "\"status\":\"failed\"")
        assertContains(snapshot, "The run failed.")
        assertEquals(false, snapshot.contains("hunter2"))
    }

    @Test
    fun `a slow subscriber still receives every event and the last one`() = runBlocking {
        val run = RunState("r", "m")
        val received = async(Dispatchers.Default) { run.events().onEach { delay(1) }.toList() }
        delay(100)
        repeat(1_000) { run.record(step("token", "text" to "t$it")) }
        run.record(step("completed"))
        val events = withTimeout(30_000) { received.await() }
        assertEquals(1_001, events.size)
        assertEquals("completed", events.last()["type"]?.jsonPrimitive?.content)
    }

    @Test
    fun `a client that reconnects replays the stream from any index`() = testApplication {
        val store = RunStore()
        application { reactChatModule(store, TEST_HOSTS) }
        val http = localClient()
        val run = store.start("hello") { reactAgent(offlineModel(it)) }
        pollUntil("the run completes") { run.snapshot().toString().contains("\"status\":\"completed\"") }
        val all = http.get("/runs/${run.id}/events").bodyAsText()
        assertContains(all, "id: 0\ndata: {\"type\":\"run_started\"")
        assertContains(all, "\"type\":\"completed\"")
        val tail = http.get("/runs/${run.id}/events?from=1").bodyAsText()
        assertEquals(false, tail.contains("run_started"))
        assertContains(tail, "id: 1\n")
        assertContains(tail, "\"type\":\"completed\"")
    }

    @Test
    fun `tokens past the event cap are not logged but stay in the answer`() = runBlocking {
        val run = RunState("r", "m", maxEvents = 3)
        repeat(10) { run.record(step("token", "text" to "$it")) }
        run.record(step("completed"))
        val types = withTimeout(5_000) { run.events().toList() }.map { it["type"]?.jsonPrimitive?.content }
        assertEquals(listOf("token", "token", "token", "tokens_truncated", "completed"), types)
        assertContains(run.snapshot().toString(), "\"answer\":\"0123456789\"")
    }

    @Test
    fun `orders in one step wait for approval one at a time, in the order the model asked`() = testApplication {
        val store = RunStore()
        val calls = AtomicInteger()
        fun order(item: String) = buildJsonObject {
            put("storeId", "taipei-1")
            put("item", item)
            put("quantity", 5)
        }
        val model = FakeModel { _ ->
            if (calls.getAndIncrement() == 0) {
                ModelResponse(Message.Assistant("", listOf(
                    ToolCall("call-a", "create_purchase_order", order("rice")),
                    ToolCall("call-b", "create_purchase_order", order("eggs")),
                )))
            } else {
                ModelResponse(Message.Assistant("Done."))
            }
        }
        val run = store.start("order rice and eggs") { reactAgent(model) }
        pollUntil("the first order waits for approval") { run.pendingApprovalIds().size == 1 }
        val first = run.pendingApprovalIds().single()
        assertContains(run.snapshot().toString(), "\"waitingFor\":\"human approval\"")
        assertEquals(true, store.decide(run.id, first, true))
        pollUntil("the second order waits only after the first was decided") {
            run.pendingApprovalIds().let { it.size == 1 && it.single() != first }
        }
        assertEquals("awaiting_approval", run.snapshot()["status"]?.jsonPrimitive?.content)
        val second = run.pendingApprovalIds().single()
        assertEquals(true, store.decide(run.id, second, false))
        pollUntil("the run completes") { run.snapshot().toString().contains("\"status\":\"completed\"") }
        val results = model.toolResults()
        assertEquals(1, results.count { it.contains("Purchase order created") })
        assertEquals(1, results.count { it.contains("a human declined the order") })
    }

    @Test
    fun `a decision racing the approval timeout is reported as it was applied`() = runBlocking {
        val store = RunStore(approvalTimeout = 50.milliseconds)
        val run = store.start("hello") { reactAgent(offlineModel(it)) }
        pollUntil("the run completes") { run.snapshot().toString().contains("\"status\":\"completed\"") }
        val outcome = async(Dispatchers.Default) {
            store.awaitApproval(run.id, PurchaseOrderInput("taipei-1", "chicken", 1))
        }
        val approvalId = pollFor("an approval request") { run.pendingApprovalIds().firstOrNull() }
        // Holding the run's lock parks the timed-out wait just before it records its result,
        // which is the moment a late human decision used to slip in.
        val accepted = synchronized(run) {
            Thread.sleep(300)
            store.decide(run.id, approvalId, true)
        }
        assertEquals(accepted, outcome.await(), "the reply to the human must match the outcome")
    }

    @Test
    fun `deciding after the approval timed out gets 409`() = testApplication {
        val store = RunStore(approvalTimeout = 50.milliseconds)
        application { reactChatModule(store, TEST_HOSTS) }
        val http = localClient()
        val model = offlineModel("order chicken") as FakeModel
        val run = store.start("order chicken") { reactAgent(model) }
        val approvalId = pollFor("an approval request") {
            run.snapshot()["steps"]!!.jsonArray.firstNotNullOfOrNull {
                it.jsonObject["approval"]?.jsonObject?.get("approvalId")?.jsonPrimitive?.content
            }
        }
        pollUntil("the run completes") { run.snapshot().toString().contains("\"status\":\"completed\"") }
        val late = http.post("/runs/${run.id}/approvals/$approvalId") {
            contentType(ContentType.Application.Json)
            header(APPROVAL_TOKEN_HEADER, run.approvalToken)
            setBody("""{"approved":true}""")
        }
        assertEquals(409, late.status.value)
        assertContains(run.snapshot().toString(), "\"approved\":false")
        assertContains(model.toolResults().joinToString(), "a human declined the order")
    }

    @Test
    fun `tool results reach the browser only as a short summary`() = testApplication {
        val store = RunStore()
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("get_sales", buildJsonObject { put("storeId", "taipei-1") }),
            FakeStep.reply("Done."),
        )
        val run = store.start("check sales") { reactAgent(model) }
        pollUntil("the run completes") { run.snapshot().toString().contains("\"status\":\"completed\"") }
        val result = model.toolResults().single()
        assertContains(result, "sales up 18%")
        val finished = run.snapshot()["steps"]!!.jsonArray.map { it.jsonObject }
            .single { it["type"]?.jsonPrimitive?.content == "tool_finished" }
        assertEquals(setOf("type", "id", "name", "outcome", "isError", "resultChars"), finished.keys)
        assertEquals(result.length.toString(), finished["resultChars"]?.jsonPrimitive?.content)
        assertEquals(false, run.snapshot().toString().contains("sales up 18%"))
    }

    @Test
    fun `requests with another Host header are refused`() = testApplication {
        application { reactChatModule(RunStore(), localHosts(8080)) }
        for (host in listOf("localhost:8080", "127.0.0.1:8080", "[::1]:8080", "LOCALHOST:8080")) {
            assertEquals(200, client.get("/") { header(HttpHeaders.Host, host) }.status.value, host)
        }
        assertEquals(403, client.get("/").status.value, "no Host header")
        for (host in listOf("rebind.example:8080", "localhost:9999", "localhost")) {
            assertEquals(403, client.get("/") { header(HttpHeaders.Host, host) }.status.value, host)
            val chat = client.post("/chat") {
                header(HttpHeaders.Host, host)
                contentType(ContentType.Application.Json)
                setBody("""{"message":"order chicken"}""")
            }
            assertEquals(403, chat.status.value, host)
        }
    }

    @Test
    fun `ALLOWED_HOSTS replaces the default host list`() {
        assertEquals(setOf("localhost:8080", "127.0.0.1:8080", "[::1]:8080"), allowedHosts(8080, override = null))
        assertEquals(setOf("demo.internal:8080", "10.0.0.5:8080"), allowedHosts(8080, override = " demo.internal:8080, 10.0.0.5:8080 ,"))
    }

    @Test
    fun `runs share one OpenAI model and the app closes it on shutdown`() {
        val models = ModelSource { name -> if (name == "OPENAI_API_KEY") "sk-test" else null }
        assertSame(models.modelFor("check sales"), models.modelFor("order chicken"))
        testApplication {
            application { reactChatModule(RunStore(), TEST_HOSTS, models) }
            startApplication()
            assertEquals(false, models.isClosed)
        }
        assertEquals(true, models.isClosed)
        val offline = ModelSource { null }
        assertEquals("fake", offline.modelFor("hello").providerKind)
    }
}
