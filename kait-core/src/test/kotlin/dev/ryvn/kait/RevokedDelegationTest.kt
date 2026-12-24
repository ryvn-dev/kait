@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.MAX_RUN_EVENTS
import dev.ryvn.kait.core.childRunId
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What a resumed parent whose own check now refuses the delegation does with a child run that stopped: work the child has
 * not started never starts, and what it did is told as it is recorded.
 */
class RevokedDelegationTest {
    private val alice = Customer("alice")
    private val child: String = childRunId("r1", 0, 0)
    private val step = StepKey("tool-call:0:0", 0)
    private val clock = TestClock(at("10:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val shop = Shop()

    /** Reserves the lamp, then the chair, both in one step when [together], then answers. */
    private fun twoItems(together: Boolean = false): ChatModel = FakeModel { request ->
        shop.childRequests.incrementAndGet()
        val left = listOf("lamp", "chair").drop(request.messages.count { it is Message.ToolOutput })
        val calls = left.map { ToolCall("c-$it", "reserve", buildJsonObject { put("item", it) }) }.take(if (together) 2 else 1)
        if (calls.isEmpty()) ModelResponse(Message.Assistant("done")) else callsWithUsage(Usage(5, 2), *calls.toTypedArray())
    }

    private fun allowing(child: Agent<Customer>, over: ExecutionStore = store) = shop.parent(over, child)

    /** The parent whose own check, its `allow` or a restriction, now refuses every delegation. */
    private fun refusing(
        child: Agent<Customer>,
        byRestriction: Boolean = false,
        over: ExecutionStore = store,
        configure: AgentBuilder<Customer>.() -> Unit = {},
    ): Agent<Customer> {
        val deny: suspend (String, Customer) -> ToolDecision = { _, _ -> ToolDecision.Deny("no more delegation") }
        if (!byRestriction) return shop.parent(over, child, allow = deny, configure = configure)
        return shop.parent(store, child) { restrictTools("desk") { _, _ -> ToolDecision.Deny("no more delegation") } }
    }

    private fun approval(paused: Turn): ApprovalDecision =
        ApprovalDecision.approve(assertIs<Turn.AwaitingApproval>(paused).approvals.single().approvalId, by = "manager-bob")

    /** How the delegation ended, which the events, the parent's record and its model must agree on. */
    private suspend fun told(events: List<TurnEvent>): Pair<ToolCallOutcome, String> {
        val finished = events.mapNotNull { (it as? TurnEvent.Progress)?.event as? AgentEvent.ToolFinished }.single { it.name == "stock" }
        val read = assertIs<Turn.Completed>(events.last()).result.messages.filterIsInstance<Message.ToolOutput>().last()
        assertEquals(listOf(read.text, read.isError, recordedEnd("r1")), listOf(finished.result, finished.isError, finished.outcome.name))
        return finished.outcome to read.text
    }

    /** How a delegation ended whose end the resume of [events] found in the parent's record: its model reads it, and no event tells of it again. */
    private suspend fun readBack(events: List<TurnEvent>): Pair<String?, String> {
        assertTrue(events.none { ((it as? TurnEvent.Progress)?.event as? AgentEvent.ToolFinished)?.name == "stock" }, "$events")
        val read = assertIs<Turn.Completed>(events.last()).result.messages.filterIsInstance<Message.ToolOutput>().last()
        assertTrue(read.isError, read.text)
        return recordedEnd("r1") to read.text
    }

    /** The outcome run [runId]'s record gives the last call that moved, or null while it has not ended. */
    private suspend fun recordedEnd(runId: String): String? = store.runRecord(runId)["events"]!!.jsonArray.map { it.jsonObject }
        .last { it["kind"]!!.jsonPrimitive.content == "tool.moved" }["outcome"]?.jsonPrimitive?.content

    @Test
    fun `an approved write of a waiting child does not run once the parent refuses the delegation`() = runBlocking {
        for (byRestriction in listOf(false, true)) {
            val runId = "restriction-$byRestriction"
            val waiting = shop.child(store, approval = true)
            val decision = approval(allowing(waiting).start("Buy", alice, runId, owner = aliceOwner))
            val asked = shop.childRequests.get()

            val done = refusing(waiting, byRestriction).resume(runId, alice, aliceOwner, decision)

            val read = assertIs<Turn.Completed>(done, runId).result.messages.filterIsInstance<Message.ToolOutput>().last()
            assertTrue(read.isError && "no more delegation" in read.text, "$runId: ${read.text}")
            assertEquals(emptyList(), shop.reserved, runId)
            assertEquals(asked, shop.childRequests.get(), runId)
        }
    }

    @Test
    fun `a refused delegation that did nothing is rejected on every surface`() = runBlocking {
        val waiting = shop.child(store, approval = true)
        val decision = approval(allowing(waiting).start("Buy", alice, "r1", owner = aliceOwner))

        val told = told(refusing(waiting).streamResume("r1", alice, aliceOwner, decision).toList())

        assertEquals(ToolCallOutcome.Rejected to "Error: tool call denied: no more delegation", told)
    }

    @Test
    fun `a write that landed before the refusal is named on every surface and the next one does not run`() = runBlocking {
        val buying = shop.child(store, approval = true, model = twoItems())
        val first = approval(allowing(buying).start("Buy", alice, "r1", owner = aliceOwner))
        val second = approval(allowing(buying).resume("r1", alice, aliceOwner, first))
        assertEquals(listOf("lamp"), shop.reserved)

        val (outcome, text) = told(refusing(buying).streamResume("r1", alice, aliceOwner, second).toList())

        assertEquals(ToolCallOutcome.Unknown, outcome)
        assertTrue("no more delegation" in text && "took effect: 'reserve'" in text, text)
        assertEquals(listOf("lamp"), shop.reserved)
    }

    @Test
    fun `a parent that throws tool errors names the write that landed before the refusal`() = runBlocking {
        val buying = shop.child(store, approval = true, model = twoItems())
        val first = approval(allowing(buying).start("Buy", alice, "r1", owner = aliceOwner))
        allowing(buying).resume("r1", alice, aliceOwner, first)
        val strict = refusing(buying) { throwOnToolError = true }

        repeat(2) {
            val events = mutableListOf<TurnEvent>()
            val thrown = assertFailsWith<UnknownToolOutcomeException> { strict.streamResume("r1", alice, aliceOwner).collect { events += it } }

            assertTrue("took effect: 'reserve'" in thrown.message!!, thrown.message)
            assertTrue(generateSequence<Throwable>(thrown) { it.cause }.any { it is ToolDeniedException }, "$thrown")
            val outcomes = events.mapNotNull { ((it as? TurnEvent.Progress)?.event as? AgentEvent.ToolFinished)?.outcome }
            assertTrue(outcomes.all { it == ToolCallOutcome.Unknown }, "$outcomes")
        }
        assertEquals(listOf("lamp"), shop.reserved)
        assertEquals(RunStatus.Waiting, store.loadRun(child)!!.run.status)
    }

    /** Fails as a process that died once the start, or the end, of the first write was stored. */
    private fun dyingAt(started: Boolean): RunLeases = object : RunLeases by store {
        override suspend fun startStep(runId: String, step: StepKey, intent: JsonElement, expectedVersion: Long): Long =
            store.startStep(runId, step, intent, expectedVersion).also { check(!started) { "died" } }

        override suspend fun completeStep(runId: String, step: StepKey, result: JsonElement, expectedVersion: Long): Long =
            store.completeStep(runId, step, result, expectedVersion).also { error("died") }
    }

    @Test
    fun `the second write of a step does not run after a refusal, and the first is told once its outcome is known`() = runBlocking {
        for (started in listOf(false, true)) {
            val runId = if (started) "r1" else "completed"
            val dying = dyingAt(started)
            assertFailsWith<IllegalStateException> {
                allowing(shop.child(dying, model = twoItems(together = true)), dying).start("Buy", alice, runId, owner = aliceOwner)
            }
            shop.reserved.clear()
            val later = refusing(shop.child(store, model = twoItems(together = true)))

            if (started) {
                val running = assertFailsWith<ExecutionConflictException> { later.resume(runId, alice, aliceOwner) }
                clock.set(at("23:00"))
                val unknown = assertFailsWith<ExecutionConflictException> { later.resume(runId, alice, aliceOwner) }
                assertEquals(ExecutionConflictReason.StepRunning to child, running.reason to running.runId)
                assertEquals(ExecutionConflictReason.StepOutcomeUnknown to child, unknown.reason to unknown.runId)
                store.withRunLease(child) { store.reconcileCompleted(child, step, "the lamp") }
            }
            val done = assertIs<Turn.Completed>(later.resume(runId, alice, aliceOwner), runId)

            val read = done.result.messages.filterIsInstance<Message.ToolOutput>().last().text
            assertTrue("no more delegation" in read && "took effect: 'reserve'" in read, "$runId: $read")
            assertEquals(emptyList(), shop.reserved, runId)
        }
    }

    @Test
    fun `a child whose write landed and that has nothing left to start is read back`() = runBlocking {
        shop.onChildModel = { if (shop.reserved.isNotEmpty()) throw ProviderException(503, "busy") }
        val buying = shop.child(store)
        assertFailsWith<ProviderException> { allowing(buying).start("Buy", alice, "r1", owner = aliceOwner) }
        shop.onChildModel = {}

        val told = told(refusing(buying).streamResume("r1", alice, aliceOwner).toList())

        assertEquals(ToolCallOutcome.Completed to "reserved the lamp", told)
        assertEquals(listOf("lamp"), shop.reserved)
    }

    @Test
    fun `a child that stopped before its first call is refused`() = runBlocking {
        shop.onChildModel = { throw ProviderException(503, "busy") }
        val buying = shop.child(store)
        assertFailsWith<ProviderException> { allowing(buying).start("Buy", alice, "r1", owner = aliceOwner) }
        shop.onChildModel = {}

        val (outcome, _) = told(refusing(buying).streamResume("r1", alice, aliceOwner).toList())

        assertEquals(ToolCallOutcome.Rejected, outcome)
        assertEquals(emptyList(), shop.reserved)
    }

    /** Nothing is left of the runs [below] a parent that refused its delegation: none can be resumed or decided on. */
    private suspend fun assertGivenUp(case: String, vararg below: String) {
        for (run in below) assertEquals(RunStatus.Finished, store.loadRun(run)!!.run.status, "$case: $run")
        assertEquals(emptyList(), store.listResumableRuns(10).map { it.runId }, case)
        assertEquals(emptyList(), store.listApprovals(10).map { it.approvalId }, case)
        for (asked in below.flatMap { store.loadRun(it)!!.approvals }.filter { it.state == ApprovalState.Pending }) {
            val late = assertFailsWith<ExecutionConflictException>(case) {
                store.decideApproval(asked.binding.runId, asked.approvalId, approved = true, decidedBy = "manager-bob")
            }
            assertEquals(ExecutionConflictReason.RunFinished, late.reason, case)
        }
    }

    @Test
    fun `a refused delegation finishes the child run it leaves, and the approvals that run asked for go with it`() = runBlocking {
        val waiting = shop.child(store, approval = true)
        allowing(waiting).start("Buy", alice, "r1", owner = aliceOwner)
        assertEquals(1, store.listApprovals(10).size)
        told(refusing(waiting).streamResume("r1", alice, aliceOwner).toList())
        assertGivenUp("waiting", child)

        shop.onChildModel = { throw ProviderException(503, "busy") }
        val stopped = shop.child(store)
        assertFailsWith<ProviderException> { allowing(stopped).start("Buy", alice, "r2", owner = aliceOwner) }
        shop.onChildModel = {}
        assertIs<Turn.Completed>(refusing(stopped).resume("r2", alice, aliceOwner))
        assertGivenUp("stopped", childRunId("r2", 0, 0))

        val middle = allowing(waiting)
        allowing(middle).start("Buy", alice, "r3", owner = aliceOwner)
        assertIs<Turn.Completed>(refusing(middle).resume("r3", alice, aliceOwner))
        val below = childRunId("r3", 0, 0)
        assertGivenUp("two down", below, childRunId(below, 0, 0))
        assertEquals(emptyList(), shop.reserved)
    }

    @Test
    fun `a run above still reads what a refused delegation below it wrote`() = runBlocking {
        val buying = shop.child(store, approval = true, model = twoItems())
        val first = approval(allowing(allowing(buying)).start("Buy", alice, "r1", owner = aliceOwner))
        val second = approval(allowing(allowing(buying)).resume("r1", alice, aliceOwner, first))

        val done = assertIs<Turn.Completed>(allowing(refusing(buying)).resume("r1", alice, aliceOwner, second))

        assertTrue("took effect: 'reserve'" in done.result.text, done.result.text)
        for (run in listOf(child, childRunId(child, 0, 0))) {
            assertTrue("\"tool\":\"reserve\"" in store.loadRun(run)!!.run.state.toString(), "the receipt of $run names the write")
        }
        assertEquals(listOf("lamp"), shop.reserved)
        assertGivenUp("middle", child, childRunId(child, 0, 0))
    }

    @Test
    fun `a refusal that was saved before the process died finishes the child on the next resume`() = runBlocking {
        val waiting = shop.child(store, approval = true)
        allowing(waiting).start("Buy", alice, "r1", owner = aliceOwner)
        val dying = WatchedStore(store) { runId, status, _ -> if (runId == child && status == RunStatus.Finished) error("died") }
        val refusal: suspend (String, Customer) -> ToolDecision = { _, _ -> ToolDecision.Deny("no more delegation") }
        val died = runCatching { shop.parent(dying, shop.child(dying, approval = true), allow = refusal).resume("r1", alice, aliceOwner) }
        assertEquals("died", died.exceptionOrNull()?.message)

        val done = assertIs<Turn.Completed>(allowing(waiting).resume("r1", alice, aliceOwner))

        assertTrue("no more delegation" in done.result.text, done.result.text)
        assertEquals(emptyList(), shop.reserved)
        assertGivenUp("died", child)
    }

    @Test
    fun `a refusal that ends the parent's turn finishes the child run it leaves`() = runBlocking {
        val waiting = shop.child(store, approval = true)
        allowing(waiting).start("Buy", alice, "r1", owner = aliceOwner)

        val events = mutableListOf<TurnEvent>()
        assertFailsWith<ToolDeniedException> {
            refusing(waiting) { throwOnToolError = true }.streamResume("r1", alice, aliceOwner).collect { events += it }
        }

        assertEquals(RunStatus.Finished, store.loadRun("r1")!!.run.status)
        assertGivenUp("thrown", child)
        val told = events.mapNotNull { ((it as? TurnEvent.Progress)?.event as? AgentEvent.ToolFinished)?.outcome }
        assertEquals(listOf(ToolCallOutcome.Rejected), told)
        assertEquals("Rejected", recordedEnd("r1"))
    }

    @Test
    fun `a refusal that ends a turn whose record is full still finishes the child run it leaves`() = runBlocking {
        val waiting = shop.child(store, approval = true)
        allowing(waiting).start("Buy", alice, "r1", owner = aliceOwner)
        val filler = buildJsonObject {
            put("v", 1)
            put("kind", "error.raised")
            put("data", buildJsonObject { put("code", "KAIT-E104") })
            put("refs", buildJsonObject { })
        }
        store.withRunLease("r1") {
            val left = MAX_RUN_EVENTS.toInt() - store.runRecord("r1")["events"]!!.jsonArray.size
            repeat(left) { store.appendRunEvent("r1", UUID.randomUUID().toString(), filler) }
        }

        assertFailsWith<ToolDeniedException> { refusing(waiting) { throwOnToolError = true }.resume("r1", alice, aliceOwner) }

        assertEquals(RunStatus.Finished, store.loadRun("r1")!!.run.status)
        assertGivenUp("full", child)
    }

    @Test
    fun `an approved write two agents down does not run once the root refuses the delegation`() = runBlocking {
        val middle = allowing(shop.child(store, approval = true))
        val decision = approval(allowing(middle).start("Buy", alice, "r1", owner = aliceOwner))

        val (outcome, _) = told(refusing(middle).streamResume("r1", alice, aliceOwner, decision).toList())

        assertEquals(ToolCallOutcome.Rejected, outcome)
        assertEquals(emptyList(), shop.reserved)
    }

    /** Where a process dies: a change of run r1 or of its child run that is not stored. */
    private enum class Lost { ChildCreated, ChildFinished, EndRecorded, TurnFinished }

    /** The recording [store] as a process sees it that dies at [at], or at its save of run r1 after [saves] others. */
    private fun dying(at: Lost?, saves: Int = Int.MAX_VALUE): RunLeases = object : RunRecords by store, RunLeases {
        private val saved = AtomicInteger()

        override suspend fun <T> withRunLease(runId: String, block: suspend () -> T): T = store.withRunLease(runId, block)

        override suspend fun checkRunLease(runId: String) = store.checkRunLease(runId)

        override suspend fun saveRun(runId: String, status: RunStatus, state: JsonElement, expectedVersion: Long): Long {
            val change = when {
                runId == child && expectedVersion == RunSnapshot.NO_VERSION -> Lost.ChildCreated
                status != RunStatus.Finished -> null
                else -> if (runId == child) Lost.ChildFinished else Lost.TurnFinished
            }
            if (change != null && change == at || runId == "r1" && saved.getAndIncrement() == saves) throw IOException("died")
            return store.saveRun(runId, status, state, expectedVersion)
        }

        override suspend fun appendRunEvent(runId: String, eventId: String, event: JsonObject) {
            val from = event["data"]!!.jsonObject["from"]?.jsonPrimitive?.content
            if (at == Lost.EndRecorded && runId == "r1" && from == "Executing") throw IOException("died")
            store.appendRunEvent(runId, eventId, event)
        }
    }

    /** Resumes r1, whose [agent] throws tool errors: what it threw, and how each event said that the delegation ended. */
    private suspend inline fun <reified T : Throwable> thrownBy(agent: Agent<Customer>): Pair<T, List<ToolCallOutcome>> {
        val events = mutableListOf<TurnEvent>()
        val thrown = assertFailsWith<T> { agent.streamResume("r1", alice, aliceOwner).collect { events += it } }
        return thrown to events.mapNotNull { ((it as? TurnEvent.Progress)?.event as? AgentEvent.ToolFinished)?.outcome }
    }

    /** Middleware of a parent that throws [error] instead of handing its work on, or [after] the child returned. */
    private fun AgentBuilder<Customer>.throwing(after: Boolean = false, error: () -> Exception) = middleware {
        wrapToolCall { request, handler ->
            if (after) handler(request)
            throw error()
        }
    }

    @Test
    fun `a refusal that could not finish the child run does not end the call, and a resume that is allowed runs it`() = runBlocking {
        val decision = approval(allowing(shop.child(store, approval = true)).start("Buy", alice, "r1", owner = aliceOwner))
        val dying = dying(Lost.ChildFinished)
        val refused = refusing(shop.child(dying, approval = true), over = dying) { throwOnToolError = true }
        assertFailsWith<IOException> { refused.resume("r1", alice, aliceOwner) }

        val told = told(allowing(shop.child(store, approval = true)).streamResume("r1", alice, aliceOwner, decision).toList())

        assertEquals(ToolCallOutcome.Completed to "reserved the lamp", told)
        assertEquals(listOf("lamp"), shop.reserved)
    }

    @Test
    fun `a refusal that could not finish the child run is the call's end once a resume refuses it again`() = runBlocking {
        allowing(shop.child(store, approval = true)).start("Buy", alice, "r1", owner = aliceOwner)
        val dying = dying(Lost.ChildFinished)
        val first = shop.parent(dying, shop.child(dying, approval = true)) { throwing { IllegalStateException("closed") } }
        assertFailsWith<IOException> { first.resume("r1", alice, aliceOwner) }

        val (_, told) = thrownBy<ToolDeniedException>(refusing(shop.child(store, approval = true)) { throwOnToolError = true })

        assertEquals(listOf(ToolCallOutcome.Rejected) to "Rejected", told to recordedEnd("r1"))
        assertGivenUp("refused again", "r1", child)
    }

    @Test
    fun `a delegation refused by a middleware stays refused when its turn could not be finished`() = runBlocking {
        val refusals = listOf(ToolDeniedException("stock", "closed"), LimitExceededException("one task a day"), IllegalStateException("closed"))
        for (refusal in refusals) {
            val case = refusal::class.simpleName!!
            val ended = if (refusal is IllegalStateException) ToolCallOutcome.Failed else ToolCallOutcome.Rejected
            RevokedDelegationTest().run {
                allowing(shop.child(store, approval = true)).start("Buy", alice, "r1", owner = aliceOwner)
                val dying = dying(Lost.TurnFinished)
                val refused = shop.parent(dying, shop.child(dying, approval = true)) { throwing { refusal } }
                assertEquals(refusal::class, runCatching { refused.resume("r1", alice, aliceOwner) }.exceptionOrNull()!!::class)
                assertEquals(listOf(RunStatus.Waiting, RunStatus.Finished), listOf("r1", child).map { store.loadRun(it)!!.run.status }, case)
                assertEquals(ended.name, recordedEnd("r1"), case)

                val (outcome, text) = readBack(allowing(shop.child(store, approval = true)).streamResume("r1", alice, aliceOwner).toList())

                assertEquals(ended.name, outcome, case)
                assertTrue("nothing more of it will run" in text, "$case: $text")
                assertEquals(emptyList(), shop.reserved, case)
                assertGivenUp(case, "r1", child)
            }
        }
    }

    @Test
    fun `a delegation that stays refused has one end wherever the resume that says so stops`() = runBlocking {
        for (saves in 0..20) {
            val stopped = RevokedDelegationTest().run {
                allowing(shop.child(store, approval = true)).start("Buy", alice, "r1", owner = aliceOwner)
                val first = dying(Lost.TurnFinished)
                val refused = shop.parent(first, shop.child(first, approval = true)) { throwing { ToolDeniedException("stock", "closed") } }
                assertFailsWith<ToolDeniedException> { refused.resume("r1", alice, aliceOwner) }
                val second = dying(null, saves)
                val stop = runCatching { allowing(shop.child(second, approval = true), second).resume("r1", alice, aliceOwner) }.exceptionOrNull()
                if (stop != null) {
                    assertIs<IOException>(stop)
                    val turn = assertIs<Turn.Completed>(allowing(shop.child(store, approval = true)).resume("r1", alice, aliceOwner))
                    assertTrue("nothing more of it will run" in turn.result.text, "$saves: ${turn.result.text}")
                }
                assertEquals("Rejected", recordedEnd("r1"), "$saves")
                assertEquals(emptyList(), shop.reserved, "$saves")
                assertGivenUp("$saves", "r1", child)
                stop != null
            }
            if (!stopped) {
                assertTrue(saves >= 2, "the resume stopped at $saves of its saves")
                return@runBlocking
            }
        }
        error("no resume finished the turn")
    }

    @Test
    fun `a refusal that ends a turn that could not be finished ends it again on the next resume, which is allowed`() = runBlocking {
        allowing(shop.child(store, approval = true)).start("Buy", alice, "r1", owner = aliceOwner)
        val dying = dying(Lost.TurnFinished)
        val refused = refusing(shop.child(dying, approval = true), over = dying) { throwOnToolError = true }
        assertFailsWith<ToolDeniedException> { refused.resume("r1", alice, aliceOwner) }
        assertEquals("Rejected", recordedEnd("r1"))

        val again = shop.parent(store, shop.child(store, approval = true)) { throwOnToolError = true }
        val (_, told) = thrownBy<ToolDeniedException>(again)

        assertEquals(emptyList<ToolCallOutcome>() to "Rejected", told to recordedEnd("r1"), "the resume that recorded the end told of it")
        assertEquals(emptyList(), shop.reserved)
        assertGivenUp("ended again", "r1", child)
    }

    @Test
    fun `a refusal that finished the child run and was not recorded is recorded by the next resume, whatever that says`() = runBlocking {
        val next: List<Pair<ToolCallOutcome, RevokedDelegationTest.() -> Agent<Customer>>> = listOf(
            ToolCallOutcome.Failed to { allowing(shop.child(store, approval = true)) },
            ToolCallOutcome.Failed to { refusing(shop.child(store, approval = true)) },
            ToolCallOutcome.Failed to { refusing(shop.child(store, approval = true)) { throwOnToolError = true } },
            ToolCallOutcome.Rejected to { refusing(shop.child(store, approval = true)) { throwing { ToolDeniedException("stock", "closed") } } },
        )
        for ((case, resumed) in next.withIndex()) {
            RevokedDelegationTest().run {
                allowing(shop.child(store, approval = true)).start("Buy", alice, "r1", owner = aliceOwner)
                val dying = dying(Lost.EndRecorded)
                val refused = refusing(shop.child(dying, approval = true), over = dying) { throwOnToolError = true }
                assertFailsWith<IOException> { refused.resume("r1", alice, aliceOwner) }
                assertNull(recordedEnd("r1"), "$case")
                assertEquals(RunStatus.Finished, store.loadRun(child)!!.run.status, "$case")

                val events = mutableListOf<TurnEvent>()
                val thrown = runCatching { resumed.second(this).streamResume("r1", alice, aliceOwner).collect { events += it } }.exceptionOrNull()

                val told = events.mapNotNull { ((it as? TurnEvent.Progress)?.event as? AgentEvent.ToolFinished)?.outcome }
                assertEquals(listOf(resumed.first) to resumed.first.name, told to recordedEnd("r1"), "$case: $thrown")
                assertEquals(listOf(false, false, true, true)[case], thrown is KaitException, "$case: $thrown")
                assertEquals(emptyList(), shop.reserved, "$case")
                assertGivenUp("$case", "r1", child)
            }
        }
    }

    @Test
    fun `a delegation refused before its child run was created creates none on the next resume, which is allowed`() = runBlocking {
        val creating = dying(Lost.ChildCreated)
        assertFailsWith<IOException> { allowing(shop.child(creating), creating).start("Buy", alice, "r1", owner = aliceOwner) }
        val dying = dying(Lost.TurnFinished)
        val refused = refusing(shop.child(dying), over = dying) { throwOnToolError = true }
        assertFailsWith<ToolDeniedException> { refused.resume("r1", alice, aliceOwner) }
        assertEquals("Rejected", recordedEnd("r1"))

        val (outcome, _) = readBack(allowing(shop.child(store)).streamResume("r1", alice, aliceOwner).toList())

        assertEquals(ToolCallOutcome.Rejected.name, outcome)
        assertNull(store.loadRun(child))
        assertEquals(0 to emptyList<String>(), shop.childRequests.get() to shop.reserved)
        assertGivenUp("never created", "r1")
    }

    @Test
    fun `a child that failed for good keeps that end when its turn could not be finished and a middleware refuses it later`() = runBlocking {
        shop.onChildModel = { throw ProviderException(400, "bad request") }
        val dying = dying(Lost.TurnFinished)
        val failed = shop.parent(dying, shop.child(dying)) { throwing(after = true) { IllegalStateException("the audit log is down") } }
        assertFailsWith<IllegalStateException> { failed.start("Buy", alice, "r1", owner = aliceOwner) }
        assertEquals("Failed", recordedEnd("r1"))
        val spent = store.loadRun(child)!!.run.version

        val later = shop.parent(store, shop.child(store)) { throwing { ToolDeniedException("stock", "closed") } }
        val events = later.streamResume("r1", alice, aliceOwner).toList()

        assertEquals(ToolCallOutcome.Failed.name, readBack(events).first)
        assertEquals(3, assertIs<Turn.Completed>(events.last()).result.providerAttempts, "the child's one attempt is counted once")
        assertEquals(spent, store.loadRun(child)!!.run.version)
        assertGivenUp("failed", "r1", child)
    }
}
