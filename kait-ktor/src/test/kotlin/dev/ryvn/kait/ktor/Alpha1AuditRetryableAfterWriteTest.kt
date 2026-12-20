@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RateLimitException
import dev.ryvn.kait.RepeatIsNewWrite
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals

@Serializable
private data class PublishPost(val post: String)

class Alpha1AuditRetryableAfterWriteTest {

    @Test
    fun `P1-04 a client that retries only retryable errors never repeats a write that already ran`() = testApplication {
        val publishes = CopyOnWriteArrayList<String>()
        val publish = FakeStep.toolCall("publish", buildJsonObject { put("post", "p1") })
        application {
            install(Kait) {
                agent = createAgent {
                    model = FakeModel.ofSteps(
                        publish, FakeStep.error(RateLimitException()),
                        publish, FakeStep.error(RateLimitException()),
                    )
                    maxRetries = 0
                    tools {
                        writeTool<PublishPost>(
                            "publish", "Publish a post",
                            allow = { _, _ -> ToolDecision.Allow },
                            idempotencyKey = RepeatIsNewWrite,
                        ) { input, _, key ->
                            publishes += key
                            "published ${input.post}"
                        }
                    }
                }
                principalId = { call -> call.request.headers["X-User"] }
            }
            routing { kaitAgent("/chat") }
        }

        val bodies = mutableListOf<String>()
        for (attempt in 1..2) {
            val response = client.post("/chat") {
                contentType(ContentType.Application.Json)
                header("X-User", "alice")
                setBody("""{"message":"publish p1"}""")
            }
            val body = response.bodyAsText()
            bodies += "${response.status.value} $body"
            if (response.status.isSuccess()) break
            val retryable = Json.parseToJsonElement(body).jsonObject["error"]!!
                .jsonObject["retryable"]!!.jsonPrimitive.booleanOrNull
            if (retryable != true) break
        }

        assertEquals(1, publishes.size, "the write ran under keys $publishes; responses: $bodies")
    }
}
