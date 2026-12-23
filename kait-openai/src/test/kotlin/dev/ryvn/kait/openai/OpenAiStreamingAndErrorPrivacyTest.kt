@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.openai

import dev.ryvn.kait.ExperimentalKaitApi

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelChunk
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.RateLimitException
import dev.ryvn.kait.core.createAgent
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val OPENAI_PRIVACY_KEY = "sk-privacy-secret-key"
private const val OPENAI_PRIVACY_MARKER = "PRIVATE-USER-MARKER"

private fun openAiPrivacyModel(
    body: String,
    api: OpenAiApi = OpenAiApi.ChatCompletions,
    status: HttpStatusCode = HttpStatusCode.OK,
    baseUrl: String = "https://api.openai.com/v1",
    contentType: String = "application/json",
): OpenAiChatModel {
    val engine = MockEngine {
        if (contentType == "text/event-stream") {
            respond(
                content = ByteReadChannel(body),
                status = status,
                headers = headersOf(HttpHeaders.ContentType, contentType),
            )
        } else {
            respond(
                content = body,
                status = status,
                headers = headersOf(HttpHeaders.ContentType, contentType),
            )
        }
    }
    return OpenAiChatModel(
        apiKey = ApiKey(OPENAI_PRIVACY_KEY),
        model = "gpt-6-luna",
        baseUrl = baseUrl,
        api = api,
        httpClient = HttpClient(engine) { expectSuccess = false },
    )
}

private fun openAiPrivacyRequest(model: OpenAiChatModel): ModelRequest = ModelRequest(
    model = model,
    messages = listOf(Message.User("hello")),
)
    .withStep(0)

private fun openAiPrivacyAssertNoLeak(error: Throwable) {
    var current: Throwable? = error
    while (current != null) {
        val message = current.message ?: ""
        assertFalse(message.contains(OPENAI_PRIVACY_KEY), message)
        assertFalse(message.contains(OPENAI_PRIVACY_MARKER), message)
        current = current.cause
    }
}

class OpenAiStreamingAndErrorPrivacyTest {

    @Test
    fun `chat success error paths report length and offset without body excerpt`() = runTest {
        val invalidBody = "not json $OPENAI_PRIVACY_MARKER $OPENAI_PRIVACY_KEY"
        val invalidModel = openAiPrivacyModel(invalidBody)
        val invalid = assertFailsWith<ProviderException> {
            invalidModel.complete(openAiPrivacyRequest(invalidModel))
        }
        openAiPrivacyAssertNoLeak(invalid)
        assertTrue(invalid.message!!.contains("invalid JSON"), invalid.message)
        assertTrue(
            invalid.message!!.contains("body length ${invalidBody.length}"),
            invalid.message,
        )
        assertTrue(Regex("""parse offset \d+""").containsMatchIn(invalid.message!!), invalid.message)

        val nonObjectBody = "\"$OPENAI_PRIVACY_MARKER $OPENAI_PRIVACY_KEY\""
        val nonObjectModel = openAiPrivacyModel(nonObjectBody)
        val nonObject = assertFailsWith<ProviderException> {
            nonObjectModel.complete(openAiPrivacyRequest(nonObjectModel))
        }
        openAiPrivacyAssertNoLeak(nonObject)
        assertTrue(
            nonObject.message!!.contains("body length ${nonObjectBody.length}"),
            nonObject.message,
        )

        val noChoicesBody =
            """{"choices":[],"echo":"$OPENAI_PRIVACY_MARKER $OPENAI_PRIVACY_KEY"}"""
        val noChoicesModel = openAiPrivacyModel(noChoicesBody)
        val noChoices = assertFailsWith<ProviderException> {
            noChoicesModel.complete(openAiPrivacyRequest(noChoicesModel))
        }
        openAiPrivacyAssertNoLeak(noChoices)
        assertTrue(noChoices.message!!.contains("no choices"), noChoices.message)
        assertTrue(
            noChoices.message!!.contains("body length ${noChoicesBody.length}"),
            noChoices.message,
        )
    }

