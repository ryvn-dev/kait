package dev.ryvn.kait.examples.reactchat

import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import io.ktor.client.request.get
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class ReactChatTest {

    @Test
    fun `chat streams tokens and middle state steps`() = testApplication {
        application { reactChatModule() }
        val body = client.post("/chat") {
            contentType(ContentType.Application.Json)
            setBody("""{"message":"hello"}""")
        }.bodyAsText()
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
        val decided = client.post("/runs/$runId/approval") {
            contentType(ContentType.Application.Json)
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
}
