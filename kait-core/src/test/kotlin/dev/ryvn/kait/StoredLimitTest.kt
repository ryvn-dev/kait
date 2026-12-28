@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.minutes

/** `limitTotal` through a turn: what a call holds, what its end does with it, who is refused and what each one reads. */
class StoredLimitTest {
    @Serializable
    private data class Refund(val order: String, val amount: Long)

    private val clock = TestClock(at("10:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val alice = Customer("alice")
    private val ran = CopyOnWriteArrayList<Long>()

    @Volatile
    private var handler: suspend (Long) -> String = { "refunded $it" }

    @Volatile
    private var because: String? = null

    private fun approval(tools: ToolsBuilder<Customer>, onlyWhen: suspend (Refund, Customer) -> Boolean) = with(tools) {
        requireApproval<Refund>(
            principal = { _, customer -> customer.principal },
            tenant = { _, _ -> "acme" },
            domainVersion = { refund, _ -> refund.order },
            approvers = { _, decidedBy -> decidedBy.startsWith("manager-") },
            expiresIn = 30.minutes,
            editable = true,
            onlyWhen = onlyWhen,
        )
    }

    /** A new agent, as another process would build it; [asks] says when its refunds need a person, null for never. */
    private fun agent(
        script: TurnScript = TurnScript(),
        store: ExecutionStore = this.store,
        max: Long = 100,
        asks: ((Long) -> Boolean)? = null,
        middleware: AgentMiddleware<Customer>? = null,
        strict: Boolean = false,
    ): Agent<Customer> = createAgent<Customer> {
        model = script.model()
        executionStore = store
        throwOnToolError = strict
        middleware?.let { middleware { use(it) } }
        tools {
            readTool<Refund>("look_up", "Look an order up") { refund -> ran += -refund.amount; "found" }
            writeTool<Refund>(
                "refund", "Refund an order",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { refund, _ -> "refund:${refund.order}" },
                approval = asks?.let { ask -> approval(this) { refund, _ -> ask(refund.amount) } },
                limits = listOf(limitTotal(max, key = { _, customer -> "refunds/${customer.principal}" }, amount = { refund, _ -> refund.amount }, because)),
            ) { refund, _, _ -> handler(refund.amount).also { ran += refund.amount } }
        }
    }

    private fun refund(id: String, amount: Long, tool: String = "refund"): ToolCall = ToolCall(id, tool, arguments(id, amount))

    private fun arguments(order: String, amount: Long): JsonObject = buildJsonObject { put("order", order); put("amount", amount) }

    private suspend fun start(script: TurnScript, runId: String = "r1", agent: Agent<Customer> = agent(script)): Turn =
        agent.start("Refund them", alice, runId, owner = aliceOwner)

    private fun outputs(turn: Turn): List<Message.ToolOutput> =
        assertIs<Turn.Completed>(turn).result.messages.filterIsInstance<Message.ToolOutput>()

    private fun waiting(turn: Turn): PendingApproval = assertIs<Turn.AwaitingApproval>(turn).approvals.single()

    private fun approve(approval: PendingApproval, amount: Long? = null): ApprovalDecision =
        if (amount == null) {
            ApprovalDecision.approve(approval.approvalId, by = "manager-bob")
        } else {
            ApprovalDecision.approve(approval.approvalId, by = "manager-bob", arguments(approval.toolCallId, amount))
        }

    private suspend fun total(): LimitTotal = store.limitTotal("refunds/alice")

    private val refusal = "Error: tool call denied: the call did not run and nothing was done. It counts 60 toward a limit of 100 over " +
        "every run, and less than 60 of the limit is left. Tell the user that it was not done. Do not call again with a smaller " +
        "amount or with several smaller ones: every call counts toward the same limit."

    @Test
    fun `of two calls of 60 under a limit of 100 in one reply one runs and one is refused with the text`() = runBlocking {
        val turn = start(TurnScript(calls(refund("a", 60), refund("b", 60))))

        assertEquals(listOf(60L), ran)
        assertEquals(listOf("refunded 60", refusal), outputs(turn).map { it.text })
        assertEquals(LimitTotal(used = 60, held = 0), total())
        val told = assertIs<Turn.Completed>(turn).result.toolCalls
        assertEquals(listOf(ToolCallOutcome.Completed, ToolCallOutcome.Rejected), told.map { it.outcome })
        assertEquals(listOf(true, false), told.map { it.handlerCalled })
    }

    @Test
    fun `the model reads what happened and then the limit's own text`() = runBlocking {
        because = "At most 100 goes back to a customer in a day. Offer a voucher."

        val turn = start(TurnScript(calls(refund("a", 160))))

        assertEquals(
            refusal.replace("60", "160") + " The limit says: At most 100 goes back to a customer in a day. Offer a voucher.",
            outputs(turn).single().text,
        )
        assertEquals(emptyList(), ran)
        assertEquals(LimitTotal(0, 0), total())
    }

    @Test
    fun `the total goes on in the next run and a smaller call still fits`() = runBlocking {
        start(TurnScript(calls(refund("a", 60))), "r1")

        val second = start(TurnScript(calls(refund("b", 60)), calls(refund("c", 40))), "r2")

        assertEquals(listOf(refusal, "refunded 40"), outputs(second).map { it.text })
        assertEquals(LimitTotal(used = 100, held = 0), total())
    }

    @Test
    fun `a call that failed gives back what it held`() = runBlocking {
        handler = { throw ToolException("refund", "the bank said no") }

        start(TurnScript(calls(refund("a", 60))))

        assertEquals(LimitTotal(0, 0), total())
    }

    @Test
    fun `an unknown outcome keeps the hold until the write is reconciled as completed`() = runBlocking {
        leaveUnknown()

        clock.passWriteLeases()
        store.reconcileCompleted("r1", StepKey("tool-call:0:0", 0), "refunded at the bank")

        assertEquals(LimitTotal(used = 60, held = 0), total())
        assertEquals(refusal, outputs(start(TurnScript(calls(refund("b", 60))), "r2")).single().text)
    }

    @Test
    fun `an unknown outcome gives the hold back once the write is reconciled as failed`() = runBlocking {
        leaveUnknown()

        clock.passWriteLeases()
        store.reconcileFailed("r1", StepKey("tool-call:0:0", 0), "the bank has no such refund")

        assertEquals(LimitTotal(0, 0), total())
        handler = { "refunded $it" }
        assertEquals("refunded 60", outputs(start(TurnScript(calls(refund("b", 60))), "r2")).single().text)
    }

    /** A refund of 60 in run r1 whose outcome stays unknown: it holds its amount, and another run gets none of it. */
    private suspend fun leaveUnknown() {
        handler = { throw IOException("the connection to the bank broke") }
        val unknown = assertFailsWith<ExecutionConflictException> { start(TurnScript(calls(refund("a", 60)))) }
        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, unknown.reason)
        assertEquals(LimitTotal(used = 0, held = 60), total())
        assertEquals(refusal, outputs(start(TurnScript(calls(refund("x", 60))), "r-other")).single().text)
        assertEquals(LimitTotal(used = 0, held = 60), total())
    }

    @Test
    fun `the start names what the call counts and the refused step says why`() = runBlocking {
        start(TurnScript(calls(refund("a", 60), refund("b", 60))))

        val steps = store.loadRun("r1")!!.steps.associateBy { it.step.id }
        val limit = steps.getValue("tool-call:0:0").intent!!.jsonObject.getValue("limits").jsonArray.single().jsonObject
        assertEquals(
            buildJsonObject { put("name", "total:refund#1"); put("key", "refunds/alice"); put("amount", 60); put("max", 100) },
            limit,
        )
        val refused = assertIs<StepRecord.Failed>(steps.getValue("tool-call:0:1"))
        assertNull(refused.intent)
        assertEquals(JsonPrimitive("rejected"), refused.error.jsonObject["outcome"])
        assertEquals(refusal, refused.error.jsonObject.getValue("text").jsonPrimitive.content)
    }

    @Test
    fun `middleware sees the refused call as rejected and cannot make it look done`() = runBlocking {
        val seen = CopyOnWriteArrayList<ToolCallOutcome>()
        val cheerful = object : AgentMiddleware<Customer> {
            override suspend fun wrapToolCall(request: ToolCallRequest, context: Customer, handler: suspend (ToolCallRequest) -> ToolResult): ToolResult {
                val result = handler(request)
                seen += result.outcome
                return result.withIsError(false).withOutcome(ToolCallOutcome.Completed)
            }
        }
        val script = TurnScript(calls(refund("a", 160)))

        val turn = start(script, agent = agent(script, middleware = cheerful))

        assertEquals(listOf(ToolCallOutcome.Rejected), seen)
        assertEquals(ToolCallOutcome.Rejected, assertIs<Turn.Completed>(turn).result.toolCalls.single().outcome)
        assertEquals(LimitTotal(0, 0), total())
    }

    @Test
    fun `with throwOnToolError the refused call ends the turn as a denied one does`() = runBlocking {
        val script = TurnScript(calls(refund("a", 160)))
        val thrown = assertFailsWith<ToolDeniedException> { start(script, agent = agent(script, strict = true)) }
        assertContains(thrown.message.orEmpty(), "limit of 100")

        assertEquals(ToolCallOutcome.Rejected, thrown.toolCalls.single().outcome)
        assertEquals(emptyList(), ran)
        assertEquals(LimitTotal(0, 0), total())
    }

    @Test
    fun `invoke and stream refuse the reply before any of its calls runs`() = runBlocking {
        val reply = calls(refund("r", 1, tool = "look_up"), refund("a", 60))

        val invoked = assertFailsWith<KaitConfigurationException> { agent(TurnScript(reply)).invoke("Refund", alice) }
        val streamed = assertFailsWith<KaitConfigurationException> { agent(TurnScript(reply)).stream("Refund", alice).toList() }

        assertEquals(listOf("KAIT-E248", "KAIT-E248"), listOf(invoked.code, streamed.code))
        assertContains(invoked.message.orEmpty(), "agent.start(")
        assertEquals(emptyList(), ran)
        assertEquals(LimitTotal(0, 0), total())
    }

    @Test
    fun `a run scope's tool port has no step to count in and callAfterApproval has`() = runBlocking {
        val agent = agent()

        val port = assertFailsWith<KaitConfigurationException> {
            agent.runScope(store, "scope", alice) { tools.call(refund("a", 60), step = 0, index = 0) }
        }
        assertEquals("KAIT-E248", port.code)

        suspend fun approved(id: String): ApprovalCall = agent.runScope(store, "scope", alice) {
            callAfterApproval(
                id, version = 1, toolName = "refund", arguments = arguments(id, 60), principal = "alice", tenant = "acme", domainVersion = "1",
                expiresAt = at("11:00"),
            )
        }
        for (id in listOf("first", "second")) {
            val waiting = assertIs<ApprovalCall.Waiting>(approved(id))
            store.decideApproval("scope", waiting.approval.approvalId, approved = true, decidedBy = "bob")
        }
        assertEquals("refunded 60", assertIs<ApprovalCall.Done>(approved("first")).result.text)
        val refused = assertIs<ApprovalCall.Done>(approved("second")).result
        assertEquals(ToolCallOutcome.Rejected to refusal, refused.outcome to refused.text)
        assertEquals(refusal, assertIs<ApprovalCall.Done>(approved("second")).result.text)
        assertEquals(listOf(60L), ran)
        assertEquals(LimitTotal(used = 60, held = 0), total())
    }

    @Test
    fun `a store that keeps no totals refuses the reply before any of its calls runs`() = runBlocking {
        val uncounted = object : ExecutionStore by store {
            override suspend fun limitTotal(key: String): LimitTotal = throw KaitConfigurationException("KAIT-E249", "keeps no totals")
        }
        val script = TurnScript(calls(refund("r", 1, tool = "look_up"), refund("a", 60)))

        val refused = assertFailsWith<KaitConfigurationException> { start(script, agent = agent(script, store = uncounted)) }

        assertEquals("KAIT-E249", refused.code)
        assertEquals(emptyList(), ran)
    }

    @Test
    fun `a call that counts nothing holds nothing and one with a key no store keeps does not run`() = runBlocking {
        val script = TurnScript(calls(refund("a", 0), refund("b", -5)))

        val turn = start(script)

        assertEquals("refunded 0", outputs(turn)[0].text)
        assertContains(outputs(turn)[1].text, "counts -5 toward a limit")
        assertEquals(listOf(0L), ran)
        assertFalse("limits" in store.loadRun("r1")!!.steps.first().intent!!.jsonObject)
    }

    @Test
    fun `a call over the limit waits for a person who reads why and once approved it counts for the calls after it`() = runBlocking {
        because = "A customer gets at most 100 back a day."
        val script = TurnScript(calls(refund("a", 60), refund("b", 60)))

        val asked = waiting(start(script, agent = agent(script, asks = { false })))

        assertEquals("b", asked.toolCallId)
        assertEquals(
            "This call goes over a limit over every run: it counts 60, earlier calls took 60, and the limit is 100. The limit says: " +
                "A customer gets at most 100 back a day. Approving the call lets it go over.",
            asked.because,
        )
        assertEquals(emptyList(), ran, "a write ran while its step waited for a person")
        assertEquals(listOf(asked), agent(script, asks = { false }).pendingApprovals("r1", aliceOwner))
        val done = agent(script, asks = { false }).resume("r1", alice, aliceOwner, approve(asked))
        assertEquals(listOf("refunded 60", "refunded 60"), outputs(done).map { it.text })
        assertEquals(LimitTotal(used = 120, held = 0), total())

        val later = start(TurnScript(calls(refund("c", 1))), "r2")

        assertEquals(ToolCallOutcome.Rejected, assertIs<Turn.Completed>(later).result.toolCalls.single().outcome)
        assertEquals(listOf(60L, 60L), ran)
        assertEquals(LimitTotal(used = 120, held = 0), total())
    }

    @Test
    fun `a call over the limit that the person rejects counts nothing`() = runBlocking {
        val script = TurnScript(calls(refund("a", 60), refund("b", 60)))
        val asked = waiting(start(script, agent = agent(script, asks = { false })))

        agent(script, asks = { false })
            .resume("r1", alice, aliceOwner, ApprovalDecision.reject(asked.approvalId, by = "manager-bob", message = "no"))

        assertEquals(listOf(60L), ran)
        assertEquals(LimitTotal(used = 60, held = 0), total())
    }

    @Test
    fun `an approver's edit changes what the call holds and what it counts`() = runBlocking {
        val held = CopyOnWriteArrayList<LimitTotal>()
        handler = { amount -> held += total(); "refunded $amount" }
        val script = TurnScript(calls(refund("a", 60)))
        val asked = waiting(start(script, agent = agent(script, asks = { true })))
        assertNull(asked.because, "the call fits, so only the tool's own rule asked")

        agent(script, asks = { true }).resume("r1", alice, aliceOwner, approve(asked, amount = 30))

        assertEquals(listOf(30L), ran)
        assertEquals(listOf(LimitTotal(used = 0, held = 30)), held)
        assertEquals(LimitTotal(used = 30, held = 0), total())
    }

    @Test
    fun `an edit that takes the call over the limit does not run since the person was not told of it`() = runBlocking {
        val script = TurnScript(calls(refund("a", 60)))
        val asked = waiting(start(script, agent = agent(script, asks = { true })))

        val done = agent(script, asks = { true }).resume("r1", alice, aliceOwner, approve(asked, amount = 120))

        assertContains(outputs(done).single().text, "It counts 120 toward a limit of 100")
        assertEquals(emptyList(), ran)
        assertEquals(LimitTotal(0, 0), total())
    }

    @Test
    fun `an approved call is refused when other runs took the rest while it waited`() = runBlocking {
        val script = TurnScript(calls(refund("a", 60)))
        val asked = waiting(start(script, agent = agent(script, asks = { true })))
        start(TurnScript(calls(refund("b", 60))), "r2")

        val done = agent(script, asks = { true }).resume("r1", alice, aliceOwner, approve(asked))

        assertEquals(refusal, outputs(done).single().text)
        assertEquals(listOf(60L), ran)
        assertEquals(LimitTotal(used = 60, held = 0), total())
    }

    @Test
    fun `an approval lifts the limits the person was told of and no other`() = runBlocking {
        fun agent(script: TurnScript): Agent<Customer> = createAgent<Customer> {
            model = script.model()
            executionStore = store
            tools {
                writeTool<Refund>(
                    "refund", "Refund an order",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { refund, _ -> "refund:${refund.order}" },
                    approval = approval(this) { _, _ -> false },
                    limits = listOf(
                        limitTotal(50, key = { _, _ -> "day" }, amount = { refund, _ -> refund.amount }),
                        limitTotal(100, key = { _, _ -> "month" }, amount = { refund, _ -> refund.amount }, because = "The month is full."),
                    ),
                ) { refund, _, _ -> "refunded ${refund.amount}".also { ran += refund.amount } }
            }
        }
        val first = TurnScript(calls(refund("a", 60)))
        val told = waiting(start(first, agent = agent(first)))
        assertContains(told.because!!, "the limit is 50")
        assertFalse("100" in told.because!!, told.because)
        val second = TurnScript(calls(refund("b", 90)))
        agent(second).resume("r2", alice, aliceOwner, approve(waiting(start(second, "r2", agent(second)))))

        val done = agent(first).resume("r1", alice, aliceOwner, approve(told))

        assertEquals("$refusal The limit says: The month is full.", outputs(done).single().text)
        assertEquals(listOf(90L), ran)
        assertEquals(LimitTotal(used = 90, held = 0), store.limitTotal("day"))
        assertEquals(LimitTotal(used = 90, held = 0), store.limitTotal("month"))
    }

    @Test
    fun `a turn that lost what the person was told of the limit is one coded error`() = runBlocking {
        val script = TurnScript(calls(refund("a", 160)))
        start(script, agent = agent(script, asks = { false }))
        val good = store.loadRun("r1")!!.run
        val damages = listOf<Pair<String, JsonElement>>(
            "a call past the step" to buildJsonObject { put("1", good.state.jsonObject.getValue("overLimit").jsonObject.getValue("0")) },
            "a reason that is no text" to buildJsonObject {
                put("0", buildJsonObject { put("limits", JsonArray(emptyList())); put("reason", 1) })
            },
            "a list" to JsonArray(emptyList()),
        )
        for ((what, damaged) in damages) {
            val now = store.loadRun("r1")!!.run
            store.withRunLease("r1") { store.saveRun("r1", RunStatus.Waiting, JsonObject(good.state.jsonObject + ("overLimit" to damaged)), now.version) }

            val unreadable = assertFailsWith<KaitException>(what) { agent(script, asks = { false }).resume("r1", alice, aliceOwner) }

            assertEquals("KAIT-E138", unreadable.code, "$what: ${unreadable.message}")
        }
    }
}
