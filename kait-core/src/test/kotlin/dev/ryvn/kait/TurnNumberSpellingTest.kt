@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** Spellings of a JSON number that a double, or a double's own spelling, does not keep, and two that it does. */
internal val amounts = listOf(
    "100", "19.9", "19.90", "100.00", "1e2", "1E+2", "-0", "0.123456789012345678", "9007199254740993", "123456789012345678901234567890",
)

/** A turn's call keeps the digits the model wrote through every save, so the write that runs is the one approved. */
class TurnNumberSpellingTest {
    private val store = InMemoryExecutionStore(clock = TestClock(at("10:00")))
    private val alice = Customer("alice")
    private val schema = buildJsonObject { put("type", "object") }
    private val paid = CopyOnWriteArrayList<String>()

    /** Runs in the gate of the write "note", before it starts. */
    private var beforeNote: suspend () -> Unit = {}

    private fun arguments(amount: String): JsonObject = Json.parseToJsonElement("""{"to":"shop","lines":[{"amount":$amount}]}""").jsonObject

    private fun pay(amount: String, tool: String = "pay"): ToolCall = ToolCall("c1", tool, arguments(amount))

    private fun agent(script: TurnScript): Agent<Customer> = createAgent<Customer> {
        model = script.model()
        executionStore = store
        tools {
            val handler: suspend (JsonObject, Customer, String) -> String = { arguments, _, _ ->
                paid += arguments.toString()
                "paid"
            }
            externalTool(
                "pay", "Pay an amount", schema,
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { _, _ -> "pay" },
                approval = requireApproval(
                    principal = { _, customer -> customer.principal },
                    tenant = { _, _ -> "acme" },
                    domainVersion = { _, _ -> "invoice@1" },
                    approvers = { _, decidedBy -> decidedBy.startsWith("manager-") },
                    expiresIn = 30.minutes,
                ),
                handler = handler,
            )
            externalTool(
                "pay_small", "Pay a small amount", schema,
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { _, _ -> "pay-small" },
                handler = handler,
            )
            externalTool(
                "note", "Note something", schema,
                allow = { _, _ ->
                    beforeNote()
                    ToolDecision.Allow
                },
                idempotencyKey = { _, _ -> "note" },
            ) { _, _, _ -> "noted" }
        }
    }

    /** Runs [block] until the gate of "note" cancels its job, as a process that stops there. */
    private suspend fun stoppedAtNote(block: suspend () -> Unit) {
        kotlinx.coroutines.coroutineScope {
            lateinit var job: Job
            job = launch(start = CoroutineStart.LAZY) { block() }
            beforeNote = {
                job.cancel()
                awaitCancellation()
            }
            job.start()
            job.join()
            assertTrue(job.isCancelled, "the turn ran to its end")
            beforeNote = {}
        }
    }

    private suspend fun paused(script: TurnScript, runId: String): PendingApproval =
        assertIs<Turn.AwaitingApproval>(agent(script).start("Pay it", alice, runId, owner = aliceOwner)).approvals.single()

    @Test
    fun `an approved call runs once with the digits the person approved`() = runBlocking {
        for (amount in amounts) {
            paid.clear()
            val script = TurnScript(calls(pay(amount)))
            val pending = paused(script, "r-$amount")
            assertEquals(arguments(amount).toString(), pending.arguments.toString())
            assertEquals(
                arguments(amount).toString(),
                agent(script).pendingApprovals("r-$amount", aliceOwner).single().arguments.toString(),
                "what another process shows the person",
            )

            val done = assertIs<Turn.Completed>(
                agent(script).resume("r-$amount", alice, aliceOwner, ApprovalDecision.approve(pending.approvalId, by = "manager-bob")),
            )

            assertEquals(listOf(arguments(amount).toString()), paid.toList())
            val sent = script.requests.last().messages.filterIsInstance<Message.Assistant>().single().toolCalls.single()
            assertEquals(arguments(amount).toString(), sent.arguments.toString(), "what the model reads of its own call")
            assertEquals("done", done.result.text)
        }
    }

