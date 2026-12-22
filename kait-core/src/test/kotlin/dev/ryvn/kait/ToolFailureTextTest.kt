@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.testlogging.CapturedLogs
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.event.Level
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

@Serializable
private data class FailureTextOrder(val sku: String)

class ToolFailureTextTest {
    private val secret = "jdbc:postgresql://db-internal-7/orders password=hunter2"

    private fun callTwice(arguments: JsonObject = buildJsonObject { put("sku", "A-1") }): FakeModel =
        FakeModel.ofSteps(FakeStep.toolCall("orders", arguments), FakeStep.reply("done"))

    private fun FakeModel.toolOutput(): String =
        requests.last().messages.filterIsInstance<Message.ToolOutput>().single().text

    private fun assertWithheld(text: String) {
        assertFalse("db-internal-7" in text, text)
        assertFalse("hunter2" in text, text)
        assertTrue("KAIT-E104" in text, text)
        assertTrue("'orders'" in text, text)
    }

    @Test
    fun `a handler's exception message does not reach the model, only a fixed text with the tool and code`() = runTest {
        val model = callTwice()
        val agent = createAgent {
            this.model = model
            tools { readTool<FailureTextOrder>("orders", "Looks up an order") { throw IllegalStateException(secret) } }
        }

        agent.invoke("look it up")

        assertWithheld(model.toolOutput())
    }

    @Test
    fun `a provider failure inside a tool keeps its request id from the model and gives it to the log`() = runTest {
        CapturedLogs.clear()
        val model = callTwice()
        val agent = createAgent {
            this.model = model
            tools {
                readTool<FailureTextOrder>("orders", "Looks up an order") {
                    throw providerFailure(400, "refused (request id req_secret_9)", null, requestId = "req_secret_9")
                }
            }
        }

        agent.invoke("look it up")

        assertFalse("req_secret_9" in model.requests.last().messages.toString(), model.toolOutput())
        assertTrue("KAIT-E104" in model.toolOutput(), model.toolOutput())
        assertEquals("req_secret_9", CapturedLogs.from("dev.ryvn.kait").single { it.level == Level.WARN }.keyValues["requestId"])
    }

    @Test
    fun `an author's ToolException message reaches the model as written`() = runTest {
        val model = callTwice()
        val agent = createAgent {
            this.model = model
            tools { readTool<FailureTextOrder>("orders", "Looks up an order") { throw ToolException("orders", "SKU A-1 is discontinued.") } }
        }

        agent.invoke("look it up")

        assertEquals("Error: KAIT-E104: SKU A-1 is discontinued.", model.toolOutput())
    }

    @Test
    fun `an argument decoding error still tells the model what to fix`() = runTest {
        val model = callTwice(buildJsonObject { put("item", "A-1") })
        val agent = createAgent {
            this.model = model
            tools { readTool<FailureTextOrder>("orders", "Looks up an order") { "never" } }
        }

        agent.invoke("look it up")

        val text = model.toolOutput()
        assertTrue("Could not parse arguments for tool 'orders'" in text, text)
        assertTrue("'item'" in text, text)
    }

    @Test
    fun `an idempotency key function that throws does not send its message to the model`() = runTest {
        val model = callTwice()
        var ran = false
        val agent = createAgent {
            this.model = model
            tools {
                writeTool<FailureTextOrder>(
                    "orders", "Places an order",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { _, _ -> throw IllegalStateException(secret) },
                ) { _, _, _ -> ran = true; "placed" }
            }
        }

        agent.invoke("order it")

        assertFalse(ran)
        assertWithheld(model.toolOutput())
    }

    @Test
    fun `an approval binding function that throws does not send its message to the model`() = runTest {
        val model = callTwice()
        val agent = createAgent<Unit> {
            this.model = model
            executionStore = InMemoryExecutionStore()
            tools {
                writeTool<FailureTextOrder>(
                    "orders", "Places an order",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { input, _ -> input.sku },
                    approval = requireApproval(
                        principal = { _, _ -> throw IllegalStateException(secret) },
                        tenant = { _, _ -> "acme" },
                        domainVersion = { _, _ -> "1" },
                        approvers = { _, _ -> true },
                        expiresIn = 10.minutes,
                    ),
                ) { _, _, _ -> "placed" }
            }
        }

        agent.start("order it", Unit, "run-1", null, TurnOwner("alice", "acme"))

        assertWithheld(model.toolOutput())
    }

