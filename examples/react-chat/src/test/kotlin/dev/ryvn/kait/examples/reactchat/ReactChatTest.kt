package dev.ryvn.kait.examples.reactchat

import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class ReactChatTest {

    @Test
    fun `chat streams tokens and middle state steps`() = testApplication {
        val store = RunStore()
        application { reactChatModule(store) }
        val response = client.post("/chat") {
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
        application { reactChatModule(store) }
        val chat = CoroutineScope(Dispatchers.Default).async {
            client.post("/chat") {
                contentType(ContentType.Application.Json)
                setBody("""{"message":"check sales and order more chicken"}""")
            }.bodyAsText()
        }
        var run: RunState? = null
        repeat(200) {
            run = store.latest()
            if (run?.snapshot()?.toString()?.contains("awaiting_approval") == true) return@repeat
            Thread.sleep(25)
        }
        assertNotNull(run)
        val runId = run!!.id
        val snapshot = client.get("/runs/$runId").bodyAsText()
        assertContains(snapshot, "\"status\":\"awaiting_approval\"")
        assertContains(snapshot, "create_purchase_order")
        assertContains(snapshot, "\"inspect\"")
        assertContains(snapshot, "\"where\":\"write tool allow check\"")
        assertContains(snapshot, "\"waitingFor\":\"human approval\"")
        assertContains(snapshot, "\"toolCalls\":2")
        val decided = client.post("/runs/$runId/approval") {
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
        assertContains(body, "Purchase order created")
        assertContains(body, "\"type\":\"completed\"")
        val final = client.get("/runs/$runId").bodyAsText()
        assertContains(final, "\"status\":\"completed\"")
        assertContains(final, "\"where\":\"finished\"")
        assertContains(final, "\"modelCalls\":3")
    }

    @Test
    fun `denied approval never executes the write`() = testApplication {
        val store = RunStore()
        val run = store.start("order chicken") { reactAgent(offlineModel(it)) }
        repeat(200) {
            if (run.snapshot().toString().contains("awaiting_approval")) return@repeat
            Thread.sleep(25)
        }
        assertContains(run.snapshot().toString(), "awaiting_approval")
        assertEquals(true, store.decide(run.id, false))
        repeat(200) {
            if (run.snapshot().toString().contains("\"status\":\"completed\"")) return@repeat
            Thread.sleep(25)
        }
        val snapshot = run.snapshot().toString()
        assertContains(snapshot, "\"status\":\"completed\"")
        assertContains(snapshot, "a human declined the order")
        assertEquals(false, snapshot.contains("Purchase order created"))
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
                    put("requestId", "r-0")
                },
            ),
            FakeStep.reply("Done."),
        )
        val run = store.start("order chicken") { reactAgent(model) }
        repeat(200) {
            if (run.snapshot().toString().contains("\"status\":\"completed\"")) return@repeat
            Thread.sleep(25)
        }
        val snapshot = run.snapshot().toString()
        assertContains(snapshot, "\"status\":\"completed\"")
        assertContains(snapshot, "quantity must be between 1 and 500")
        assertEquals(false, snapshot.contains("approval_required"))
        assertEquals(false, snapshot.contains("Purchase order created"))
    }

    @Test
    fun `index page serves the chat ui`() = testApplication {
        application { reactChatModule() }
        val body = client.get("/").bodyAsText()
        assertContains(body, "Kait ReAct Chat")
        assertContains(body, "Middle state")
        assertContains(body, "Human approval required")
    }

    @Test
    fun `approval endpoint rejects a missing or wrong token`() = testApplication {
        val store = RunStore()
        application { reactChatModule(store) }
        val run = store.start("order chicken") { reactAgent(offlineModel(it)) }
        repeat(200) {
            if (run.snapshot().toString().contains("awaiting_approval")) return@repeat
            Thread.sleep(25)
        }
        assertContains(run.snapshot().toString(), "awaiting_approval")
        assertEquals(false, run.snapshot().toString().contains(run.approvalToken))

        val missing = client.post("/runs/${run.id}/approval") {
            contentType(ContentType.Application.Json)
            setBody("""{"approved":true}""")
        }
        assertEquals(403, missing.status.value)
        val wrong = client.post("/runs/${run.id}/approval") {
            contentType(ContentType.Application.Json)
            header(APPROVAL_TOKEN_HEADER, newApprovalToken())
            setBody("""{"approved":true}""")
        }
        assertEquals(403, wrong.status.value)
        val unknownRun = client.post("/runs/not-a-run/approval") {
            contentType(ContentType.Application.Json)
            header(APPROVAL_TOKEN_HEADER, run.approvalToken)
            setBody("""{"approved":true}""")
        }
        assertEquals(403, unknownRun.status.value)
        assertContains(run.snapshot().toString(), "awaiting_approval")
        assertEquals(false, run.snapshot().toString().contains("Purchase order created"))

        val denied = client.post("/runs/${run.id}/approval") {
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
        repeat(200) {
            if (store.get(run.id) == null) return@repeat
            Thread.sleep(25)
        }
        assertContains(run.snapshot().toString(), "\"status\":\"completed\"")
        assertNull(store.get(run.id))
    }

    @Test
    fun `a failed run does not send the raw exception message`() = testApplication {
        val store = RunStore()
        val model = FakeModel.ofSteps(FakeStep.error(IllegalStateException("db password is hunter2")))
        val run = store.start("hello") { reactAgent(model) }
        repeat(200) {
            if (run.snapshot().toString().contains("\"status\":\"failed\"")) return@repeat
            Thread.sleep(25)
        }
        val snapshot = run.snapshot().toString()
        assertContains(snapshot, "\"status\":\"failed\"")
        assertContains(snapshot, "The run failed.")
        assertEquals(false, snapshot.contains("hunter2"))
    }
}