    @Test
    fun `chat malformed stream chunk reports length without body excerpt`() = runTest {
        val chunk = "{bad $OPENAI_PRIVACY_MARKER $OPENAI_PRIVACY_KEY"
        val model = openAiPrivacyModel(
            "data: $chunk\n\ndata: [DONE]\n\n",
            contentType = "text/event-stream",
        )
        val error = assertFailsWith<ProviderException> {
            model.stream(openAiPrivacyRequest(model)).toList()
        }
        openAiPrivacyAssertNoLeak(error)
        assertTrue(error.message!!.contains("malformed streaming chunk"), error.message)
        assertTrue(error.message!!.contains("body length ${chunk.length}"), error.message)
    }

    @Test
    fun `responses success error paths report length without body excerpt`() = runTest {
        val bodies = listOf(
            "not json $OPENAI_PRIVACY_MARKER $OPENAI_PRIVACY_KEY",
            """{"status":"completed","detail":"$OPENAI_PRIVACY_MARKER $OPENAI_PRIVACY_KEY"}""",
            """{"status":"failed","detail":"$OPENAI_PRIVACY_MARKER $OPENAI_PRIVACY_KEY"}""",
        )
        for (body in bodies) {
            val model = openAiPrivacyModel(body, api = OpenAiApi.Responses)
            val error = assertFailsWith<ProviderException> {
                model.complete(openAiPrivacyRequest(model))
            }
            openAiPrivacyAssertNoLeak(error)
            assertTrue(error.message!!.contains("body length ${body.length}"), error.message)
        }

        val chunk = "{bad $OPENAI_PRIVACY_MARKER $OPENAI_PRIVACY_KEY"
        val streamModel = openAiPrivacyModel(
            "data: $chunk\n\n",
            api = OpenAiApi.Responses,
            contentType = "text/event-stream",
        )
        val streamError = assertFailsWith<ProviderException> {
            streamModel.stream(openAiPrivacyRequest(streamModel)).toList()
        }
        openAiPrivacyAssertNoLeak(streamError)
        assertTrue(
            streamError.message!!.contains("body length ${chunk.length}"),
            streamError.message,
        )

        val failedChunk =
            """{"type":"response.failed","response":{"status":"failed",""" +
                """"detail":"$OPENAI_PRIVACY_MARKER $OPENAI_PRIVACY_KEY"}}"""
        val failedModel = openAiPrivacyModel(
            "data: $failedChunk\n\n",
            api = OpenAiApi.Responses,
            contentType = "text/event-stream",
        )
        val failedError = assertFailsWith<ProviderException> {
            failedModel.stream(openAiPrivacyRequest(failedModel)).toList()
        }
        openAiPrivacyAssertNoLeak(failedError)
        assertTrue(
            failedError.message!!.contains("body length ${failedChunk.length}"),
            failedError.message,
        )
    }

    @Test
    fun `malformed tool arguments report length without argument excerpt`() = runTest {
        val arguments = "{bad $OPENAI_PRIVACY_MARKER $OPENAI_PRIVACY_KEY"
        val escaped = arguments.replace("\"", "\\\"")
        val body = """
            {"choices":[{"message":{"role":"assistant","content":"",
            "tool_calls":[{"id":"call_1","type":"function","function":
            {"name":"get_weather","arguments":"$escaped"}}]},
            "finish_reason":"tool_calls"}]}
        """.trimIndent()
        val model = openAiPrivacyModel(body)
        val call = model.complete(openAiPrivacyRequest(model)).message.toolCalls.single()
        val argumentsError = call.argumentsError!!
        assertFalse(argumentsError.contains(OPENAI_PRIVACY_KEY), argumentsError)
        assertFalse(argumentsError.contains(OPENAI_PRIVACY_MARKER), argumentsError)
        assertTrue(argumentsError.contains("malformed"), argumentsError)
        assertTrue(argumentsError.contains("length ${arguments.length}"), argumentsError)
        assertEquals("get_weather", call.name)
    }