    @Test
    fun `a decider the approver rule stopped accepting is named in the denial's cause, not in what the model reads`() = runTest {
        val owner = TurnOwner("alice", "acme")

        // The write's first attempt fails, and its approver stops being one before the second.
        suspend fun resumed(model: FakeModel, throwErrors: Boolean): Turn {
            val managers = mutableSetOf("manager-bob")
            val agent = createAgent<Unit> {
                this.model = model
                executionStore = InMemoryExecutionStore()
                throwOnToolError = throwErrors
                tools {
                    writeTool<FailureTextOrder>(
                        "orders", "Places an order",
                        allow = { _, _ -> ToolDecision.Allow },
                        idempotencyKey = { input, _ -> input.sku },
                        retry = ToolRetryPolicy.Transient(maxAttempts = 2, initialBackoff = 1.milliseconds),
                        approval = requireApproval(
                            principal = { _, _ -> "alice" },
                            tenant = { _, _ -> "acme" },
                            domainVersion = { _, _ -> "1" },
                            approvers = { _, by -> by in managers },
                            expiresIn = 10.minutes,
                        ),
                    ) { _, _, _ ->
                        managers.clear()
                        throw ToolException("orders", "The desk is busy.")
                    }
                }
            }
            val paused = assertIs<Turn.AwaitingApproval>(agent.start("order it", Unit, "r1", owner = owner))
            return agent.resume("r1", Unit, owner, ApprovalDecision.approve(paused.approvals.single().approvalId, by = "manager-bob"))
        }

        val model = callTwice()
        assertIs<Turn.Completed>(resumed(model, throwErrors = false))
        val thrown = assertFailsWith<ToolDeniedException> { resumed(callTwice(), throwErrors = true) }

        assertTrue("decided by someone the tool's approver rule does not accept" in model.toolOutput(), model.toolOutput())
        assertFalse("manager-bob" in model.requests.last().messages.toString(), model.toolOutput())
        assertFalse("manager-bob" in thrown.message.orEmpty(), thrown.message)
        assertTrue("manager-bob" in thrown.cause?.message.orEmpty(), thrown.cause.toString())
    }

    @Test
    fun `toolErrorText replaces the text for every failure the model reads, and denials keep theirs`() = runTest {
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("orders", buildJsonObject { put("sku", "A-1") }),
            FakeStep.toolCall("refunds", buildJsonObject { put("sku", "A-1") }),
            FakeStep.reply("done"),
        )
        val seen = mutableListOf<Throwable>()
        val agent = createAgent {
            this.model = model
            toolErrorText = { name, error ->
                seen += error
                "Error: $name is unavailable right now."
            }
            tools {
                readTool<FailureTextOrder>("orders", "Looks up an order") { throw IllegalStateException(secret) }
                readTool<FailureTextOrder>("refunds", "Looks up refunds", allow = { _, _ -> ToolDecision.Deny("refunds are closed") }) { _, _ -> "never" }
            }
        }

        agent.invoke("look it up")

        val outputs = model.requests.last().messages.filterIsInstance<Message.ToolOutput>().map { it.text }
        assertEquals(listOf("Error: orders is unavailable right now.", "Error: tool call denied: refunds are closed"), outputs)
        assertEquals(listOf(secret), seen.map { it.message })
    }

    @Test
    fun `an unmanaged tool port withholds a handler's exception message too`() = runTest {
        val tools = ToolsBuilder<Unit>().apply {
            readTool<FailureTextOrder>("orders", "Looks up an order") { throw IllegalStateException(secret) }
        }.build()

        val result = tools.asUnmanagedPort(Unit, "run-1")
            .call(ToolCall("call_1", "orders", buildJsonObject { put("sku", "A-1") }), step = 0, index = 0)

        assertTrue(result.isError)
        assertWithheld(result.text)
    }
}
