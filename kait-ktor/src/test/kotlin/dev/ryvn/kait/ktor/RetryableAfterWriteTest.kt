@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.MaxStepsExceededException
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.RateLimitException
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.WriteRepeat
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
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
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Serializable
private data class Post(val post: String)

class RetryableAfterWriteTest {
    private fun ApplicationTestBuilder.serve(tool: String, publish: (Post) -> String = { "published ${it.post}" }) {
        application {
            install(Kait) {
                agent = createAgent {
                    model = FakeModel.ofSteps(
                        FakeStep.toolCall(tool, buildJsonObject { put("post", "p1") }),
                        FakeStep.error(RateLimitException()),
                    )
                    maxRetries = 0
                    tools {
                        writeTool<Post>(
                            "publish", "Publish a post",
                            allow = { _, _ -> ToolDecision.Allow },
                            repeat = WriteRepeat.NewWrite,
                        ) { input, _, _ -> publish(input) }
                        readTool<Post>("preview", "Preview a post") { input, _ -> "preview of ${input.post}" }
                    }
                }
                principalId = { call -> call.request.headers["X-User"] }
            }
            routing { kaitAgent("/chat") }
        }
    }

    private suspend fun ApplicationTestBuilder.error(path: String): JsonObject {
        val body = client.post(path) {
            contentType(ContentType.Application.Json)
            header("X-User", "alice")
            setBody("""{"message":"publish p1"}""")
        }.bodyAsText()
        val json = if (path.endsWith("/stream")) {
            body.substringAfter("event: error\ndata: ").substringBefore("\n")
        } else {
            body
        }
        return Json.parseToJsonElement(json).jsonObject.getValue("error").jsonObject
    }

    @Test
    fun `the stream route does not mark a failure retryable after a write ran`() = testApplication {
        serve("publish")

        val error = error("/chat/stream")

        assertEquals("rate_limited", error.getValue("type").jsonPrimitive.content)
        assertEquals("KAIT-E302", error.getValue("code").jsonPrimitive.content)
        assertFalse(error.getValue("retryable").jsonPrimitive.boolean)
    }

    private fun refusesRetryAfter(path: String, failure: Exception) = testApplication {
        var called = 0
        serve("publish") {
            called++
            throw failure
        }

        val error = error(path)

        assertEquals("rate_limited", error.getValue("type").jsonPrimitive.content)
        assertFalse(error.getValue("retryable").jsonPrimitive.boolean)
        assertEquals(1, called)
    }

    @Test
    fun `the JSON route does not mark a failure retryable after a write whose outcome is unknown`() =
        refusesRetryAfter("/chat", IOException("read timed out after the post went out"))

    @Test
    fun `the stream route does not mark a failure retryable after a write whose outcome is unknown`() =
        refusesRetryAfter("/chat/stream", IOException("read timed out after the post went out"))

    @Test
    fun `the JSON route does not mark a failure retryable after a write that failed`() =
        refusesRetryAfter("/chat", ToolException("publish", "the post was refused"))

    @Test
    fun `a failure after only a read tool ran stays retryable`() = testApplication {
        serve("preview")

        val error = error("/chat")

        assertEquals("rate_limited", error.getValue("type").jsonPrimitive.content)
        assertTrue(error.getValue("retryable").jsonPrimitive.boolean)
    }

    @Test
    fun `a failure that was never retryable still says a write ran when one did`() {
        for (error in listOf(ToolException("t", "boom"), ProviderException(400, "bad"), MaxStepsExceededException(3))) {
            val (before, plain) = kaitHttpError(error)
            val (after, written) = kaitHttpError(error, afterWrite = true)

            assertEquals(before, after, error.toString())
            assertEquals(plain.error.type, written.error.type)
            assertEquals(plain.error.code, written.error.code)
            assertFalse(written.error.retryable)
            assertTrue("A write tool already ran" in written.error.message, written.error.message)
        }
    }

    @Test
    fun `the mapping after a write keeps the status, type and code and clears only retryable`() {
        val (before, plain) = kaitHttpError(RateLimitException())
        val (after, written) = kaitHttpError(RateLimitException(), afterWrite = true)

        assertEquals(before, after)
        assertEquals(plain.error.type, written.error.type)
        assertEquals(plain.error.code, written.error.code)
        assertTrue(plain.error.retryable)
        assertFalse(written.error.retryable)
        assertTrue("write" in written.error.message, written.error.message)
        assertEquals(kaitHttpError(ToolException("t", "boom")).first, kaitHttpError(ToolException("t", "boom"), afterWrite = true).first)
    }
}
