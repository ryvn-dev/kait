@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.childRunId
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.toolCallLimitMiddleware
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/** What a run says of its tool calls: on its result and on what it failed with. */
class RunToolCallsTest {
    private val clock = TestClock(at("10:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val desk = TurnDesk()
    private val alice = Customer("alice")

    /** Answers a search in Porto and a note that says "cached" without calling the tool. */
    private val answering = object : AgentMiddleware<Customer> {
        override suspend fun wrapToolCall(
            request: ToolCallRequest,
            context: Customer,
            handler: suspend (ToolCallRequest) -> ToolResult,
        ): ToolResult = when {
            request.arguments["city"] == JsonPrimitive("Porto") -> ToolResult(request.call.id, "cached")
            request.arguments["text"] == JsonPrimitive("cached") -> ToolResult(request.call.id, "noted before")
            else -> handler(request)
        }
    }

    private val porto = ToolCall("c2", "search_hotels", buildJsonObject { put("city", "Porto") })
    private val fly = ToolCall("c4", "fly", JsonObject(emptyMap()))

    private fun yes(id: String) = ApprovalDecision.approve(id, by = "manager-bob")

    private fun no(id: String) = ApprovalDecision.reject(id, by = "manager-bob", message = "No.")

    private suspend fun start(agent: Agent<Customer>): Turn = agent.start("Book it", alice, "r1", owner = aliceOwner)

    private suspend fun resume(agent: Agent<Customer>, vararg decisions: ApprovalDecision): Turn =
        agent.resume("r1", alice, aliceOwner, *decisions)

    private suspend fun pausedOn(agent: Agent<Customer>): List<String> =
        assertIs<Turn.AwaitingApproval>(start(agent)).approvals.map { it.approvalId }

    /** The result of an agent that asks for [replies] in turn, then answers, in a run without a store. */
    private suspend fun answered(vararg replies: ModelResponse, use: List<AgentMiddleware<Customer>> = listOf(answering)): AgentResult =
        desk.agent(TurnScript(*replies).model(), null, booking = BookingTool.Plain, use = use).invoke("Go", alice)

    /** What each call was, without what it returned, which `ToolContentRunTest` checks, and what is not known of it, which `UnknownWritesOnAStore` checks. */
    private val List<RunToolCall>.facts: List<RunToolCall> get() = map { it.withContent(null).withUnknown(null) }

    private fun read(run: String, at: String, id: String?, outcome: ToolCallOutcome = ToolCallOutcome.Completed, called: Boolean = true, tool: String = "search_hotels") =
        RunToolCall(run, StepKey("tool-call:$at", 0), tool, writes = false, outcome, called).withToolCallId(id)

    private fun write(run: String, at: String, id: String?, key: String?, outcome: ToolCallOutcome = ToolCallOutcome.Completed, called: Boolean = true, tool: String = "add_note") =
        RunToolCall(run, StepKey("tool-call:$at", 0), tool, writes = true, outcome, called).withToolCallId(id).withIdempotencyKey(key)

    @Test
    fun `a result lists every call in the model's order, with how it ended`() = runBlocking {
        desk.restriction = { if (it.call.name == "create_booking") ToolDecision.Deny("not today") else ToolDecision.Allow }

        val result = answered(calls(search("c1"), porto, note("c3", "one"), fly, book("c5")), calls(note("c1", "cached")))

        val run = result.runId
        assertEquals(
            listOf(
                read(run, "0:0", "c1"),
                read(run, "0:1", "c2", called = false),
                write(run, "0:2", "c3", "note:alice:one"),
                read(run, "0:3", "c4", ToolCallOutcome.Rejected, called = false, tool = "fly"),
                write(run, "0:4", "c5", null, ToolCallOutcome.Rejected, called = false, tool = "create_booking"),
                write(run, "1:0", "c1", "note:alice:cached", called = false),
            ),
            result.toolCalls.facts,
        )
        assertTrue(result.allToolCallsRecorded)
    }

    @Test
    fun `every write completed only when each one asked for did, by its last call, and there was one`() = runBlocking {
        val failures = ArrayDeque<Exception>()
        desk.onNote = { failures.removeFirstOrNull()?.let { throw it } }
        fun failed() = ToolException("add_note", "the notebook is locked")

        suspend fun answer(failing: List<Exception>, vararg replies: ModelResponse): Boolean {
            failures.clear()
            failures.addAll(failing)
            return answered(*replies).allWritesCompleted
        }

        assertTrue(answer(emptyList(), calls(note("c1", "one"), search("c2"), note("c3", "two"))), "two writes completed")
        assertTrue(answer(listOf(failed()), calls(note("c1", "one")), calls(note("c2", "one"))), "failed, then completed under the same key")
        assertFalse(answer(listOf(failed()), calls(note("c1", "one")), calls(note("c2", "two"))), "failed, then another write completed")
        assertFalse(answer(listOf(failed()), calls(note("c1", "one"))), "failed")
        assertFalse(answer(listOf(IOException("dropped")), calls(note("c1", "one"))), "outcome unknown")
        assertFalse(answer(emptyList(), calls(search("c1"))), "no write")
        assertFalse(answer(emptyList()), "no call")
        assertFalse(answer(emptyList(), calls(note("c1", "one"), note("c2", "cached"))), "one answered by a middleware")
        desk.restriction = { if (it.call.name == "create_booking") ToolDecision.Deny("not today") else ToolDecision.Allow }
        assertFalse(answer(emptyList(), calls(book("c1")), calls(note("c2", "one"))), "one refused")
        desk.restriction = { ToolDecision.Allow }
        assertFalse(
            answer(emptyList(), calls(note("c1", "one"), ToolCall("c2", "add_note", JsonObject(emptyMap())))), "one with arguments that are not valid",
        )
    }

    @Test
    fun `a write that completed and was then refused under the same key did not go through last`() = runBlocking {
        var left = 1
        desk.restriction = { if (it.call.name != "add_note" || left-- > 0) ToolDecision.Allow else ToolDecision.Deny("once is enough") }

        assertFalse(answered(calls(note("c1", "one")), calls(note("c2", "one"))).allWritesCompleted)
    }

    @Test
    fun `a turn that paused lists the calls it made before the pause, who answered them included`() = runBlocking {
        val script = TurnScript(calls(search("c1"), porto, book("c3")), calls(note("c4", "one")))
        fun agent() = desk.agent(script.model(), store, use = listOf(answering))
        val id = pausedOn(agent()).single()

        val done = assertIs<Turn.Completed>(resume(agent(), yes(id))).result

        assertEquals(
            listOf(
                read("r1", "0:0", "c1"),
                read("r1", "0:1", "c2", called = false),
                write("r1", "0:2", "c3", "book:alice:hotel-1:200", tool = "create_booking"),
                write("r1", "1:0", "c4", "note:alice:one"),
            ),
            done.toolCalls.facts,
        )
        assertTrue(done.allToolCallsRecorded)
        assertTrue(done.allWritesCompleted)
    }

    @Test
    fun `a write a person rejected is in the list and keeps the answer false`() = runBlocking {
        val script = TurnScript(calls(book("c1"), book("c2", hotel = "hotel-2")))
        fun agent() = desk.agent(script.model(), store)
        val (first, second) = pausedOn(agent())

        val done = assertIs<Turn.Completed>(resume(agent(), yes(first), no(second))).result

        assertEquals(
            listOf(
                write("r1", "0:0", "c1", "book:alice:hotel-1:200", tool = "create_booking"),
                write("r1", "0:1", "c2", null, ToolCallOutcome.Rejected, called = false, tool = "create_booking"),
            ),
            done.toolCalls.facts,
        )
        assertFalse(done.allWritesCompleted)
    }

    @Test
    fun `a write that was unknown and is reconciled counts as its step says`() = runBlocking {
        desk.onNote = { throw IOException("the connection dropped") }
        val script = TurnScript(calls(note("c1", "one")))
        assertFailsWith<ExecutionConflictException> { start(desk.agent(script.model(), store)) }
        store.reconcileCompleted("r1", StepKey("tool-call:0:0", 0), "noted")

        val done = assertIs<Turn.Completed>(resume(desk.agent(script.model(), store))).result

        assertEquals(listOf(write("r1", "0:0", "c1", "note:alice:one")), done.toolCalls.facts)
        assertTrue(done.allWritesCompleted)
    }

    @Test
    fun `an unknown write has the text its model read as its content, and why it is not known`() = runBlocking {
        desk.onNote = { throw IOException("the connection dropped") }
        val script = TurnScript(calls(note("c1", "one")))
        val told = assertFailsWith<ExecutionConflictException> { start(desk.agent(script.model(), store)) }.toolCalls.single()
        val unknown = assertNotNull(told.unknown)
        assertEquals("note:alice:one" to UnknownWhy.NoCheck, unknown.key to unknown.why)
        assertEquals("Error: ${unknown.forTheModel}", told.content?.text)

        val plain = answered(calls(note("c1", "one"))).toolCalls.single()
        assertEquals(WriteOutcome.Unknown("note:alice:one", UnknownWhy.NoCheck, since = null, leaseUntil = null), plain.unknown)
        assertEquals("Error: ${unknown.forTheModel}", plain.content?.text)
    }

    @Test
    fun `work handed to a child agent names the child's run, and nobody says its writes all completed`() = runBlocking {
        val shop = Shop()

        val done = assertIs<Turn.Completed>(start(shop.parent(store, shop.child(store)))).result

        val handed = done.toolCalls.single()
        assertEquals(
            listOf("stock", true, ToolCallOutcome.Completed, true, childRunId("r1", 0, 0)),
            listOf(handed.toolName, handed.writes, handed.outcome, handed.handlerCalled, handed.childRunId),
        )
        assertFalse(done.allWritesCompleted)
        assertTrue(done.allToolCallsRecorded)
    }

    /** Stores turn r1 again as the released version would have left it. */
    private suspend fun asTheReleasedVersionStored(vararg changes: Pair<String, JsonElement>) {
        val stored = store.loadRun("r1")!!.run
        store.withRunLease("r1") { store.saveRun("r1", stored.status, asFormatFive(stored.state.jsonObject, *changes), stored.version) }
    }

    @Test
    fun `the calls an earlier version made are not recorded, and no answer is given over them`() = runBlocking {
        val script = TurnScript(calls(note("c1", "one")), calls(search("c2"), book("c3")), calls(note("c4", "two")))
        fun agent() = desk.agent(script.model(), store)
        val id = pausedOn(agent()).single()
        asTheReleasedVersionStored()

        val done = assertIs<Turn.Completed>(resume(agent(), yes(id))).result

        assertFalse(done.allToolCallsRecorded)
        assertFalse(done.allWritesCompleted, "both writes that are known completed, and the first one is not known")
        assertEquals(
            listOf(
                write("r1", "1:1", "c3", "book:alice:hotel-1:200", tool = "create_booking"),
                write("r1", "2:0", "c4", "note:alice:two"),
            ),
            done.toolCalls.facts,
        )
    }

    @Test
    fun `a turn an earlier version stored at a later model call says that it does not know its calls`() = runBlocking {
        var down = true
        val model = FakeModel { request ->
            when {
                request.messages.none { it is Message.ToolOutput } -> calls(note("c1", "one"))
                down -> throw ProviderException(503, "busy")
                request.messages.count { it is Message.ToolOutput } == 1 -> calls(note("c2", "two"))
                else -> ModelResponse(Message.Assistant("done"))
            }
        }
        fun agent() = desk.agent(model, store) { maxRetries = 0 }
        assertFailsWith<ProviderException> { start(agent()) }
        asTheReleasedVersionStored()

        val again = assertFailsWith<ProviderException> { resume(agent()) }
        assertEquals(emptyList(), again.toolCalls)
        assertFalse(again.allToolCallsRecorded)
        down = false
        val done = assertIs<Turn.Completed>(resume(agent())).result

        assertEquals(listOf(write("r1", "1:0", "c2", "note:alice:two")), done.toolCalls.facts)
        assertFalse(done.allToolCallsRecorded)
        assertFalse(done.allWritesCompleted)
    }

    @Test
    fun `a read a middleware answered before an earlier version paused is named as one that ran, and is not in the list`() = runBlocking {
        val script = TurnScript(calls(porto, book("c3")), calls(search("c4")))
        fun agent() = desk.agent(script.model(), store, use = listOf(answering)) { maxSteps = 2 }
        val id = pausedOn(agent()).single()
        asTheReleasedVersionStored()

        val stopped = assertFailsWith<MaxStepsExceededException> { resume(agent(), yes(id)) }

        assertEquals(listOf("search_hotels", "create_booking"), stopped.completedToolCalls)
        assertEquals(listOf("create_booking"), stopped.toolCalls.map { it.toolName })
        assertFalse(stopped.allToolCallsRecorded)
    }

    @Test
    fun `a turn an earlier version stored before its first call has all its calls recorded`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        fun agent() = desk.agent(script.model(), store)
        val id = pausedOn(agent()).single()
        asTheReleasedVersionStored()

        val done = assertIs<Turn.Completed>(resume(agent(), yes(id))).result

        assertTrue(done.allToolCallsRecorded)
        assertTrue(done.allWritesCompleted)
        assertEquals(listOf("create_booking"), done.toolCalls.map { it.toolName })
    }

    @Test
    fun `a run that fails has its calls on the exception`() = runBlocking {
        val asks = arrayOf(calls(note("c1", "one"), porto), calls(note("c3", "two")), calls(search("c4")))
        val two = write("", "1:0", "c3", "note:alice:two")
        suspend fun <E : KaitException> made(expected: List<RunToolCall>, failure: E) {
            assertEquals(expected, failure.toolCalls.facts.map { it.withRunId("") })
            assertTrue(failure.allToolCallsRecorded)
            assertEquals(1, failure.toolCalls.map { it.runId }.toSet().size)
        }
        val before = listOf(write("", "0:0", "c1", "note:alice:one"), read("", "0:1", "c2", called = false))
        fun agent(vararg use: AgentMiddleware<Customer>, settings: AgentBuilder<Customer>.() -> Unit = {}) =
            desk.agent(TurnScript(*asks).model(), null, booking = BookingTool.Plain, use = listOf(answering, *use), settings = settings)

        made(before + two, assertFailsWith<MaxStepsExceededException> { agent { maxSteps = 3 }.invoke("Go", alice) })
        desk.onNote = { if (it == "two") throw IOException("dropped") }
        made(
            before + two.withOutcome(ToolCallOutcome.Unknown),
            assertFailsWith<UnknownToolOutcomeException> { agent { throwOnToolError = true }.invoke("Go", alice) },
        )
        desk.onNote = {}
        val down = desk.agent(
            FakeModel { request -> if (request.messages.any { it is Message.ToolOutput }) throw ProviderException(400, "no") else asks[0] },
            null, booking = BookingTool.Plain, use = listOf(answering),
        )
        made(before, assertFailsWith<ProviderException> { down.invoke("Go", alice) })
    }

    @Test
    fun `an exception that did not end a run has no calls and says that none are recorded`() = runBlocking {
        val refused = assertFailsWith<KaitConfigurationException> { desk.agent(TurnScript().model(), null, booking = BookingTool.Plain).invoke("Go", alice, "c1") }
        assertEquals(emptyList(), refused.toolCalls)
        assertFalse(refused.allToolCallsRecorded)
        assertFalse(ToolException("pay", "no").allToolCallsRecorded)
    }

    @Test
    fun `a resumed turn that fails lists the write its step had already recorded and the one a person rejected`() = runBlocking {
        val script = TurnScript(calls(note("c1", "one"), book("c2"), book("c3", hotel = "hotel-2"), note("c4", "four")))
        fun agent() = desk.agent(script.model(), store) { throwOnToolError = true }
        val (first, second) = pausedOn(agent())
        val dies = WatchedStore(store)
        desk.onNote = { if (it == "one") dies.beforeSave = { _, _, _ -> throw IOException("the process stopped") } else throw IOException("dropped") }
        assertFailsWith<Exception> { resume(desk.agent(script.model(), dies) { throwOnToolError = true }, no(first), yes(second)) }

        val failed = assertFailsWith<KaitException> { resume(agent()) }

        assertEquals(
            listOf(
                write("r1", "0:0", "c1", "note:alice:one"),
                write("r1", "0:1", "c2", null, ToolCallOutcome.Rejected, called = false, tool = "create_booking"),
            ),
            failed.toolCalls.take(2).facts,
        )
        assertEquals(1, desk.ops.count { it == "note one" })
        assertTrue(failed.allToolCallsRecorded)
    }

    @Test
    fun `a call refused in this pass is on the exception of the call after it`() = runBlocking {
        desk.bookingChangesCatalog = true
        desk.onNote = { throw IOException("dropped") }
        val script = TurnScript(calls(book("c1"), book("c2", hotel = "hotel-2"), note("c3", "three")))
        fun agent() = desk.agent(script.model(), store) { throwOnToolError = true }
        val (first, second) = pausedOn(agent())

        val failed = assertFailsWith<UnknownToolOutcomeException> { resume(agent(), yes(first), yes(second)) }

        assertEquals(
            listOf(
                write("r1", "0:0", "c1", "book:alice:hotel-1:200", tool = "create_booking"),
                write("r1", "0:1", "c2", null, ToolCallOutcome.Rejected, called = false, tool = "create_booking"),
                write("r1", "0:2", "c3", "note:alice:three", ToolCallOutcome.Unknown),
            ),
            failed.toolCalls.facts,
        )
        assertTrue(failed.allToolCallsRecorded)
    }

    @Test
    fun `a write whose process stopped in its handler is unknown on the exception of the resume it stops`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        desk.onNote = {
            started.complete(Unit)
            awaitCancellation()
        }
        val script = TurnScript(calls(search("c1"), note("c2", "one"), note("c3", "two")))
        val process = launch { start(desk.agent(script.model(), store)) }
        started.await()
        process.cancelAndJoin()

        val open = assertFailsWith<ExecutionConflictException> { resume(desk.agent(script.model(), store)) }

        assertEquals(write("r1", "0:1", "c2", "note:alice:one", ToolCallOutcome.Unknown), open.toolCalls.facts.single { it.writes })
        assertTrue(open.allToolCallsRecorded)
    }