    @Test
    fun `endpoint messages strip base url userinfo and query`() = runTest {
        val credentialBaseUrl =
            "https://user:pass-secret@provider.example:8443/v1?api_key=query-secret"
        var capturedUrl = ""
        val engine = MockEngine { request ->
            capturedUrl = request.url.toString()
            respond(
                content = """{"error":{"message":"boom"}}""",
                status = HttpStatusCode.InternalServerError,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val model = OpenAiChatModel(
            apiKey = ApiKey(OPENAI_PRIVACY_KEY),
            model = "gpt-6-luna",
            baseUrl = credentialBaseUrl,
            httpClient = HttpClient(engine) { expectSuccess = false },
        )
        val error = assertFailsWith<ProviderException> {
            model.complete(openAiPrivacyRequest(model))
        }
        assertTrue(capturedUrl.contains("pass-secret"), capturedUrl)
        assertTrue(
            error.message!!.contains("https://provider.example:8443/v1"),
            error.message,
        )
        for (secret in listOf("user", "pass-secret", "api_key", "query-secret")) {
            assertFalse(error.message!!.contains(secret), error.message)
        }

        val userinfoModel = openAiPrivacyModel(
            """{"error":{"message":"missing scope"}}""",
            status = HttpStatusCode.Forbidden,
            baseUrl = "https://user:pass-secret@provider.example/v1",
        )
        val forbidden = assertFailsWith<ProviderException> {
            userinfoModel.complete(openAiPrivacyRequest(userinfoModel))
        }
        assertTrue(
            forbidden.message!!.contains(
                "https://provider.example/v1/chat/completions",
            ),
            forbidden.message,
        )
        assertFalse(forbidden.message!!.contains("pass-secret"), forbidden.message)
        assertFalse(forbidden.message!!.contains("user:"), forbidden.message)

        val rateModel = openAiPrivacyModel(
            """{"error":{"message":"slow down"}}""",
            status = HttpStatusCode.TooManyRequests,
            baseUrl = credentialBaseUrl,
        )
        val rateLimited = assertFailsWith<RateLimitException> {
            rateModel.complete(openAiPrivacyRequest(rateModel))
        }
        assertFalse(rateLimited.message!!.contains("pass-secret"), rateLimited.message)
        assertFalse(rateLimited.message!!.contains("query-secret"), rateLimited.message)
    }

    @Test
    fun `transport failure messages strip endpoint credentials everywhere`() = runTest {
        val engine = MockEngine {
            throw RuntimeException(
                "connect failed for " +
                    "https://user:pass-secret@provider.example/v1/chat/completions" +
                    "?api_key=query-secret with $OPENAI_PRIVACY_KEY",
            )
        }
        val model = OpenAiChatModel(
            apiKey = ApiKey(OPENAI_PRIVACY_KEY),
            model = "gpt-6-luna",
            baseUrl = "https://user:pass-secret@provider.example/v1?api_key=query-secret",
            httpClient = HttpClient(engine) { expectSuccess = false },
        )
        val error = assertFailsWith<ProviderException> {
            model.complete(openAiPrivacyRequest(model))
        }
        var current: Throwable? = error
        while (current != null) {
            val message = current.message ?: ""
            for (secret in listOf("pass-secret", "query-secret", OPENAI_PRIVACY_KEY)) {
                assertFalse(message.contains(secret), message)
            }
            current = current.cause
        }
        assertTrue(
            error.message!!.contains("https://provider.example/v1"),
            error.message,
        )
    }

    @Test
    fun `chat tool argument deltas emit content free chunks`() = runTest {
        val sse = listOf(
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1",""" +
                """"type":"function","function":{"name":"get_weather",""" +
                """"arguments":"{\"city\":"}}]},"finish_reason":null}]}""",
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,""" +
                """"function":{"arguments":"\"Tai"}}]},"finish_reason":null}]}""",
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,""" +
                """"function":{"arguments":"pei\"}"}}]},""" +
                """"finish_reason":"tool_calls"}]}""",
            "data: [DONE]",
        ).joinToString("\n\n") + "\n\n"
        val model = openAiPrivacyModel(sse, contentType = "text/event-stream")
        val chunks = model.stream(openAiPrivacyRequest(model)).toList()
        assertEquals(4, chunks.size)
        assertEquals(List(3) { ModelChunk() }, chunks.dropLast(1))
        assertTrue(
            chunks.last().toolCalls.single().arguments.toString().contains("Taipei"),
        )
        assertEquals("get_weather", chunks.last().toolCalls.single().name)
    }

    @Test
    fun `responses tool argument deltas emit content free chunks`() = runTest {
        val sse = listOf(
            """data: {"type":"response.output_item.added","output_index":0,""" +
                """"item":{"type":"function_call","id":"fc_1","call_id":"call_1",""" +
                """"name":"get_weather","arguments":""}}""",
            """data: {"type":"response.function_call_arguments.delta",""" +
                """"item_id":"fc_1","output_index":0,"delta":"{\"city\":"}""",
            """data: {"type":"response.function_call_arguments.delta",""" +
                """"item_id":"fc_1","output_index":0,"delta":"\"Taipei\"}"}""",
            """data: {"type":"response.function_call_arguments.done",""" +
                """"item_id":"fc_1","output_index":0,""" +
                """"arguments":"{\"city\":\"Taipei\"}"}""",
            """data: {"type":"response.output_item.done","output_index":0,""" +
                """"item":{"type":"function_call","id":"fc_1","call_id":"call_1",""" +
                """"name":"get_weather","arguments":"{\"city\":\"Taipei\"}"}}""",
            """data: {"type":"response.completed","response":{"status":"completed",""" +
                """"output":[{"type":"function_call","call_id":"call_1",""" +
                """"name":"get_weather","arguments":"{\"city\":\"Taipei\"}"}]}}""",
        ).joinToString("\n\n") + "\n\n"
        val model = openAiPrivacyModel(
            sse,
            api = OpenAiApi.Responses,
            contentType = "text/event-stream",
        )
        val chunks = model.stream(openAiPrivacyRequest(model)).toList()
        assertEquals(6, chunks.size)
        assertEquals(List(5) { ModelChunk() }, chunks.dropLast(1))
        assertEquals("get_weather", chunks.last().toolCalls.single().name)
    }

    @Test
    fun `stream failure after only tool deltas is retried`() = runTest {
        var requests = 0
        val engine = MockEngine {
            requests++
            val sse = if (requests == 1) {
                "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0," +
                    "\"id\":\"call_1\",\"type\":\"function\",\"function\":{" +
                    "\"name\":\"get_weather\",\"arguments\":\"{\\\"city\\\":\"}}]}," +
                    "\"finish_reason\":null}]}\n\ndata: {bad}\n\n"
            } else {
                "data: {\"choices\":[{\"delta\":{\"content\":\"Recovered\"}," +
                    "\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
            }
            respond(
                content = ByteReadChannel(sse),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "text/event-stream"),
            )
        }
        val model = OpenAiChatModel(
            apiKey = ApiKey(OPENAI_PRIVACY_KEY),
            model = "gpt-6-luna",
            httpClient = HttpClient(engine) { expectSuccess = false },
        )
        val agent = createAgent {
            this.model = model
            maxRetries = 1
            timeout = null
        }
        val events = agent.stream("hello").toList()
        assertEquals(2, requests)
        assertEquals(
            listOf("Recovered"),
            events.filterIsInstance<AgentEvent.Token>().map { it.text },
        )
    }

    @Test
    fun `stream failure after an emitted token is not retried`() = runTest {
        var requests = 0
        val engine = MockEngine {
            requests++
            respond(
                content = ByteReadChannel(
                    "data: {\"choices\":[{\"delta\":{\"content\":\"Partial\"}," +
                        "\"finish_reason\":null}]}\n\ndata: {bad}\n\n",
                ),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "text/event-stream"),
            )
        }
        val model = OpenAiChatModel(
            apiKey = ApiKey(OPENAI_PRIVACY_KEY),
            model = "gpt-6-luna",
            httpClient = HttpClient(engine) { expectSuccess = false },
        )
        val agent = createAgent {
            this.model = model
            maxRetries = 1
            timeout = null
        }
        val tokens = mutableListOf<String>()
        assertFailsWith<ProviderException> {
            agent.stream("hello").collect { event ->
                if (event is AgentEvent.Token) tokens += event.text
            }
        }
        assertEquals(1, requests)
        assertEquals(listOf("Partial"), tokens)
    }

    @Test
    fun `withheld token text does not block stream retry`() = runTest {
        var requests = 0
        val engine = MockEngine {
            requests++
            val sse = if (requests == 1) {
                "data: {\"choices\":[{\"delta\":{\"content\":\"Partial\"}," +
                    "\"finish_reason\":null}]}\n\ndata: {bad}\n\n"
            } else {
                "data: {\"choices\":[{\"delta\":{\"content\":\"Recovered\"}," +
                    "\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
            }
            respond(
                content = ByteReadChannel(sse),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "text/event-stream"),
            )
        }
        val model = OpenAiChatModel(
            apiKey = ApiKey(OPENAI_PRIVACY_KEY),
            model = "gpt-6-luna",
            httpClient = HttpClient(engine) { expectSuccess = false },
        )
        val agent = createAgent {
            this.model = model
            maxRetries = 1
            timeout = null
            streamOnlyAcceptedText = true
        }
        val events = agent.stream("hello").toList()
        assertEquals(2, requests)
        assertEquals(
            listOf("Recovered"),
            events.filterIsInstance<AgentEvent.Token>().map { it.text },
        )
    }

    @Test
    fun `non-2xx body is not quoted in the exception message`() = runTest {
        val model = openAiPrivacyModel(
            body = "<html>gateway rejected request: {\"messages\":[\"hello $OPENAI_PRIVACY_MARKER\"]}</html>",
            status = HttpStatusCode.BadGateway,
            contentType = "text/html",
        )
        val error = assertFailsWith<ProviderException> {
            model.complete(ModelRequest(model, listOf(Message.User("hello $OPENAI_PRIVACY_MARKER"))))
        }
        assertFalse(error.message!!.contains(OPENAI_PRIVACY_MARKER), error.message)
    }

    @Test
    fun `endpoint credentials are stripped from the whole cause chain`() = runTest {
        val engine = MockEngine {
            throw RuntimeException(
                "connect failed",
                java.io.IOException(
                    "https://user:pass-secret@provider.example/v1/chat/completions?api_key=query-secret",
                ),
            )
        }
        val model = OpenAiChatModel(
            apiKey = ApiKey(OPENAI_PRIVACY_KEY),
            model = "gpt-6-luna",
            baseUrl = "https://user:pass-secret@provider.example/v1?api_key=query-secret",
            httpClient = HttpClient(engine) { expectSuccess = false },
        )
        val error = assertFailsWith<ProviderException> {
            model.complete(ModelRequest(model, listOf(Message.User("hello"))))
        }
        var current: Throwable? = error
        val chain = StringBuilder()
        while (current != null) {
            chain.append(current.message).append(" | ")
            current = current.cause
        }
        assertFalse(chain.contains("pass-secret") || chain.contains("query-secret"), chain.toString())
    }
}
