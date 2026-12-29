@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.proofs.koog

import ai.koog.http.client.KoogHttpClientException
import ai.koog.prompt.executor.clients.LLMClientException
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.params.LLMParams
import ai.koog.prompt.streaming.StreamFrame
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FileContentPart
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelPort
import dev.ryvn.kait.ModelPortRequest
import dev.ryvn.kait.ModelResponse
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
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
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

private suspend fun ModelPort.ask(prompt: String): ModelResponse = complete(ModelPortRequest(listOf(Message.User(prompt))))

private suspend fun ModelPort.send(messages: List<Message>): ModelResponse = complete(ModelPortRequest(messages))

class KoogModelPortTest {
    @Test
    fun streamSendsTextDeltasAsTheyArriveAndEndsWithToolCallsUsageAndFinishReason() = runTest {
        val executor = ScriptedPromptExecutor().streaming(
            flowOf(
                StreamFrame.TextDelta("Checking"),
                StreamFrame.TextDelta(" weather"),
                StreamFrame.TextComplete("Checking weather"),
                StreamFrame.ToolCallComplete("call-1", "weather", """{"city":"Taipei"}"""),
                StreamFrame.ToolCallComplete(null, "weather", """{"city":"Tainan"}"""),
                StreamFrame.End("tool_calls", meta(12, 3)),
            ),
        )
        val port = KoogModelPort(executor, testModel, params = LLMParams(temperature = 0.2))
        val spec = ToolSpec("weather", "Current weather for a city", buildJsonObject { put("type", "object") })

        val chunks = port.stream(ModelPortRequest(listOf(Message.User("Hi"))).withTools(listOf(spec)).withTemperature(0.7)).toList()

        assertEquals(listOf("Checking", " weather", ""), chunks.map { it.textDelta })
        val last = chunks.last()
        assertEquals(
            listOf(
                ToolCall("call-1", "weather", buildJsonObject { put("city", "Taipei") }),
                ToolCall("koog-call-1", "weather", buildJsonObject { put("city", "Tainan") }),
            ),
            last.toolCalls,
        )
        assertEquals(Usage(12, 3), last.usage)
        assertEquals(FinishReason.ToolCalls, last.finishReason)
        assertTrue(chunks.dropLast(1).all { it.toolCalls.isEmpty() && it.usage == null && it.finishReason == null })
        assertTrue(executor.calls.isEmpty())
        val sent = executor.streamCalls.single()
        assertEquals(listOf("weather"), sent.tools.map { it.name })
        assertEquals(0.7, sent.prompt.params.temperature)
    }

    @Test
    fun streamSendsTextThatArrivesOnlyAsACompleteFrame() = runTest {
        val executor = ScriptedPromptExecutor().streaming(
            flowOf(StreamFrame.TextComplete("Hello."), StreamFrame.End("stop")),
        )

        val chunks = KoogModelPort(executor, testModel).stream(ModelPortRequest(listOf(Message.User("Hi")))).toList()

        assertEquals(listOf("Hello.", ""), chunks.map { it.textDelta })
        assertEquals(FinishReason.Stop, chunks.last().finishReason)
        assertNull(chunks.last().usage)
    }

    @Test
    fun aKoogStreamFailureIsATypedKaitErrorAfterTheTextSentBeforeIt() = runTest {
        val serverError = LLMClientException("OpenAI", "Bad gateway", KoogHttpClientException("OpenAI", 502, "{}"))
        val executor = ScriptedPromptExecutor().streaming(
            flow {
                emit(StreamFrame.TextDelta("par"))
                throw serverError
            },
        )
        val received = mutableListOf<String>()

        val error = assertFailsWith<ProviderException> {
            KoogModelPort(executor, testModel).stream(ModelPortRequest(listOf(Message.User("Hi")))).collect {
                received += it.textDelta
            }
        }

        assertEquals(listOf("par"), received)
        assertEquals(502, error.statusCode)
        assertSame(serverError, error.cause)
    }

    @Test
    fun aCollectorFailureIsNotWrappedAsAProviderFailure() = runTest {
        val executor = ScriptedPromptExecutor().streaming(
            flowOf(StreamFrame.TextDelta("a"), StreamFrame.End("stop")),
        )

        val error = assertFailsWith<IllegalStateException> {
            KoogModelPort(executor, testModel).stream(ModelPortRequest(listOf(Message.User("Hi")))).collect {
                error("collector gave up")
            }
        }

        assertEquals("collector gave up", error.message)
    }