    @Test
    fun `work whose child run is still open is unknown on the exception, and again on that of a resume`() = runBlocking {
        val shop = Shop()
        shop.onReserve = { throw IOException("the connection dropped") }
        fun parent() = shop.parent(store, shop.child(store))

        val first = assertFailsWith<KaitException> { start(parent()) }
        val again = assertFailsWith<KaitException> { resume(parent()) }

        for (failure in listOf(first, again)) {
            val handed = failure.toolCalls.single()
            assertEquals(
                listOf("stock", ToolCallOutcome.Unknown, childRunId("r1", 0, 0)), listOf(handed.toolName, handed.outcome, handed.childRunId),
            )
            assertTrue(failure.allToolCallsRecorded)
        }
    }

    @Test
    fun `a run timeout names the write it cut off, and a stream fails with its calls as invoke does`() = runBlocking {
        fun agent(settings: AgentBuilder<Customer>.() -> Unit) = desk.agent(
            TurnScript(calls(search("c1")), calls(note("c2", "one"))).model(), null, booking = BookingTool.Plain, settings = settings,
        )
        val streamed = assertFailsWith<MaxStepsExceededException> { agent { maxSteps = 2 }.stream("Go", alice).toList() }
        assertEquals(listOf("search_hotels"), streamed.toolCalls.map { it.toolName })

        desk.onNote = { awaitCancellation() }
        val late = assertFailsWith<KaitTimeoutException> { agent { timeout = 500.milliseconds }.invoke("Go", alice) }
        assertEquals(
            listOf("search_hotels" to ToolCallOutcome.Completed, "add_note" to ToolCallOutcome.Unknown),
            late.toolCalls.map { it.toolName to it.outcome },
        )
        assertTrue(late.allToolCallsRecorded)
    }

    @Test
    fun `a call limit that stops a turn leaves its earlier calls on the exception`() = runBlocking {
        val script = TurnScript(calls(note("c1", "one")), calls(note("c2", "two")))
        val agent = desk.agent(script.model(), store, use = listOf(toolCallLimitMiddleware("add_note", 1)))

        val stopped = assertFailsWith<LimitExceededException> { start(agent) }

        assertEquals(write("r1", "0:0", "c1", "note:alice:one"), stopped.toolCalls.facts.first())
        assertTrue(stopped.allToolCallsRecorded)
    }
}
