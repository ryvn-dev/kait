package dev.ryvn.kait.openai

import dev.ryvn.kait.BudgetExceededException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.Usage
import dev.ryvn.kait.core.budgetMiddleware
import dev.ryvn.kait.core.createAgent
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

@kotlinx.serialization.Serializable
data class UsageCityInput(val city: String)

class OpenAiUsageNotationTest {

    private class Scripted(api: OpenAiApi, bodies: List<String>, contentType: String) {
        val requests = ConcurrentLinkedQueue<String>()
        private val queue = ConcurrentLinkedQueue(bodies)
        val model = OpenAiChatModel(
            apiKey = ApiKey("k"),
            model = "m",
            api = api,
            httpClient = HttpClient(
                MockEngine { request ->
                    requests += request.url.toString()
                    respond(
                        content = ByteReadChannel(queue.poll() ?: error("no scripted body left")),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, contentType),
                    )
                },
            ) { expectSuccess = false },
        )
    }

    private val readable = listOf(
        "12.0" to "3.0",
        "\"12\"" to "\"3\"",
        "1.2e1" to "3",
        "12" to "3.00",
    )

    private val unreadable = listOf(
        """"prompt_tokens":12.5,"completion_tokens":3""",
        """"prompt_tokens":-1,"completion_tokens":3""",
        """"prompt_tokens":"twelve","completion_tokens":3""",
        """"prompt_tokens":true,"completion_tokens":3""",
        """"prompt_tokens":12,"completion_tokens":null""",
        """"prompt_tokens":12""",
        """"completion_tokens":3""",
        """"total_tokens":15""",
        """"prompt_tokens":{"n":12},"completion_tokens":3""",
        "",
    )

    private fun responsesFields(chatFields: String) = chatFields
        .replace("prompt_tokens", "input_tokens")
        .replace("completion_tokens", "output_tokens")

    private fun usageField(usage: String?) = if (usage == null) "" else ""","usage":{$usage}"""

    private fun chatBody(usage: String?) =
        """{"choices":[{"index":0,"message":{"role":"assistant","content":"a"},""" +
            """"finish_reason":"stop"}]${usageField(usage)}}"""

    private fun responsesBody(usage: String) =
        """{"status":"completed","output":[{"type":"message","content":""" +
            """[{"type":"output_text","text":"a"}]}],"usage":{$usage}}"""

    private fun chatStream(usage: String) = listOf(
        """{"choices":[{"delta":{"content":"a"},"finish_reason":null}]}""",
        """{"choices":[{"delta":{},"finish_reason":"stop"}]}""",
        """{"choices":[],"usage":{$usage}}""",
        "[DONE]",
    ).joinToString("") { "data: $it\n\n" }

    private fun responsesStream(usage: String) = listOf(
        """{"type":"response.output_text.delta","delta":"a"}""",
        """{"type":"response.completed","response":{"status":"completed","output":""" +
            """[{"type":"message","content":[{"type":"output_text","text":"a"}]}],"usage":{$usage}}}""",
    ).joinToString("") { "data: $it\n\n" }

    private fun usageOf(api: OpenAiApi, streamed: Boolean, usage: String): Usage? = runBlocking {
        val body = when {
            api == OpenAiApi.ChatCompletions && !streamed -> chatBody(usage)
            api == OpenAiApi.ChatCompletions -> chatStream(usage)
            !streamed -> responsesBody(usage)
            else -> responsesStream(usage)
        }
        val scripted = Scripted(api, listOf(body), if (streamed) "text/event-stream" else "application/json")
        val request = ModelRequest(scripted.model, listOf(Message.User("hi")))
        if (streamed) {
            scripted.model.stream(request).toList().last().usage
        } else {
            scripted.model.complete(request).usage
        }
    }

    private val modes = listOf(OpenAiApi.ChatCompletions, OpenAiApi.Responses).flatMap { api ->
        listOf(false, true).map { api to it }
    }

    @Test
    fun `usage counts as floats reach the run through the agent`() = runBlocking {
        val body = chatBody(""""prompt_tokens":12.0,"completion_tokens":3.0,"total_tokens":15.0""")
        val agent = createAgent {
            model = Scripted(OpenAiApi.ChatCompletions, listOf(body), "application/json").model
            maxRetries = 0
        }
        assertEquals(Usage(12, 3), agent.invoke("hi").usage)
    }

    @Test
    fun `integral counts in another notation are read as that integer in every mode`() {
        for ((api, streamed) in modes) {
            for ((input, output) in readable) {
                val fields = """"prompt_tokens":$input,"completion_tokens":$output"""
                val usage = if (api == OpenAiApi.Responses) responsesFields(fields) else fields
                assertEquals(Usage(12, 3), usageOf(api, streamed, usage), "$api streamed=$streamed $usage")
            }
        }
    }

    @Test
    fun `an unreadable negative or missing count makes the usage unknown in every mode`() {
        for ((api, streamed) in modes) {
            for (fields in unreadable) {
                val usage = if (api == OpenAiApi.Responses) responsesFields(fields) else fields
                assertNull(usageOf(api, streamed, usage), "$api streamed=$streamed {$usage}")
            }
        }
    }

    @Test
    fun `a later unreadable streamed usage replaces an earlier readable one`() = runBlocking {
        val body = listOf(
            """{"choices":[{"delta":{"content":"a"},"finish_reason":null}],"usage":{"prompt_tokens":2,"completion_tokens":1}}""",
            """{"choices":[{"delta":{},"finish_reason":"stop"}],"usage":{"total_tokens":40}}""",
            "[DONE]",
        ).joinToString("") { "data: $it\n\n" }
        val scripted = Scripted(OpenAiApi.ChatCompletions, listOf(body), "text/event-stream")
        val chunks = scripted.model.stream(ModelRequest(scripted.model, listOf(Message.User("hi")))).toList()
        assertNull(chunks.last().usage)
    }

    private fun toolCallBody(usage: String?) =
        """{"choices":[{"index":0,"message":{"role":"assistant","content":null,"tool_calls":""" +
            """[{"id":"t","type":"function","function":{"name":"weather","arguments":"{\"city\":\"A\"}"}}]},""" +
            """"finish_reason":"tool_calls"}]${usageField(usage)}}"""

    private fun budgetRun(firstUsage: String?, maxTokens: Int): Pair<Throwable?, Int> = runBlocking {
        val scripted = Scripted(
            OpenAiApi.ChatCompletions,
            List(6) { toolCallBody(firstUsage) } + chatBody(firstUsage),
            "application/json",
        )
        val agent = createAgent {
            model = scripted.model
            maxRetries = 0
            tools { readTool<UsageCityInput>("weather", "w") { "s" } }
            middleware { use(budgetMiddleware(maxTokens = maxTokens)) }
        }
        runCatching { agent.invoke("hi") }.exceptionOrNull() to scripted.requests.size
    }

    @Test
    fun `budget trips on usage reported as floats`() {
        val (error, requests) = budgetRun(""""prompt_tokens":4000.0,"completion_tokens":1000.0""", maxTokens = 100)
        val budget = assertFailsWith<BudgetExceededException> { throw error!! }
        assertEquals(1, requests)
        assertEquals(Usage(4000, 1000), budget.usage)
    }

    @Test
    fun `budget estimates a call whose usage is unreadable as if none was reported`() {
        val (baseline, baselineRequests) = budgetRun(null, maxTokens = 10)
        val expected = assertFailsWith<BudgetExceededException> { throw baseline!! }
        for (fields in listOf(""""total_tokens":5000""", """"prompt_tokens":0.5,"completion_tokens":0.5""")) {
            val (error, requests) = budgetRun(fields, maxTokens = 10)
            val budget = assertFailsWith<BudgetExceededException>(fields) { throw error!! }
            assertEquals(baselineRequests, requests, fields)
            assertEquals(expected.usage, budget.usage, fields)
            assertTrue(budget.usage.totalTokens > 0, fields)
        }
    }
}