    @Test
    fun textReplyMapsTextUsageAndFinishReason() = runTest {
        val executor = ScriptedPromptExecutor(
            reply(MessagePart.Text("Hello."), finishReason = "stop", inputTokens = 12, outputTokens = 3, totalTokens = 15),
        )
        val port = KoogModelPort(executor, testModel, params = LLMParams(temperature = 0.2))

        val response = port.ask("Hi")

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

        port.send(
            listOf(
                Message.System("Answer briefly."),
                Message.User("Weather in Taipei?"),
                Message.Assistant("", listOf(ToolCall("call-1", "weather", arguments))),
                Message.ToolOutput("call-1", "sunny", isError = false, toolName = "weather"),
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

        val response = KoogModelPort(executor, testModel).ask("Weather?")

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

        val call = KoogModelPort(executor, testModel).ask("Weather?").message.toolCalls.single()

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

        val none = port.ask("1")
        val totalOnly = port.ask("2")
        val truncated = port.ask("3")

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

        val server = assertFailsWith<ProviderException> { port.ask("1") }
        val limit = assertFailsWith<RateLimitException> { port.ask("2") }
        val lost = assertFailsWith<ProviderException> { port.ask("3") }
        val other = assertFailsWith<ProviderException> { port.ask("4") }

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

        assertFailsWith<CancellationException> { port.ask("Hi") }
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

        val call = async(start = CoroutineStart.UNDISPATCHED) { KoogModelPort(executor, testModel).ask("Hi") }
        call.cancel()

        assertFailsWith<CancellationException> { call.await() }
        assertTrue(cancelled)
    }

    @Test
    fun eachCallOffersItsOwnToolsAndTemperatureElseThePortParams() = runTest {
        val executor = ScriptedPromptExecutor(reply(MessagePart.Text("a")), reply(MessagePart.Text("b")))
        val port = KoogModelPort(executor, testModel, params = LLMParams(temperature = 0.2, maxTokens = 50))
        val spec = ToolSpec("weather", "Current weather for a city", buildJsonObject { put("type", "object") })

        port.complete(ModelPortRequest(listOf(Message.User("Hi"))).withTools(listOf(spec)).withTemperature(0.9))
        port.complete(ModelPortRequest(listOf(Message.User("Again"))))

        val (first, second) = executor.calls
        assertEquals(listOf("weather"), first.tools.map { it.name })
        assertEquals(0.9, first.prompt.params.temperature)
        assertEquals(50, first.prompt.params.maxTokens)
        assertEquals(emptyList(), second.tools)
        assertEquals(0.2, second.prompt.params.temperature)
        assertEquals(50, second.prompt.params.maxTokens)
    }

    @Test
    fun aToolSchemaKoogCannotCarryFailsBeforeAnyKoogCall() = runTest {
        val executor = ScriptedPromptExecutor()
        val spec = ToolSpec(
            "weather",
            "Current weather for a city",
            buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject { put("city", buildJsonObject { put("type", "string"); put("pattern", "^[A-Z]") }) })
            },
        )

        assertFailsWith<IllegalArgumentException> {
            KoogModelPort(executor, testModel).complete(ModelPortRequest(listOf(Message.User("Hi"))).withTools(listOf(spec)))
        }
        assertTrue(executor.calls.isEmpty())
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

        KoogModelPort(executor, testModel).complete(ModelPortRequest(listOf(Message.User("Hi"))).withTools(listOf(spec)))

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

        val first = port.ask("Q")
        port.send(listOf(Message.User("Q"), first.message, Message.User("Again?")))

        val part = first.message.parts.single()
        assertIs<UnknownContentPart>(part)
        assertEquals("koog.part", part.type)
        val resent = executor.calls[1].prompt.messages[1].parts
        assertEquals(listOf(MessagePart.Text("Answer."), reasoning), resent)
    }

    @Test
    fun aFileOfAUserMessageFailsBeforeAnyKoogCallAndIsNotDropped() = runTest {
        val executor = ScriptedPromptExecutor()
        val picture = FileContentPart("a".repeat(64), 9, "image/png", "receipt.png")

        val error = assertFailsWith<IllegalArgumentException> {
            KoogModelPort(executor, testModel).send(listOf(Message.User("What is this?", listOf(picture))))
        }

        assertTrue("'file'" in error.message!!)
        assertTrue(executor.calls.isEmpty())
    }

    @Test
    fun aToolResultWithoutAToolNameFailsBeforeAnyKoogCall() = runTest {
        val executor = ScriptedPromptExecutor()
        val call = ToolCall("call-9", "weather", buildJsonObject { })

        val error = assertFailsWith<IllegalArgumentException> {
            KoogModelPort(executor, testModel).send(
                listOf(Message.User("Q"), Message.Assistant("", listOf(call)), Message.ToolOutput("call-9", "x")),
            )
        }

        assertTrue("call-9" in error.message!!)
        assertTrue("toolName" in error.message!!)
        assertTrue(executor.calls.isEmpty())
    }

    @Test
    fun aToolResultCarriesItsOwnToolName() = runTest {
        val executor = ScriptedPromptExecutor(reply(MessagePart.Text("Done.")))

        KoogModelPort(executor, testModel).send(
            listOf(Message.User("Q"), Message.ToolOutput("call-9", "x", toolName = "weather")),
        )

        assertEquals(
            listOf<MessagePart>(MessagePart.Tool.Result("call-9", "weather", "x", isError = false)),
            executor.calls.single().prompt.messages.last().parts,
        )
    }
}
