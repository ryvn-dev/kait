@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.core.toolCallLimitMiddleware
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.reflect.KFunction
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * What a [ToolContract] card says of a stored step and a resume is what the runtime does with a run that stops and goes on.
 * Every such line has its test in [heldBy], and a line that has none fails `every line about a resume has its test`.
 */
class ToolContractResumeTest {
    @Serializable
    private class Order(val id: String, val cents: Int)

    /** The ways a tool is registered that change what its card says of a resume. */
    private enum class Kind(val tool: String) {
        Read("look_up"), NewWrite("pay"), Keyed("pay"), Approved("pay"), Editable("pay"), CallRule("pay"), TurnRule("pay");

        val asks: Boolean get() = this == Approved || this == Editable || rules
        val rules: Boolean get() = this == CallRule || this == TurnRule
    }

    private val writes = Kind.entries - Kind.Read
    private val clock = TestClock(at("10:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val order = buildJsonObject { put("id", "a"); put("cents", 60) }

    /** The calls whose handler ran, by order. */
    private val ran = CopyOnWriteArrayList<String>()

    /** The orders whose `allow`, and those whose rule, was asked. */
    private val allowed = CopyOnWriteArrayList<String>()
    private val asked = CopyOnWriteArrayList<String>()

    private var handler: suspend (Order) -> String = { "did ${it.id}" }
    private var rule: (Int) -> Boolean = { it > 100 }
    private var principal = "alice"
    private var tenant = "acme"
    private var domainVersion = "prices@1"

    private fun ToolsBuilder<Unit>.approvalOf(kind: Kind): ToolApproval<Order, Unit>? {
        val principalOf = { _: Order, _: Unit -> principal }
        val tenantOf = { _: Order, _: Unit -> tenant }
        val versionOf = { _: Order, _: Unit -> domainVersion }
        val approvers: suspend (ApprovalRecord, String) -> Boolean = { _, by -> by == "bob" }
        return when (kind) {
            Kind.Approved -> requireApproval(principalOf, tenantOf, versionOf, approvers, 30.minutes)
            Kind.Editable -> requireApproval(principalOf, tenantOf, versionOf, approvers, 30.minutes, editable = true)
            Kind.CallRule -> requireApproval(
                principalOf, tenantOf, versionOf, approvers, 30.minutes,
                onlyWhen = { order, _ -> asked += order.id; rule(order.cents) },
            )
            Kind.TurnRule -> requireApproval(
                principalOf, tenantOf, versionOf, approvers, 30.minutes,
                because = { order, earlier -> "${(earlier + order).sumOf { it.cents }} cents in this turn" },
                onlyWhen = { order, _, earlier -> asked += order.id; rule((earlier + order).sumOf { it.cents }) },
            )
            else -> null
        }
    }

    private fun ToolsBuilder<Unit>.orderTool(kind: Kind) {
        val allow: suspend (Order, Unit) -> ToolDecision = { order, _ -> allowed += order.id; ToolDecision.Allow }
        val pay: suspend (Order, Unit, String) -> String = { order, _, _ -> ran += order.id; handler(order) }
        when (kind) {
            Kind.Read -> readTool<Order>("look_up", "Look up an order") { order -> ran += order.id; handler(order) }
            Kind.NewWrite -> writeTool<Order>("pay", "Pay an order", allow, WriteRepeat.NewWrite, handler = pay)
            else -> writeTool<Order>("pay", "Pay an order", allow, { order, _ -> order.id }, approvalOf(kind), handler = pay)
        }
    }

    /** A new agent, as another process would build it; [use] are its middleware. */
    private fun agent(
        kind: Kind,
        script: TurnScript = TurnScript(),
        use: List<AgentMiddleware<Unit>> = emptyList(),
        over: ExecutionStore = store,
    ): Agent<Unit> = createAgent<Unit> {
        model = script.model()
        maxRetries = 0
        executionStore = over
        middleware { use.forEach { use(it) } }
        tools { orderTool(kind) }
    }

    private fun call(kind: Kind, id: String, cents: Int = 60): ToolCall =
        ToolCall(id, kind.tool, buildJsonObject { put("id", id); put("cents", cents) })

    /** A limit of one call: on the tool of [kind] alone, and on every tool. */
    private fun limits(kind: Kind) = listOf<() -> AgentMiddleware<Unit>>({ toolCallLimitMiddleware(kind.tool, 1) }, { toolCallLimitMiddleware(1) })

    /** What the card of a tool of [kind] says of it, line by line; [limited] gives it the manifest of an agent with [limits]. */
    private fun lines(kind: Kind, limited: Boolean = false): List<String> {
        val contract = ToolContract(
            "order-tools", reads = listOf("look_up").filter { kind == Kind.Read }, writes = listOf("pay").filter { kind != Kind.Read },
            guarantees = listOf("An order is paid once."), notGuaranteed = listOf("A refund."),
        )
        val tools = ToolsBuilder<Unit>().apply { orderTool(kind) }.build()
        val card = contract.card(tools, if (limited) agent(kind, use = limits(kind).map { it() }).manifest() else null)
        return card.split("\n\n")[1].lines().drop(1).map { it.removePrefix("- ") }
    }

    private fun says(kind: Kind, line: String, limited: Boolean = false) =
        assertTrue(line in lines(kind, limited), "the card of $kind does not say: $line\nIt says:\n${lines(kind, limited).joinToString("\n")}")

    /** Runs [block] as a process that stops where the block calls the function it is given, or that fails. */
    private suspend fun process(block: suspend (stop: suspend () -> Unit) -> Unit): Throwable? = supervisorScope {
        var failure: Throwable? = null
        lateinit var job: Job
        job = launch(start = CoroutineStart.LAZY) {
            try {
                block { job.cancel(); currentCoroutineContext().ensureActive() }
            } catch (e: Throwable) {
                failure = e
            }
        }
        job.join()
        failure
    }

    private fun stopsBefore(id: String, stop: suspend () -> Unit) = object : AgentMiddleware<Unit> {
        override suspend fun wrapToolCall(request: ToolCallRequest, context: Unit, handler: suspend (ToolCallRequest) -> ToolResult): ToolResult {
            if (request.call.id == id) stop()
            return handler(request)
        }
    }

    private fun approvals(turn: Turn): List<PendingApproval> = assertIs<Turn.AwaitingApproval>(turn).approvals

    private fun approve(pending: List<PendingApproval>): Array<ApprovalDecision> =
        pending.map { ApprovalDecision.approve(it.approvalId, by = "bob") }.toTypedArray()

    /** Runs turn [runId] of [script] with everything a person is asked about approved, by [agent]. */
    private suspend fun runTurn(agent: Agent<Unit>, runId: String): Turn {
        val turn = agent.start("Do it", Unit, runId, owner = aliceOwner)
        return if (turn is Turn.AwaitingApproval) agent.resume(runId, Unit, aliceOwner, *approve(turn.approvals)) else turn
    }

    private suspend fun resume(kind: Kind, script: TurnScript, runId: String, vararg decisions: ApprovalDecision): Turn =
        agent(kind, script).resume(runId, Unit, aliceOwner, *decisions)

    private fun outputs(turn: Turn): List<String> =
        assertIs<Turn.Completed>(turn).result.messages.filterIsInstance<Message.ToolOutput>().map { it.text }

    private suspend fun steps(runId: String): List<StepRecord> = store.loadRun(runId)?.steps.orEmpty()

    /** Calls the tool of [kind] with callAfterApproval in run [runId], approved. */
    private suspend fun afterApproval(kind: Kind, runId: String): ToolResult {
        suspend fun called() = agent(kind).runScope(store, runId, Unit) {
            callAfterApproval("step", 1, kind.tool, order, principal, tenant, domainVersion, at("12:00"))
        }
        assertIs<ApprovalCall.Waiting>(called()).approval.let { store.decideApproval(runId, it.approvalId, approved = true, decidedBy = "bob") }
        assertIs<ApprovalCall.Done>(called())
        return assertIs<ApprovalCall.Done>(called()).result
    }

    @Test
    fun `a read is stored by callAfterApproval alone, and a step stores what its block returns`() = runBlocking {
        says(Kind.Read, READ_STORED)

        agent(Kind.Read, TurnScript(calls(call(Kind.Read, "a")))).start("Do it", Unit, "turn", owner = aliceOwner)
        assertEquals(emptyList(), steps("turn"))

        val call = call(Kind.Read, "b")
        agent(Kind.Read).runScope(store, "scope", Unit) {
            tools.call(call, 0, 0)
            readStep<String>("reading", 1, "b") { tools.call(call, 1, 0); "read" }
            durableStep<String>("durable", 1, "b") { tools.call(call, 2, 0); "done" }
        }
        assertEquals(listOf("durable", "reading"), steps("scope").map { it.step.id }.sorted())
        assertFalse("did b" in steps("scope").toString())

        ran.clear()
        assertEquals("did a", afterApproval(Kind.Read, "approved").text)
        assertIs<StepRecord.Completed>(steps("approved").single())
        assertEquals(listOf("a"), ran)
    }

    @Test
    fun `a read runs again on a resume unless the turn had saved its result`() = runBlocking {
        says(Kind.Read, READ_AGAIN)

        val oneReply = TurnScript(calls(call(Kind.Read, "a"), call(Kind.Read, "b")))
        process { stop -> runTurn(agent(Kind.Read, oneReply, listOf(stopsBefore("b", stop))), "unsaved") }
        assertEquals(listOf("a"), ran)
        assertEquals(listOf("did a", "did b"), outputs(resume(Kind.Read, oneReply, "unsaved")))
        assertEquals(listOf("a", "a", "b"), ran.sorted())

        ran.clear()
        val twoReplies = TurnScript(calls(call(Kind.Read, "a")), calls(call(Kind.Read, "b")))
        process { stop -> runTurn(agent(Kind.Read, twoReplies, listOf(stopsBefore("b", stop))), "saved") }
        assertEquals(listOf("did a", "did b"), outputs(resume(Kind.Read, twoReplies, "saved")))
        assertEquals(listOf("a", "b"), ran)
    }

    @Test
    fun `a read in the block of a read step runs with the block until the step has a stored end`() = runBlocking {
        says(Kind.Read, READ_IN_READ_STEP)
        var fails = true
        suspend fun quote() = agent(Kind.Read).runScope(store, "scope", Unit) {
            readStep<String>("quote", 1, "a") {
                tools.call(call(Kind.Read, "a"), 0, 0).text.also { if (fails) throw IOException("connection reset") }
            }
        }

        assertFailsWith<IOException> { quote() }
        assertFailsWith<IOException> { quote() }
        assertEquals(2, ran.size)
        fails = false
        assertEquals("did a", quote())
        assertEquals("did a", quote())
        assertEquals(3, ran.size)
    }

    @Test
    fun `a write of a turn or after approval stores its start before the handler and its end after`() = runBlocking {
        for (kind in writes) {
            says(kind, if (kind.asks) ASKING_WRITE_STORED else WRITE_STORED)
            var runId = "turn-$kind"
            handler = { assertIs<StepRecord.Started>(steps(runId).single()); "did it" }

            assertEquals(listOf("did it"), outputs(runTurn(agent(kind, TurnScript(calls(call(kind, "a", cents = 200)))), runId)))
            assertIs<StepRecord.Completed>(steps(runId).single())
            runId = "after-$kind"
            assertEquals("did it", afterApproval(kind, runId).text)
            assertIs<StepRecord.Completed>(steps(runId).single())
            if (!kind.asks) {
                runId = "stream-$kind"
                agent(kind, TurnScript(calls(call(kind, "a")))).streamTurn("Do it", Unit, runId, owner = aliceOwner).collect()
                assertIs<StepRecord.Completed>(steps(runId).single())
            }
        }
    }

    @Test
    fun `invoke, stream and the tools port store no write, and refuse one that asks a person`() = runBlocking {
        for (kind in writes) {
            says(kind, if (kind.asks) ASKING_WRITE_STORED else WRITE_STORED)
            ran.clear()
            val watched = CutStore(store)
            fun agent() = agent(kind, TurnScript(calls(call(kind, "a"))), over = watched)
            val direct = listOf<suspend () -> Unit>({ agent().invoke("Do it", Unit) }, { agent().stream("Do it", Unit).collect() })
            for (run in direct) {
                if (kind.asks) assertEquals("KAIT-E135", assertFailsWith<KaitConfigurationException> { run() }.code) else run()
            }
            assertEquals(0, watched.writes.get(), "$kind")
            assertEquals(if (kind.asks) 0 else 2, ran.size)

            val port = runCatching { agent(kind).runScope(store, "port-$kind", Unit) { tools.call(call(kind, "a"), 0, 0) } }.exceptionOrNull()
            assertEquals(emptyList(), steps("port-$kind"))
            // A write with no key is not run there either: the port wants a durableStep around it.
            val refusal = if (kind.asks) "KAIT-E135" else if (kind == Kind.NewWrite) "KAIT-E218" else null
            assertEquals(refusal, (port as KaitException?)?.code, "$kind")
            assertEquals(if (kind.asks) 0 else if (kind == Kind.Keyed) 3 else 2, ran.size, "$kind")
        }
    }

    @Test
    fun `a write with a stored end gives that result on a resume and does not run again`() = runBlocking {
        for (kind in writes) for (fails in listOf(false, true)) {
            says(kind, STORED_END)
            ran.clear()
            handler = { if (fails && it.id == "a") throw ToolException("pay", "the order is closed") else "did ${it.id}" }
            val runId = "$kind-$fails"
            val script = TurnScript(calls(call(kind, "a"), call(kind, "b")))
            process { stop -> runTurn(agent(kind, script, listOf(stopsBefore("b", stop))), runId) }
            assertEquals(listOf("a"), ran, runId)

            val outputs = outputs(resume(kind, script, runId))

            assertContains(outputs.first(), if (fails) "the order is closed" else "did a")
            assertEquals(listOf("a", "b"), ran, runId)
        }
    }

    @Test
    fun `a write that started without a stored end does not run again, and its turn completes once it is reconciled`() = runBlocking {
        for (kind in writes) for (stops in listOf(false, true)) for (happened in listOf(false, true)) {
            says(kind, NO_STORED_END)
            ran.clear()
            val runId = "$kind-$stops-$happened"
            val script = TurnScript(calls(call(kind, "a")))
            process { stop ->
                handler = { if (stops) stop(); throw IOException("connection reset") }
                runTurn(agent(kind, script), runId)
            }
            assertIs<StepRecord.Started>(steps(runId).single(), runId)

            repeat(2) {
                val open = assertFailsWith<ExecutionConflictException>(runId) { resume(kind, script, runId) }
                assertEquals("KAIT-E126", open.code)
            }

            val step = steps(runId).single().step
            if (!happened) clock.passWriteLeases()
            if (happened) store.reconcileCompleted(runId, step, "did a") else store.reconcileFailed(runId, step, "nothing was paid")
            assertIs<Turn.Completed>(resume(kind, script, runId))
            assertEquals(listOf("a"), ran, runId)
        }
    }

    @Test
    fun `a write in the block of a read step is refused before its allow check`() = runBlocking {
        for (kind in writes) {
            says(kind, WRITE_IN_READ_STEP)
            val refused = assertFailsWith<KaitConfigurationException> {
                agent(kind).runScope(store, "scope-$kind", Unit) { readStep<String>("quote", 1, "a") { tools.call(call(kind, "a"), 0, 0).text } }
            }
            assertEquals("KAIT-E146", refused.code)
        }
        assertEquals(emptyList(), allowed)
        assertEquals(emptyList(), ran)
    }

    @Test
    fun `no write of a reply runs on a resume while one of its calls waits for a person`() = runBlocking {
        for (kind in writes.filter { it.asks }) {
            says(kind, WAITING)
            val script = TurnScript(calls(call(kind, "a"), call(kind, "b", cents = 120)))
            val pending = approvals(agent(kind, script).start("Do it", Unit, "$kind", owner = aliceOwner))
            assertEquals(if (kind.rules) listOf("b") else listOf("a", "b"), pending.map { it.toolCallId })

            assertEquals(pending, approvals(resume(kind, script, "$kind")))
            if (!kind.rules) assertEquals(listOf("b"), approvals(resume(kind, script, "$kind", *approve(pending.take(1)))).map { it.toolCallId })
            assertEquals(emptyList(), ran)

            assertEquals(listOf("did a", "did b"), outputs(resume(kind, script, "$kind", *approve(pending.takeLast(1)))))
            ran.clear()
        }
    }

    @Test
    fun `a call a person was asked about runs only under an approval that still holds`() = runBlocking {
        val changes = mapOf<String, () -> Unit>(
            "nothing" to {}, "principal" to { principal = "carol" }, "tenant" to { tenant = "other" },
            "domain version" to { domainVersion = "prices@2" }, "expiry" to { clock.set(at("10:30")) },
        )
        for (kind in writes.filter { it.asks }) for ((changed, change) in changes) {
            says(kind, ASKED)
            ran.clear()
            clock.set(at("10:00"))
            principal = "alice"
            tenant = "acme"
            domainVersion = "prices@1"
            val runId = "$kind-$changed"
            val script = TurnScript(calls(call(kind, "a", cents = 200)))
            val pending = approvals(agent(kind, script).start("Do it", Unit, runId, owner = aliceOwner)).single()
            store.decideApproval(runId, pending.approvalId, approved = true, decidedBy = "bob")
            change()

            try {
                resume(kind, script, runId)
            } catch (e: KaitException) {
                assertFalse(changed == "nothing", "$runId: $e")
            }

            assertEquals(if (changed == "nothing") listOf("a") else emptyList(), ran, runId)
        }
        for (kind in writes.filter { it.asks }) {
            ran.clear()
            clock.set(at("10:00"))
            val script = TurnScript(calls(call(kind, "a", cents = 200)))
            val pending = approvals(agent(kind, script).start("Do it", Unit, "$kind-no", owner = aliceOwner)).single()
            val done = resume(kind, script, "$kind-no", ApprovalDecision.reject(pending.approvalId, by = "bob", message = "too much"))
            assertContains(outputs(done).single(), "too much")
            assertEquals(emptyList(), ran)
        }
    }

    @Test
    fun `an approver changes the arguments of a call only where the tool lets them`() = runBlocking {
        val changed = buildJsonObject { put("id", "b"); put("cents", 50) }
        for (kind in writes.filter { it.asks }) {
            says(kind, if (kind == Kind.Editable) CHANGES else NO_CHANGES, limited = true)
            assertFalse(lines(kind).any { it.startsWith("Approver's changes") }, "$kind: said without a manifest")
            ran.clear()
            val runId = "$kind-changed"
            val script = TurnScript(calls(call(kind, "a", cents = 200)))
            val pending = approvals(agent(kind, script).start("Do it", Unit, runId, owner = aliceOwner)).single()
            val withOthers = ApprovalDecision.approve(pending.approvalId, by = "bob", arguments = changed)

            if (kind == Kind.Editable) {
                assertIs<Turn.Completed>(resume(kind, script, runId, withOthers))
                assertEquals(listOf("b"), ran, "the changed arguments ran, once, in place of the model's")
            } else {
                assertEquals("KAIT-E140", assertFailsWith<KaitException> { resume(kind, script, runId, withOthers) }.code)
                assertEquals(emptyList(), ran)
                assertEquals(listOf(pending.approvalId), approvals(resume(kind, script, runId)).map { it.approvalId }, "no decision was recorded")
            }
        }
    }

    @Test
    fun `the stored answer of a rule on each call alone holds on a resume`() = runBlocking {
        says(Kind.CallRule, CALL_RULE)
        says(Kind.CallRule, CALL_RULE_LET_THROUGH)
        val script = TurnScript(calls(call(Kind.CallRule, "a"), call(Kind.CallRule, "b", cents = 60), call(Kind.CallRule, "c", cents = 120)))
        val pending = approvals(agent(Kind.CallRule, script).start("Do it", Unit, "r1", owner = aliceOwner))
        assertEquals(listOf("c"), pending.map { it.toolCallId }, "the calls were added up")
        assertNull(pending.single().because)

        for (answer in listOf(true, false)) {
            rule = { answer }
            assertEquals(pending, approvals(resume(Kind.CallRule, script, "r1")))
        }
        assertIs<Turn.Completed>(resume(Kind.CallRule, script, "r1", *approve(pending)))
        assertEquals(listOf("a", "b", "c"), ran)
        assertEquals(listOf("a", "b", "c"), asked)

        rule = { throw IllegalStateException("no limit is set") }
        for (kind in listOf(Kind.CallRule, Kind.TurnRule)) {
            says(kind, if (kind == Kind.CallRule) CALL_RULE else TURN_RULE)
            val throwing = TurnScript(calls(call(kind, "a")))
            assertEquals(1, approvals(agent(kind, throwing).start("Do it", Unit, "throws-$kind", owner = aliceOwner)).size)
        }
    }

    @Test
    fun `a rule that counts the turn is asked again until a write of the reply started, and only adds a person`() = runBlocking {
        says(Kind.TurnRule, TURN_RULE)
        says(Kind.TurnRule, TURN_RULE_LET_THROUGH)
        val script = TurnScript(calls(call(Kind.TurnRule, "a"), call(Kind.TurnRule, "b")))
        val first = approvals(agent(Kind.TurnRule, script).start("Do it", Unit, "r1", owner = aliceOwner)).single()
        assertEquals("b" to "120 cents in this turn", first.toolCallId to first.because)

        rule = { false }
        assertEquals(listOf(first), approvals(resume(Kind.TurnRule, script, "r1")))
        rule = { true }
        assertEquals(listOf("a", "b"), approvals(resume(Kind.TurnRule, script, "r1")).map { it.toolCallId })
        rule = { false }
        val both = approvals(resume(Kind.TurnRule, script, "r1"))
        assertEquals(listOf("a", "b"), both.map { it.toolCallId })
        assertEquals(emptyList(), ran)
        assertIs<Turn.Completed>(resume(Kind.TurnRule, script, "r1", *approve(both)))
        assertEquals(listOf("a", "b"), ran)

        ran.clear()
        val started = TurnScript(calls(call(Kind.TurnRule, "a"), call(Kind.TurnRule, "b")))
        process { stop -> runTurn(agent(Kind.TurnRule, started, listOf(stopsBefore("b", stop))), "r2") }
        assertEquals(listOf("a"), ran)
        rule = { true }
        assertIs<Turn.Completed>(resume(Kind.TurnRule, started, "r2"))
        assertEquals(listOf("a", "b"), ran)
    }

    @Test
    fun `a call limit goes on over a resume, and the call over it does not run`() = runBlocking {
        for (kind in Kind.entries) for ((index, limit) in limits(kind).withIndex()) {
            says(kind, limited(kind.tool), limited = true)
            ran.clear()
            val runId = "$kind-$index"
            val script = TurnScript(calls(call(kind, "a")), calls(call(kind, "b")))
            process { stop -> runTurn(agent(kind, script, listOf(stopsBefore("b", stop), limit())), runId) }
            assertEquals(listOf("a"), ran)

            val over = assertFailsWith<LimitExceededException> {
                val turn = agent(kind, script, listOf(limit())).resume(runId, Unit, aliceOwner)
                agent(kind, script, listOf(limit())).resume(runId, Unit, aliceOwner, *approve(approvals(turn)))
            }
            assertEquals("KAIT-E102", over.code)
            assertEquals(listOf("a"), ran)
            assertEquals(RunStatus.Finished, store.loadRun(runId)!!.run.status)
        }
    }

    @Test
    fun `the run record holds none of what the card says it leaves out`() = runBlocking {
        for (kind in listOf(Kind.Read, Kind.Keyed)) {
            assertTrue(lines(kind).single { it.startsWith("Run record: ") }.contains("Never"))
            runTurn(agent(kind, TurnScript(calls(call(kind, "order-7")))), "$kind")
            val record = store.runRecord("$kind").toString()
            for (kept in listOf("look_up", "\"pay\"", "order-7", "did ")) assertFalse(kept in record, "$kind: $kept")
        }
    }

    /** The test of each line; the names are checked by the compiler. */
    private val heldBy: Map<String, KFunction<Unit>> = mapOf(
        READ_STORED to ::`a read is stored by callAfterApproval alone, and a step stores what its block returns`,
        READ_AGAIN to ::`a read runs again on a resume unless the turn had saved its result`,
        READ_IN_READ_STEP to ::`a read in the block of a read step runs with the block until the step has a stored end`,
        WRITE_STORED to ::`a write of a turn or after approval stores its start before the handler and its end after`,
        ASKING_WRITE_STORED to ::`invoke, stream and the tools port store no write, and refuse one that asks a person`,
        STORED_END to ::`a write with a stored end gives that result on a resume and does not run again`,
        NO_STORED_END to ::`a write that started without a stored end does not run again, and its turn completes once it is reconciled`,
        WRITE_IN_READ_STEP to ::`a write in the block of a read step is refused before its allow check`,
        WAITING to ::`no write of a reply runs on a resume while one of its calls waits for a person`,
        ASKED to ::`a call a person was asked about runs only under an approval that still holds`,
        CALL_RULE to ::`the stored answer of a rule on each call alone holds on a resume`,
        CALL_RULE_LET_THROUGH to ::`the stored answer of a rule on each call alone holds on a resume`,
        TURN_RULE to ::`a rule that counts the turn is asked again until a write of the reply started, and only adds a person`,
        TURN_RULE_LET_THROUGH to ::`a rule that counts the turn is asked again until a write of the reply started, and only adds a person`,
        CHANGES to ::`an approver changes the arguments of a call only where the tool lets them`,
        NO_CHANGES to ::`an approver changes the arguments of a call only where the tool lets them`,
        limited("look_up") to ::`a call limit goes on over a resume, and the call over it does not run`,
        limited("pay") to ::`a call limit goes on over a resume, and the call over it does not run`,
    )

    @Test
    fun `every line about a resume has its test`() {
        val printed = Kind.entries.flatMap { lines(it) + lines(it, limited = true) }.toSet()
        val elsewhere = setOf("Retries", "Repeated call", "Run record")
        for (line in printed) {
            if (line.substringBefore(":") in elsewhere && "resum" !in line.lowercase()) continue
            assertTrue(line in heldBy, "The card has a line about a resume that no test holds. Run it here, then add it to heldBy: $line")
        }
        assertEquals(emptySet(), heldBy.keys - printed, "no card says this any more")
    }

    private companion object {
        const val READ_STORED = "Stored step: no, except for a call made with callAfterApproval. A readStep or durableStep " +
            "stores what its block returns, not the call."
        const val READ_AGAIN = "On resume: the call runs again, unless the turn had saved its result."
        const val READ_IN_READ_STEP = "In the block of a readStep: runs again whenever the block does, until the step has a stored end."
        private const val STORED = "Stored step: yes in a turn (start, resume, streamTurn) and with callAfterApproval, its " +
            "start before the handler runs and its end after. "
        const val WRITE_STORED = STORED + "No with invoke, stream or a run scope's tools port."
        const val ASKING_WRITE_STORED = STORED + "invoke, stream and a run scope's tools port refuse the call."
        const val STORED_END = "On resume, a call with a stored end: gives that result and does not run again."
        const val NO_STORED_END = "On resume, a call that started and has no stored end: does not run again, and the turn " +
            "does not complete until you reconcile the call (KAIT-E126)."
        const val WRITE_IN_READ_STEP = "In the block of a readStep: refused with KAIT-E146 before its allow check, since the " +
            "block may run again."
        const val WAITING = "On resume, while a call of the reply waits for a person: no write of that reply runs, and the turn waits again."
        const val ASKED = "On resume, a call a person was asked about: runs only under an approval that has not expired, and " +
            "only for the principal, tenant and domain version it was given for."
        const val CALL_RULE = "Approval: in a turn, a rule decides which calls need a person, from each call alone. A " +
            "call it throws for needs one too. The approver gets no reason: PendingApproval.because is null."
        const val CALL_RULE_LET_THROUGH = "On resume, a call the rule let through: the stored answer holds, and the rule is not asked again."
        const val TURN_RULE = "Approval: in a turn, a rule decides which calls need a person, counting the turn's earlier " +
            "calls of this tool. A call it throws for needs one too. It writes its reason for each call: the approver reads it as " +
            "PendingApproval.because."
        const val TURN_RULE_LET_THROUGH = "On resume, a call the rule let through: the rule is asked again as long as no write " +
            "of the reply has started. It can add a person and never takes one away."
        const val CHANGES = "Approver's changes: an approver may approve the call with other arguments. They run in place of " +
            "the model's, once, for the same principal, tenant and domain version."
        const val NO_CHANGES = "Approver's changes: none. An approval with other arguments is refused with KAIT-E140 and no " +
            "decision is recorded."
        fun limited(tool: String) = "Call limit: 1 of this tool in one turn (toolCalls:$tool#1), 1 of all tools in one turn " +
            "(toolCalls#1), counted on over a resume. A call over a limit does not run, and the turn ends with KAIT-E102."
    }
}
