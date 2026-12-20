@file:OptIn(dev.ryvn.kait.ExperimentalKaitApi::class)

import dev.ryvn.kait.Agent
import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.ContentPart
import dev.ryvn.kait.Message
import dev.ryvn.kait.UnknownContentPart
import dev.ryvn.kait.contentPartFromJson
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.toJson
import dev.ryvn.kait.BudgetExceededException
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.RepeatIsNewWrite
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Usage
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.withBudget
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@Serializable
data class PublishInput(val text: String)

data class Desk(val canPublish: Boolean)

/** A third-party strategy: a plain suspend function composing two agents, no Kait base class. */
suspend fun draftThenPublish(writer: Agent<Desk>, publisher: Agent<Desk>, task: String, desk: Desk): String {
    val draft = writer.invoke("Draft: $task", context = desk).text
    return publisher.invoke("Publish this draft: $draft", context = desk).text
}

private fun missingRuntime(piece: String) {
    throw AssertionError("Not expressible yet: $piece. Write this step against the new API, then remove this call and the @Ignore.")
}

/** Compiled only against the published artifacts: no friend module, no reflection, no internals. */
class ThirdPartyExtensionTest {

    private val published = CopyOnWriteArrayList<String>()

    /** Asks for the publish tool once when it is offered; otherwise answers. Every call reports 20 tokens. */
    private val model = FakeModel { request ->
        val offered = request.tools.any { it.name == "publish" }
        if (offered && request.messages.none { it is Message.ToolOutput }) {
            ModelResponse(
                Message.Assistant("", listOf(ToolCall("call_1", "publish", buildJsonObject { put("text", "draft") }))),
                Usage(10, 10),
                FinishReason.ToolCalls,
            )
        } else {
            ModelResponse(Message.Assistant("draft"), Usage(10, 10), FinishReason.Stop)
        }
    }

    private val writer = createAgent<Desk> {
        model = this@ThirdPartyExtensionTest.model
        maxRetries = 0
    }

    private val publisher = createAgent<Desk> {
        model = this@ThirdPartyExtensionTest.model
        maxRetries = 0
        tools {
            writeTool<PublishInput>(
                "publish",
                "Publish a draft",
                allow = { _, desk -> if (desk.canPublish) ToolDecision.Allow else ToolDecision.Deny("desk may not publish") },
                idempotencyKey = { input, _ -> "publish:${input.text}" },
            ) { input, _, _ ->
                published += input.text
                "published"
            }
        }
    }

    @Test
    fun thirdPartyStrategyKeepsTheToolGate() = runTest {
        draftThenPublish(writer, publisher, "launch note", Desk(canPublish = false))

        assertEquals(emptyList(), published.toList())
        val denial = model.requests.flatMap { it.messages }.filterIsInstance<Message.ToolOutput>().single()
        assertTrue(denial.isError && denial.text.contains("desk may not publish"), denial.text)
    }

    @Test
    fun thirdPartyStrategyKeepsTheSharedBudget() = runTest {
        assertFailsWith<BudgetExceededException> {
            withBudget(maxTokens = 30) { draftThenPublish(writer, publisher, "launch note", Desk(canPublish = true)) }
        }
        assertEquals(2, model.requests.size)
    }

    @Test
    fun thirdPartyToolAdapterUsesThePublicApiOnly() = runTest {
        val schema = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") { putJsonObject("amount") { put("type", "integer") } }
            putJsonArray("required") { add(JsonPrimitive("amount")) }
        }
        val forwarded = CopyOnWriteArrayList<JsonObject>()
        val adapterModel = FakeModel.ofSteps(
            FakeStep.toolCall("create_invoice", buildJsonObject { put("amount", 10) }),
            FakeStep.reply("denied"),
        )
        val agent = createAgent<Desk> {
            model = adapterModel
            maxRetries = 0
            tools {
                externalTool(
                    "create_invoice", "Create an invoice", schema,
                    allow = { _, desk ->
                        if (desk.canPublish) ToolDecision.Allow
                        else ToolDecision.Deny("not allowed")
                    },
                    idempotencyKey = RepeatIsNewWrite,
                ) { arguments, _, _ ->
                    forwarded += arguments
                    "created"
                }
            }
        }
        assertEquals("denied", agent.invoke("invoice", context = Desk(canPublish = false)).text)
        assertEquals(schema, adapterModel.requests.first().tools.single().parameters)
        assertEquals(emptyList(), forwarded.toList())
    }

    @Test
    fun thirdPartyContentPartAndEventCompileAgainstPublicApi() {
        val chart = object : ContentPart {
            override val type: String get() = "acme.chart"
            override fun payload(): JsonObject = buildJsonObject { put("title", "sales") }
        }
        val message = Message.User("see chart", listOf(chart))
        val decoded = contentPartFromJson(message.parts.single().toJson())
        assertEquals(true, decoded is UnknownContentPart)
        assertEquals("acme.chart", decoded.type)

        val event: AgentEvent = AgentEvent.Custom("acme.progress", buildJsonObject { put("percent", 40) })
        assertEquals(true, event is AgentEvent.Custom)
    }
}
