@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.proofs.koog

import ai.koog.http.client.KoogHttpClientException
import ai.koog.prompt.executor.clients.LLMClientException
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.params.LLMParams
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.RateLimitException
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolSpec
import dev.ryvn.kait.UnknownContentPart
import dev.ryvn.kait.Usage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import ai.koog.prompt.message.Message as KoogMessage

class KoogModelPortTest {
    @Test
    fun textReplyMapsTextUsageAndFinishReason() = runTest {
        val executor = ScriptedPromptExecutor(
            reply(MessagePart.Text("Hello."), finishReason = "stop", inputTokens = 12, outputTokens = 3, totalTokens = 15),
        )
        val port = KoogModelPort(executor, testModel, params = LLMParams(temperature = 0.2))

        val response = port.complete("Hi")

        assertEquals(Message.Assistant("Hello."), response.message)
        assertEquals(Usage(12, 3), response.usage)
        assertEquals(FinishReason.Stop, response.finishReason)
        assertNull(response.refusal)
        val call = executor.calls.single()
        assertEquals(testModel, call.model)
        assertEquals(0.2, call.prompt.params.temperature)
        assertEquals(listOf<MessagePart>(MessagePart.Text("Hi")), call.prompt.messages.single().parts)
        assertEquals(KoogMessage.Role.User, call.prompt.messages.single().role)
        assertEquals(0, executor.streamingCalls)
    }

    @Test
    fun aConversationWithToolCallsAndResultsTranslatesToKoogParts() = runTest {
        val executor = ScriptedPromptExecutor(reply(MessagePart.Text("Done.")))
        val port = KoogModelPort(executor, testModel)
        val arguments = buildJsonObject { put("city", "Taipei") }

        port.complete(
            listOf(
                Message.System("Answer briefly."),
                Message.User("Weather in Taipei?"),
                Message.Assistant("", listOf(ToolCall("call-1", "weather", arguments))),
                Message.ToolResult("call-1", "sunny", isError = false, toolName = "weather"),
            ),
        )

        val sent = executor.calls.single().prompt.messages
        assertEquals(listOf(KoogMessage.Role.System, KoogMessage.Role.User, KoogMessage.Role.Assistant, KoogMessage.Role.User), sent.map { it.role })
        assertEquals("Answer briefly.", sent[0].textContent())
        assertEquals(listOf<MessagePart>(MessagePart.Tool.Call("call-1", "weather", arguments)), sent[2].parts)
        assertEquals(listOf<MessagePart>(MessagePart.Tool.Result("call-1", "weather", "sunny", isError = false)), sent[3].parts)
    }

    @Test
    fun toolCallPartsComeBackAsKaitToolCalls() = runTest {
        val executor = ScriptedPromptExecutor(
            reply(
                MessagePart.Text("Checking."),
                MessagePart.Tool.Call("call-7", "weather", """{"city":"Tainan"}"""),
                MessagePart.Tool.Call(null, "weather", """{"city":"Keelung"}"""),
                finishReason = "tool_calls",
            ),
        )

        val response = KoogModelPort(executor, testModel).complete("Weather?")

        assertEquals("Checking.", response.message.text)
        assertEquals(
            listOf(
                ToolCall("call-7", "weather", buildJsonObject { put("city", "Tainan") }),
                ToolCall("koog-call-1", "weather", buildJsonObject { put("city", "Keelung") }),
            ),
            response.message.toolCalls,
        )
        assertEquals(FinishReason.ToolCalls, response.finishReason)
    }

    @Test
    fun malformedToolArgumentsArriveAsAnArgumentsErrorNotAnExecutableCall() = runTest {
        val executor = ScriptedPromptExecutor(reply(MessagePart.Tool.Call("call-1", "weather", """{"city": """)))

        val call = KoogModelPort(executor, testModel).complete("Weather?").message.toolCalls.single()

        assertEquals(JsonObject(emptyMap()), call.arguments)
        assertTrue(call.argumentsError!!.isNotBlank())
    }

    @Test
    fun usageAndFinishReasonKoogDoesNotSupplyAreReportedAsUnknown() = runTest {
        val executor = ScriptedPromptExecutor(
            reply(MessagePart.Text("a")),
            reply(MessagePart.Text("b"), finishReason = "something_new", totalTokens = 40),
            reply(MessagePart.Text("c"), finishReason = "length", inputTokens = 5, outputTokens = 9),
        )
        val port = KoogModelPort(executor, testModel)

        val none = port.complete("1")
        val totalOnly = port.complete("2")
        val truncated = port.complete("3")

        assertNull(none.usage)
        assertEquals(FinishReason.Unknown, none.finishReason)
        assertNull(totalOnly.usage)
        assertEquals(FinishReason.Unknown, totalOnly.finishReason)
        assertEquals(Usage(5, 9), truncated.usage)
        assertEquals(FinishReason.Length, truncated.finishReason)
    }

