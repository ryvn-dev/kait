@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Serializable
private data class MoneyMove(val cents: Int)

/** Rebuilds the response with the public constructor, which defaults finishReason to Stop and has no refusal. */
private val rebuild: suspend (ModelRequest, suspend (ModelRequest) -> ModelResponse) -> ModelResponse = { request, handler ->
    val response = handler(request)
    ModelResponse(Message.Assistant(response.message.text.replace("secret", "******"), response.message.toolCalls), response.usage)
}

class WrapModelCallGuaranteeTest {
    private val transfers = CopyOnWriteArrayList<Int>()

    private fun agent(
        model: ChatModel,
        wrap: suspend (ModelRequest, suspend (ModelRequest) -> ModelResponse) -> ModelResponse = rebuild,
    ): Agent<Unit> = createAgent<Unit> {
        this.model = model
        maxRetries = 0
        tools {
            writeTool<MoneyMove>(
                "transfer", "Move money",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { input, _ -> "transfer:${input.cents}" },
            ) { input, _, _ ->
                transfers += input.cents
                "moved"
            }
        }
        middleware { wrapModelCall(wrap) }
    }

    private fun truncatedTransfer(): FakeStep =
        (FakeStep.toolCall("transfer", buildJsonObject { put("cents", 100) }) as FakeStep.ToolCallStep)
            .withFinishReason(FinishReason.Length)

    @Test
    fun `a wrapModelCall that rebuilds a truncated reply does not run its tool calls`() = runTest {
        val model = FakeModel.ofSteps(truncatedTransfer(), FakeStep.reply("stopped"))
        val result = agent(model).invoke("move 100", context = Unit)
        assertTrue(transfers.isEmpty())
        val output = model.requests[1].messages.filterIsInstance<Message.ToolOutput>().single()
        assertTrue(output.isError)
        assertTrue("finishReason=LENGTH" in output.text, output.text)
        assertEquals("stopped", result.text)
    }

    @Test
    fun `a wrapModelCall that rebuilds a truncated answer still reports it truncated`() = runTest {
        val model = FakeModel.ofSteps((FakeStep.reply("the secret is") as FakeStep.Reply).withFinishReason(FinishReason.Length))
        val result = agent(model).invoke("tell", context = Unit)
        assertEquals("the ****** is", result.text)
        assertEquals(FinishReason.Length, result.finishReason)
    }

    @Test
    fun `a wrapModelCall that rebuilds a refusal does not turn it into an answer`() = runTest {
        val refusing = { FakeModel.ofSteps((FakeStep.reply("") as FakeStep.Reply).withRefusal("I can't help with that.")) }
        val thrown = assertFailsWith<ModelRefusalException> { agent(refusing()).invoke("move 100", context = Unit) }
        assertEquals("KAIT-E117", thrown.code)
        val ported = agent(refusing()).runScope(Unit) {
            model.complete(ModelPortRequest(listOf(Message.User("move 100"))))
        }
        assertEquals("I can't help with that.", ported.refusal)
    }

    @Test
    fun `a wrapModelCall that asks again after a refusal keeps the answer it got`() = runTest {
        val model = FakeModel.ofSteps(
            (FakeStep.reply("") as FakeStep.Reply).withRefusal("I can't help with that."),
            FakeStep.reply("Here is the summary."),
        )
        val result = agent(model) { request, handler ->
            val first = handler(request)
            if (first.refusal != null) ModelResponse(handler(request).message) else first
        }.invoke("summarise", context = Unit)
        assertEquals("Here is the summary.", result.text)
        assertEquals(FinishReason.Stop, result.finishReason)
    }

    @Test
    fun `a wrapModelCall that short-circuits keeps its own finish reason and refusal`() = runTest {
        val model = FakeModel.scripted("unused")
        val cached = agent(model) { _, _ -> ModelResponse(Message.Assistant("cached answer")) }
            .runScope(Unit) { this.model.complete(ModelPortRequest(listOf(Message.User("q")))) }
        assertEquals(FinishReason.Stop, cached.finishReason)
        assertNull(cached.refusal)
        assertTrue(model.requests.isEmpty())
    }
}
