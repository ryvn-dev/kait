import dev.ryvn.kait.Agent
import dev.ryvn.kait.BudgetExceededException
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Usage
import dev.ryvn.kait.createAgent
import dev.ryvn.kait.test.FakeModel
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
import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@Serializable
data class PublishInput(val text: String)

data class Desk(val canPublish: Boolean)

/** A third-party strategy: a plain suspend function composing two agents, no Kait base class. */
suspend fun draftThenPublish(writer: Agent<Desk>, publisher: Agent<Desk>, task: String, desk: Desk): String {
    val draft = writer.invoke("Draft: $task", desk).text
    return publisher.invoke("Publish this draft: $draft", desk).text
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
        if (offered && request.messages.none { it is Message.ToolResult }) {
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
        retries = 0
    }

    private val publisher = createAgent<Desk> {
        model = this@ThirdPartyExtensionTest.model
        retries = 0
        tools {
            writeTool<PublishInput>(
                "publish",
                "Publish a draft",
                allow = { _, desk -> if (desk.canPublish) ToolDecision.Allow else ToolDecision.Deny("desk may not publish") },
            ) { input ->
                published += input.text
                "published"
            }
        }
    }

    @Test
    fun thirdPartyStrategyKeepsTheToolGate() = runTest {
        draftThenPublish(writer, publisher, "launch note", Desk(canPublish = false))

        assertEquals(emptyList(), published.toList())
        val denial = model.requests.flatMap { it.messages }.filterIsInstance<Message.ToolResult>().single()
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
    @Ignore("No public factory registers a tool with an external JSON schema; kait-mcp still compiles as a friend module of kait-core.")
    fun thirdPartyToolAdapterUsesThePublicApiOnly() = runTest {
        // Given an external tool listing (an MCP server or an OpenAPI operation) named create_invoice
        //   with the JSON schema below, and an application allow check that denies the caller.
        // When a third-party adapter, compiled against the published artifacts only,
        //   registers it inside createAgent { tools { ... } } through a public factory for dynamic tools.
        // Then the model is offered exactly this schema, arguments that violate it are rejected before execution,
        //   the call passes the same allow check and restrictTools rules as a local tool,
        //   and a denied call never reaches the adapter.
        val schema = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") { putJsonObject("amount") { put("type", "integer") } }
            putJsonArray("required") { add(JsonPrimitive("amount")) }
        }
        val forwarded = CopyOnWriteArrayList<JsonObject>()
        missingRuntime("a public factory for tools with an external JSON schema and a gated executor")
        assertEquals(schema, model.requests.single().tools.single().parameters)
        assertEquals(emptyList(), forwarded.toList())
    }
}
