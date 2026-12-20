package dev.ryvn.kait.ktor

import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.Usage
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RunUsageWireTest {

    private fun agent(usage: Usage?): SimpleAgent = createAgent {
        model = FakeModel { ModelResponse(Message.Assistant("Hello."), usage, FinishReason.Stop) }
        maxRetries = 0
    }

    private suspend fun ApplicationTestBuilder.post(path: String): String = client.post(path) {
        contentType(ContentType.Application.Json)
        header("X-User", "alice")
        setBody("""{"message":"Hi"}""")
    }.bodyAsText()

    private fun ApplicationTestBuilder.serve(agent: SimpleAgent) = application {
        install(Kait) {
            this.agent = agent
            principalId = { call -> call.request.headers["X-User"] }
        }
        routing { kaitAgent("/chat") }
    }

    private fun completedData(sse: String): String =
        sse.substringAfter("event: completed\ndata: ").substringBefore("\n")

    @Test
    fun `a run that recorded no tokens sends null usage on POST and SSE`() = testApplication {
        serve(agent(usage = null))
        val json = post("/chat")
        assertTrue(json.contains(""""usage":null"""), json)
        assertNull(kaitJson.decodeFromString<ChatResponse>(json).usage)
        val completed = completedData(post("/chat/stream"))
        assertTrue(completed.contains(""""usage":null"""), completed)
        assertNull(kaitJson.decodeFromString<ChatResponse>(completed).usage)
    }

    @Test
    fun `a run that recorded tokens sends them on POST and SSE`() = testApplication {
        serve(agent(usage = Usage(7, 2)))
        assertEquals(Usage(7, 2), kaitJson.decodeFromString<ChatResponse>(post("/chat")).usage)
        val completed = completedData(post("/chat/stream"))
        assertEquals(Usage(7, 2), kaitJson.decodeFromString<ChatResponse>(completed).usage)
    }
}
