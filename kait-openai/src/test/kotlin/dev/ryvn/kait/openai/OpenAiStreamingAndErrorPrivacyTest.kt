package dev.ryvn.kait.openai

import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ProviderException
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
        apiKey = OPENAI_PRIVACY_KEY,
        model = "gpt-6-luna",
        baseUrl = baseUrl,
        api = api,
        httpClient = HttpClient(engine) { expectSuccess = false },
    )
}

private fun openAiPrivacyRequest(model: OpenAiChatModel): ModelRequest = ModelRequest(
    model = model,
    messages = listOf(Message.User("hello")),
    step = 0,
)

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
}
