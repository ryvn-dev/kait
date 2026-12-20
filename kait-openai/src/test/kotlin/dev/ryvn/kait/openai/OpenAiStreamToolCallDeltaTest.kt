package dev.ryvn.kait.openai

import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ToolCall
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class OpenAiStreamToolCallDeltaTest {

    private fun model(api: OpenAiApi, events: List<String>): OpenAiChatModel {
        val body = events.joinToString("") { "data: $it\n\n" }
        val engine = MockEngine {
            respond(
                content = ByteReadChannel(body),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "text/event-stream"),
            )
        }
        return OpenAiChatModel(
            apiKey = "k",
            model = "m",
            api = api,
            httpClient = HttpClient(engine) { expectSuccess = false },
        )
    }

    private fun chatCalls(vararg toolCallDeltas: String): List<ToolCall> = runBlocking {
        val events = toolCallDeltas.map {
            """{"choices":[{"delta":{"tool_calls":$it},"finish_reason":null}]}"""
        } + """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""" + "[DONE]"
        val model = model(OpenAiApi.ChatCompletions, events)
        model.stream(ModelRequest(model, listOf(Message.User("hi")))).toList()
            .last().toolCalls
    }

    private fun responsesCalls(vararg events: String): List<ToolCall> = runBlocking {
        val model = model(OpenAiApi.Responses, events.toList() + """{"type":"response.completed"}""")
        model.stream(ModelRequest(model, listOf(Message.User("hi")))).toList()
            .last().toolCalls
    }

    private val weatherOslo = buildJsonObject { put("city", "Oslo") }

    @Test
    fun `chat name repeated in every delta is kept once`() {
        val call = chatCalls(
            """[{"index":0,"id":"c1","type":"function","function":{"name":"get_weather","arguments":"{\"city\":"}}]""",
            """[{"index":0,"id":"c1","type":"function","function":{"name":"get_weather","arguments":"\"Oslo\"}"}}]""",
        ).single()
        assertEquals("get_weather", call.name)
        assertEquals("c1", call.id)
        assertEquals(weatherOslo, call.arguments)
    }

    @Test
    fun `chat first non-empty name wins and later name fragments are ignored`() {
        val call = chatCalls(
            """[{"index":0,"id":"c1","function":{"name":"","arguments":""}}]""",
            """[{"index":0,"function":{"name":"get_","arguments":"{\"city\":"}}]""",
            """[{"index":0,"function":{"name":"weather","arguments":"\"Oslo\"}"}}]""",
        ).single()
        assertEquals("get_", call.name)
        assertEquals(weatherOslo, call.arguments)
    }

    @Test
    fun `chat first non-empty id wins and a later empty id does not clear it`() {
        val call = chatCalls(
            """[{"index":0,"id":"","function":{"name":"get_weather","arguments":"{\"city\":"}}]""",
            """[{"index":0,"id":"c1","function":{"arguments":""}}]""",
            """[{"index":0,"id":"","function":{"arguments":"\"Oslo\"}"}}]""",
        ).single()
        assertEquals("c1", call.id)
        assertEquals(weatherOslo, call.arguments)
    }

    @Test
    fun `chat call without any id keeps an empty id like the non-streaming parser`() {
        val call = chatCalls(
            """[{"index":0,"function":{"name":"get_weather","arguments":"{\"city\":\"Oslo\"}"}}]""",
        ).single()
        assertEquals("", call.id)
        assertEquals(weatherOslo, call.arguments)
    }

    @Test
    fun `chat arguments repeated whole in every delta concatenate and are rejected`() {
        val call = chatCalls(
            """[{"index":0,"id":"c1","function":{"name":"get_weather","arguments":"{\"city\":\"Oslo\"}"}}]""",
            """[{"index":0,"id":"c1","function":{"name":"get_weather","arguments":"{\"city\":\"Oslo\"}"}}]""",
        ).single()
        assertNotNull(call.argumentsError)
    }

    @Test
    fun `chat type field absent or repeated does not change the call`() {
        val calls = chatCalls(
            """[{"index":0,"id":"c1","type":"function","function":{"name":"f","arguments":"{}"}}]""",
            """[{"index":0,"type":"function","function":{"arguments":""}}]""",
            """[{"index":1,"id":"c2","function":{"name":"g","arguments":"{}"}}]""",
        )
        assertEquals(listOf("c1" to "f", "c2" to "g"), calls.map { it.id to it.name })
        assertNull(calls[0].argumentsError)
        assertNull(calls[1].argumentsError)
    }

    @Test
    fun `responses name and call id repeated or emptied in later events are kept once`() {
        val call = responsesCalls(
            """{"type":"response.output_item.added","output_index":0,"item":{"type":"function_call","id":"fc1","call_id":"c1","name":"get_weather","arguments":""}}""",
            """{"type":"response.function_call_arguments.delta","item_id":"fc1","output_index":0,"name":"get_weather","delta":"{\"city\":"}""",
            """{"type":"response.function_call_arguments.delta","item_id":"fc1","output_index":0,"name":"","delta":"\"Oslo\"}"}""",
            """{"type":"response.output_item.done","output_index":0,"item":{"type":"function_call","id":"fc1","call_id":"","name":"","arguments":""}}""",
        ).single()
        assertEquals("get_weather", call.name)
        assertEquals("c1", call.id)
        assertEquals(weatherOslo, call.arguments)
    }

    @Test
    fun `responses call without call id falls back to the item id like the non-streaming parser`() {
        val call = responsesCalls(
            """{"type":"response.output_item.added","output_index":0,"item":{"type":"function_call","id":"fc1","name":"f","arguments":"{}"}}""",
        ).single()
        assertEquals("fc1", call.id)
    }

    @Test
    fun `responses arguments done replaces whole arguments repeated in deltas`() {
        val call = responsesCalls(
            """{"type":"response.output_item.added","output_index":0,"item":{"type":"function_call","id":"fc1","call_id":"c1","name":"get_weather"}}""",
            """{"type":"response.function_call_arguments.delta","item_id":"fc1","delta":"{\"city\":\"Oslo\"}"}""",
            """{"type":"response.function_call_arguments.delta","item_id":"fc1","delta":"{\"city\":\"Oslo\"}"}""",
            """{"type":"response.function_call_arguments.done","item_id":"fc1","arguments":"{\"city\":\"Oslo\"}"}""",
        ).single()
        assertEquals(weatherOslo, call.arguments)
        assertNull(call.argumentsError)
    }
}