    @Test
    fun `a rejected call is rejected however its numbers are written`() = runBlocking {
        for (amount in amounts) {
            val script = TurnScript(calls(pay(amount)))
            val pending = paused(script, "r-$amount")

            val done = assertIs<Turn.Completed>(
                agent(script).resume("r-$amount", alice, aliceOwner, ApprovalDecision.reject(pending.approvalId, by = "manager-bob", message = "Too much")),
            )

            assertTrue("Too much" in done.result.messages.filterIsInstance<Message.ToolOutput>().single().text)
            assertEquals(RunStatus.Finished, store.loadRun("r-$amount")!!.run.status)
        }
        assertEquals(emptyList(), paid.toList())
    }

    @Test
    fun `a recorded write is read back and one that had not started runs with the digits the model wrote`() = runBlocking {
        for (amount in amounts) {
            paid.clear()
            val note = ToolCall("n1", "note", buildJsonObject { put("text", "late") })
            val after = TurnScript(calls(pay(amount, "pay_small"), note))
            stoppedAtNote { agent(after).start("Pay it", alice, "after-$amount", owner = aliceOwner) }
            assertEquals(listOf(arguments(amount).toString()), paid.toList())
            assertIs<Turn.Completed>(agent(after).resume("after-$amount", alice, aliceOwner))
            assertEquals(1, paid.size, "the recorded payment of $amount ran again")

            paid.clear()
            val before = TurnScript(calls(note, pay(amount, "pay_small")))
            stoppedAtNote { agent(before).start("Pay it", alice, "before-$amount", owner = aliceOwner) }
            assertEquals(emptyList(), paid.toList())
            assertIs<Turn.Completed>(agent(before).resume("before-$amount", alice, aliceOwner))
            assertEquals(listOf(arguments(amount).toString()), paid.toList())
        }
    }

    /** The JSON of a random value: every form of a number, and the other kinds around it. */
    private fun randomJson(random: Random, depth: Int): String = when (random.nextInt(if (depth == 0) 5 else 7)) {
        0 -> random.nextLong().toString()
        1 -> "${random.nextInt(-999, 999)}.${"%03d".format(random.nextInt(1000))}"
        2 -> "${random.nextInt(1, 9)}.${random.nextInt(100)}${if (random.nextBoolean()) "e" else "E+"}${random.nextInt(400)}"
        3 -> (1..random.nextInt(20, 40)).joinToString("", prefix = "1") { random.nextInt(10).toString() }
        4 -> listOf("true", "false", "null", "\"19.90\"", "\"é\\n\"").random(random)
        5 -> (0..random.nextInt(3)).joinToString(",", "[", "]") { randomJson(random, depth - 1) }
        else -> (0..random.nextInt(3)).joinToString(",", "{", "}") { "\"k$it\":${randomJson(random, depth - 1)}" }
    }

    @Test
    fun `a call's arguments keep their hash through the JSON of the call and of a message, over seeded cases`() {
        val random = Random(20260105)
        val messages = ListSerializer(Message.serializer())
        repeat(2000) { case ->
            val written = Json.parseToJsonElement("""{"value":${randomJson(random, 3)}}""").jsonObject
            val call = ToolCall("c1", "pay", written)
            val history = listOf(Message.Assistant("", listOf(call)))
            val tree: JsonElement = Json.encodeToJsonElement(messages, history)
            val read = listOf(
                Json.decodeFromString(ToolCall.serializer(), Json.encodeToString(ToolCall.serializer(), call)),
                Json.decodeFromJsonElement(ToolCall.serializer(), Json.encodeToJsonElement(ToolCall.serializer(), call)),
                assertIs<Message.Assistant>(Json.decodeFromString(messages, Json.encodeToString(messages, history)).single()).toolCalls.single(),
                assertIs<Message.Assistant>(Json.decodeFromString(messages, tree.toString()).single()).toolCalls.single(),
                assertIs<Message.Assistant>(Json.decodeFromString(messages, Json.encodeToString(JsonElement.serializer(), tree)).single()).toolCalls.single(),
            )
            for (back in read) {
                assertEquals(written.toString(), back.arguments.toString(), "case $case")
                assertEquals(canonicalArgumentsHash(written), canonicalArgumentsHash(back.arguments), "case $case")
            }
        }
    }
}
