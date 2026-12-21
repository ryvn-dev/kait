@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeStringUtf8
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val MIB = 1024 * 1024

class RequestSizeLimitTest {
    private val model = FakeModel.scripted("ok")

    private fun ApplicationTestBuilder.chatApp(maxBytes: Long? = null, maxChars: Int? = null) {
        application {
            install(Kait) {
                principalId = { call -> call.request.headers["X-User"] }
                heartbeatInterval = null
                maxBytes?.let { maxRequestBytes = it }
                maxChars?.let { maxMessageChars = it }
            }
            routing {
                kaitAgent(createAgent { this.model = this@RequestSizeLimitTest.model }, "/chat")
                kaitTurns(
                    createAgent<Unit> {
                        this.model = this@RequestSizeLimitTest.model
                        executionStore = InMemoryExecutionStore()
                    },
                    context = { },
                )
            }
        }
    }

    private fun chatBody(messageChars: Int): String = """{"message":"${"a".repeat(messageChars)}"}"""

    private suspend fun assertTooLarge(response: HttpResponse) {
        assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
        val error = Json.parseToJsonElement(response.bodyAsText()).jsonObject.getValue("error").jsonObject
        assertEquals("payload_too_large", error.getValue("type").jsonPrimitive.content)
        assertEquals("KAIT-E141", error.getValue("code").jsonPrimitive.content)
        assertEquals("false", error.getValue("retryable").jsonPrimitive.content)
    }

    @Test
    fun `a chat body over the default 1 MiB is answered 413 with KAIT-E141 and nothing runs`() = testApplication {
        chatApp()

        for (path in listOf("/chat", "/chat/stream")) {
            val response = client.post(path) {
                header("X-User", "alice")
                contentType(ContentType.Application.Json)
                setBody(chatBody(MIB))
            }
            assertTooLarge(response)
        }
        assertEquals(0, model.requests.size)
    }

    @Test
    fun `a body sent without a length is cut off at the limit while it is read`() = testApplication {
        chatApp()

        val response = client.post("/chat") {
            header("X-User", "alice")
            contentType(ContentType.Application.Json)
            setBody(
                object : OutgoingContent.WriteChannelContent() {
                    override val contentType: ContentType = ContentType.Application.Json
                    override suspend fun writeTo(channel: ByteWriteChannel) {
                        channel.writeStringUtf8("{\"message\":\"")
                        repeat(2 * MIB / 1024) { channel.writeStringUtf8("b".repeat(1024)) }
                        channel.writeStringUtf8("\"}")
                    }
                },
            )
        }

        assertTooLarge(response)
        assertEquals(0, model.requests.size)
    }

    @Test
    fun `a message over the default 100000 characters is answered 413 naming the field`() = testApplication {
        chatApp()

        val response = client.post("/chat") {
            header("X-User", "alice")
            contentType(ContentType.Application.Json)
            setBody(chatBody(100_001))
        }

        assertTooLarge(response)
        assertTrue("\"message\"" in response.bodyAsText())
        assertEquals(0, model.requests.size)
    }

    @Test
    fun `a message at the limit runs`() = testApplication {
        chatApp()

        val response = client.post("/chat") {
            header("X-User", "alice")
            contentType(ContentType.Application.Json)
            setBody(chatBody(100_000))
        }

        assertEquals(HttpStatusCode.OK, response.status)
    }

    @Test
    fun `the limits are settings, and a body or message just over them is refused`() = testApplication {
        chatApp(maxBytes = 64, maxChars = 10)

        val atLimit = """{"message":"${"a".repeat(10)}"}"""
        assertEquals(HttpStatusCode.OK, client.post("/chat") { header("X-User", "alice"); contentType(ContentType.Application.Json); setBody(atLimit) }.status)
        assertTooLarge(client.post("/chat") { header("X-User", "alice"); contentType(ContentType.Application.Json); setBody(chatBody(11)) })
        assertTooLarge(client.post("/chat") { header("X-User", "alice"); contentType(ContentType.Application.Json); setBody(chatBody(10) + " ".repeat(64)) })
        assertEquals(1, model.requests.size)
    }

    @Test
    fun `a limit below 1 fails at install`() {
        for (configure in listOf<KaitConfig.() -> Unit>({ maxRequestBytes = 0 }, { maxMessageChars = 0 })) {
            val error = runCatching {
                testApplication {
                    application { install(Kait) { principalId = { "alice" }; configure() } }
                    startApplication()
                }
            }.exceptionOrNull()
            assertTrue(error is KaitConfigurationException && "at least 1" in error.message.orEmpty(), error.toString())
        }
    }

    @Test
    fun `a turn start and a decision over the limit are answered 413`() = testApplication {
        chatApp()

        val start = client.post("/turns/r1") {
            header("X-User", "alice")
            contentType(ContentType.Application.Json)
            setBody(chatBody(MIB))
        }
        assertTooLarge(start)
        val decision = client.post("/turns/r1/decisions") {
            header("X-User", "alice")
            contentType(ContentType.Application.Json)
            setBody("""{"approvalId":"a1","decision":"reject","message":"${"m".repeat(MIB)}"}""")
        }
        assertTooLarge(decision)
    }
}
