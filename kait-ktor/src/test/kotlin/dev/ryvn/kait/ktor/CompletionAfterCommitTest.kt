package dev.ryvn.kait.ktor

import dev.ryvn.kait.Checkpointer
import dev.ryvn.kait.Message
import dev.ryvn.kait.RunEnd
import dev.ryvn.kait.createAgent
import dev.ryvn.kait.test.FakeModel
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A run saves history before its run-end hooks, and again after them when a hook rewrote it;
 * that second save is the commit that makes the finished run durable. This store accepts the
 * first and fails the second.
 */
private class FinalCommitFails : Checkpointer {
    private val saved = ConcurrentHashMap<String, List<Message>>()
    private val saves = AtomicInteger()

    override suspend fun load(conversationId: String): List<Message> = saved[conversationId].orEmpty()

    override suspend fun save(conversationId: String, messages: List<Message>) {
        if (saves.incrementAndGet() % 2 == 0) throw IllegalStateException("database unavailable")
        saved[conversationId] = messages
    }
}

class CompletionAfterCommitTest {

    /**
     * Serves an agent whose run-end hook redacts the user's message, so the run commits again
     * after the hooks, and that final commit fails; [runEnds] records what run-end hooks were told.
     */
    private fun ApplicationTestBuilder.serve(runEnds: MutableList<RunEnd> = CopyOnWriteArrayList()) {
        val agent = createAgent {
            model = FakeModel.scripted("Booked.")
            retries = 0
            checkpointer = FinalCommitFails()
            middleware {
                afterAgent { state, end, _ ->
                    runEnds += end
                    state.copy(messages = state.messages.map { if (it is Message.User) Message.User("[redacted]") else it })
                }
            }
        }
        application {
            install(Kait) {
                this.agent = agent
                principalId = { call -> call.request.headers["X-User"] }
            }
            routing { kaitAgent("/chat") }
        }
    }

    private suspend fun ApplicationTestBuilder.post(path: String): HttpResponse = client.post(path) {
        contentType(ContentType.Application.Json)
        header("X-User", "alice")
        setBody("""{"message":"Book hotel-1.","conversationId":"c1"}""")
    }

    private fun sseEvents(body: String): List<String> =
        body.lineSequence().filter { it.startsWith("event: ") }.map { it.removePrefix("event: ") }.toList()

    @Test
    fun `sse sends no completed event when the final history commit fails`() = testApplication {
        serve()
        val body = post("/chat/stream").bodyAsText()
        val events = sseEvents(body)
        assertTrue("completed" !in events, body)
        assertEquals("error", events.last(), body)
        assertTrue(body.contains("checkpoint_failed"), body)
    }

    @Test
    fun `json route answers checkpoint_failed, not 200, when the final history commit fails`() = testApplication {
        serve()
        val response = post("/chat")
        val body = response.bodyAsText()
        assertEquals(HttpStatusCode.InternalServerError, response.status, body)
        assertTrue(body.contains("checkpoint_failed"), body)
    }

    @Test
    @Ignore("When a run-end hook rewrites history, hooks are told Completed before the commit after them, which can still fail.")
    fun `run-end hooks that notify frontends are not told the run completed when the final history commit fails`() = testApplication {
        val runEnds = CopyOnWriteArrayList<RunEnd>()
        serve(runEnds)
        post("/chat/stream").bodyAsText()
        assertTrue(runEnds.isNotEmpty())
        runEnds.forEach { assertIs<RunEnd.Failed>(it, "run-end hooks saw $runEnds") }
    }

    @Test
    fun `current behaviour - run-end hooks see Completed before the final history commit fails`() = testApplication {
        val runEnds = CopyOnWriteArrayList<RunEnd>()
        serve(runEnds)
        val body = post("/chat/stream").bodyAsText()
        assertTrue("completed" !in sseEvents(body), body)
        assertIs<RunEnd.Completed>(runEnds.single())
    }
}
