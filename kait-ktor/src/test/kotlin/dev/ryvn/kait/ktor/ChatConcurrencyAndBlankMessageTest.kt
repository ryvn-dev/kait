@file:OptIn(dev.ryvn.kait.ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelChunk
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.readUTF8Line
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeoutOrNull

class ChatConcurrencyAndBlankMessageTest {

    private fun ApplicationTestBuilder.installChat(agent: SimpleAgent) {
        application {
            install(Kait) {
                this.agent = agent
                principalId = { call -> call.request.headers["X-User"] }
            }
            routing { kaitAgent("/chat") }
        }
    }

    private suspend fun ApplicationTestBuilder.postChat(body: String, path: String = "/chat") =
        client.post(path) {
            contentType(ContentType.Application.Json)
            header("X-User", "alice")
            setBody(body)
        }

    @Test
    fun `two concurrent requests on one conversation id serialize and both keep history`() =
        testApplication {
            val inFlight = AtomicInteger(0)
            val maxInFlight = AtomicInteger(0)
            val model = FakeModel { request ->
                val now = inFlight.incrementAndGet()
                maxInFlight.updateAndGet { maxOf(it, now) }
                delay(100)
                inFlight.decrementAndGet()
                val users = request.messages.filterIsInstance<Message.User>()
                    .joinToString("|") { it.text }
                ModelResponse(Message.Assistant(users))
            }
            installChat(
                createAgent {
                    this.model = model
                    checkpointer = InMemoryCheckpointer()
                    maxRetries = 0
                },
            )
            val (firstResponse, secondResponse) = coroutineScope {
                val first = async {
                    postChat("""{"message":"first","conversationId":"c1"}""")
                }
                val second = async {
                    postChat("""{"message":"second","conversationId":"c1"}""")
                }
                first.await() to second.await()
            }
            assertEquals(HttpStatusCode.OK, firstResponse.status)
            assertEquals(HttpStatusCode.OK, secondResponse.status)
            assertEquals(1, maxInFlight.get())
            val third = postChat("""{"message":"third","conversationId":"c1"}""")
            val thirdBody = third.bodyAsText()
            assertTrue(thirdBody.contains("first"), thirdBody)
            assertTrue(thirdBody.contains("second"), thirdBody)
            assertTrue(thirdBody.contains("third"), thirdBody)
        }

    @Test
    fun `streaming client that stops reading after the first event cancels the model stream`() =
        testApplication {
            val cancelled = AtomicBoolean(false)
            val model = object : ChatModel {
                override suspend fun complete(request: ModelRequest): ModelResponse =
                    ModelResponse(Message.Assistant("unused"))

                override fun stream(request: ModelRequest): Flow<ModelChunk> = flow {
                    try {
                        emit(ModelChunk(textDelta = "first"))
                        delay(10_000)
                        emit(ModelChunk(textDelta = "never"))
                    } catch (e: CancellationException) {
                        cancelled.set(true)
                        throw e
                    }
                }
            }
            installChat(
                createAgent {
                    this.model = model
                    maxRetries = 0
                },
            )
            var firstEvent = ""
            client.preparePost("/chat/stream") {
                contentType(ContentType.Application.Json)
                header("X-User", "alice")
                setBody("""{"message":"Hi"}""")
            }.execute { response ->
                assertEquals(HttpStatusCode.OK, response.status)
                val channel = response.bodyAsChannel()
                while (!firstEvent.contains("first")) {
                    val line = withTimeoutOrNull(5_000) { channel.readUTF8Line() }
                        ?: break
                    firstEvent += line + "\n"
                }
                channel.cancel(null)
            }
            assertTrue(firstEvent.contains("event: token"), firstEvent)
            assertTrue(firstEvent.contains("first"), firstEvent)
            val sawCancellation = withTimeoutOrNull(5_000) {
                while (!cancelled.get()) delay(20)
                true
            }
            assertEquals(true, sawCancellation)
        }

    @Test
    fun `empty message is 400 with the blank message error`() = testApplication {
        installChat(createAgent { model = FakeModel.scripted("hello") })
        val response = postChat("""{"message":""}""")
        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertEquals(
            "{\"error\":{\"type\":\"bad_request\",\"message\":\"Field \\\"message\\\" " +
                "must not be blank. Send a non-empty message.\",\"retryable\":false," +
                "\"code\":null}}",
            response.bodyAsText(),
        )
    }

    @Test
    fun `whitespace only message is 400 with the blank message error`() = testApplication {
        installChat(createAgent { model = FakeModel.scripted("hello") })
        val response = postChat("{\"message\":\" \\t\\n \"}")
        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertEquals(
            "{\"error\":{\"type\":\"bad_request\",\"message\":\"Field \\\"message\\\" " +
                "must not be blank. Send a non-empty message.\",\"retryable\":false," +
                "\"code\":null}}",
            response.bodyAsText(),
        )
    }
}