    @Test
    fun providerFailuresBecomeTypedKaitErrors() = runTest {
        val serverError = LLMClientException("OpenAI", "Bad gateway", KoogHttpClientException("OpenAI", 502, "{}"))
        val rateLimited = LLMClientException("OpenAI", "Too many requests", KoogHttpClientException("OpenAI", 429))
        val network = LLMClientException("OpenAI", "Connection reset", IOException("reset"))
        val port = KoogModelPort(
            ScriptedPromptExecutor(fails(serverError), fails(rateLimited), fails(network), fails(IllegalStateException("boom"))),
            testModel,
        )

        val server = assertFailsWith<ProviderException> { port.complete("1") }
        val limit = assertFailsWith<RateLimitException> { port.complete("2") }
        val lost = assertFailsWith<ProviderException> { port.complete("3") }
        val other = assertFailsWith<ProviderException> { port.complete("4") }

        assertEquals(502, server.statusCode)
        assertSame(serverError, server.cause)
        assertTrue(server.message!!.startsWith("KAIT-E301: Koog prompt executor failed with HTTP 502"))
        assertSame(rateLimited, limit.cause)
        assertNull(limit.retryAfter)
        assertNull(lost.statusCode)
        assertNull(other.statusCode)
        assertIs<IllegalStateException>(other.cause)
    }

    @Test
    fun cancellationIsNotWrappedAsAProviderFailure() = runTest {
        val port = KoogModelPort(ScriptedPromptExecutor(fails(CancellationException("caller left"))), testModel)

        assertFailsWith<CancellationException> { port.complete("Hi") }
    }

    @Test
    fun cancellingTheCallerCancelsTheKoogExecutorCall() = runTest {
        var cancelled = false
        val executor = ScriptedPromptExecutor({
            try {
                awaitCancellation()
            } finally {
                cancelled = true
            }
        })

        val call = async(start = CoroutineStart.UNDISPATCHED) { KoogModelPort(executor, testModel).complete("Hi") }
        call.cancel()

        assertFailsWith<CancellationException> { call.await() }
        assertTrue(cancelled)
    }

    @Test
    fun toolSpecsAreOfferedAsKoogDescriptors() = runTest {
        val executor = ScriptedPromptExecutor(reply(MessagePart.Text("ok")))
        val spec = ToolSpec(
            "weather",
            "Current weather for a city",
            buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject { put("city", buildJsonObject { put("type", "string") }) })
                put("required", kotlinx.serialization.json.JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive("city"))))
                put("additionalProperties", false)
            },
        )

        KoogModelPort(executor, testModel, tools = listOf(spec)).complete("Hi")

        val descriptor = executor.calls.single().tools.single()
        assertEquals("weather", descriptor.name)
        assertEquals(listOf("city"), descriptor.requiredParameters.map { it.name })
        assertEquals(ai.koog.agents.core.tools.ToolParameterType.String, descriptor.requiredParameters.single().type)
    }

    @Test
    fun responsePartsKaitHasNoTypeForTravelAsOpaquePartsAndGoBack() = runTest {
        val reasoning = MessagePart.Reasoning("thinking", encrypted = "sig")
        val executor = ScriptedPromptExecutor(reply(reasoning, MessagePart.Text("Answer.")), reply(MessagePart.Text("Again.")))
        val port = KoogModelPort(executor, testModel)

        val first = port.complete("Q")
        port.complete(listOf(Message.User("Q"), first.message, Message.User("Again?")))

        val part = first.message.parts.single()
        assertIs<UnknownContentPart>(part)
        assertEquals("koog.part", part.type)
        val resent = executor.calls[1].prompt.messages[1].parts
        assertEquals(listOf(MessagePart.Text("Answer."), reasoning), resent)
    }

    @Test
    fun aToolResultWithoutAToolNameFailsBeforeAnyKoogCall() = runTest {
        val executor = ScriptedPromptExecutor()
        val call = ToolCall("call-9", "weather", buildJsonObject { })

        val error = assertFailsWith<IllegalArgumentException> {
            KoogModelPort(executor, testModel).complete(
                listOf(Message.User("Q"), Message.Assistant("", listOf(call)), Message.ToolResult("call-9", "x")),
            )
        }

        assertTrue("call-9" in error.message!!)
        assertTrue("toolName" in error.message!!)
        assertTrue(executor.calls.isEmpty())
    }

    @Test
    fun aToolResultCarriesItsOwnToolName() = runTest {
        val executor = ScriptedPromptExecutor(reply(MessagePart.Text("Done.")))

        KoogModelPort(executor, testModel).complete(
            listOf(Message.User("Q"), Message.ToolResult("call-9", "x", toolName = "weather")),
        )

        assertEquals(
            listOf<MessagePart>(MessagePart.Tool.Result("call-9", "weather", "x", isError = false)),
            executor.calls.single().prompt.messages.last().parts,
        )
    }
}
