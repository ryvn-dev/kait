@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@Serializable
internal data class TurnNote(val text: String)

internal class Customer(val principal: String)

/** This store as one that keeps no leases, for a turn that is begun as Kait 0.3 and earlier began one: its run is never leased. */
internal fun InMemoryExecutionStore.withoutLeases(): ExecutionStore = object : RunRecords by this {}

/**
 * Moves this clock past the lease of every write a turn started before it, as the time a person takes to ask the other system
 * does: until then the write may still take effect, and recording it as failed is refused.
 */
internal fun TestClock.passWriteLeases() = set(instant().plusSeconds(11 * 60))

/** How an agent of [TurnDesk] declares its booking tool: needing a person, as a plain write, or not at all. */
internal enum class BookingTool { NeedsPerson, Plain, Missing }

/** What the turn tests' tools did, in order, and a hold a booking waits on so racing resumers overlap. */
/** The owner every turn of these tests is started and resumed for. */
internal val aliceOwner = TurnOwner(principal = "alice", tenant = "acme")

internal class TurnDesk {
    val ops = CopyOnWriteArrayList<String>()
    val keys = CopyOnWriteArrayList<String>()

    @Volatile
    var hold: CompletableDeferred<Unit>? = null

    /** Appended to every booking's domain version: a catalog change makes earlier approvals stale. */
    @Volatile
    var catalog: String = ""

    /** The booking tool's `allow` check. */
    @Volatile
    var allowBooking: suspend (BookingRequest) -> ToolDecision = { ToolDecision.Allow }

    /** The agent's tool restriction. */
    @Volatile
    var restriction: suspend (ToolCallRequest) -> ToolDecision = { ToolDecision.Allow }

    /** When true, every booking changes [catalog], as a write that moves the business data on. */
    @Volatile
    var bookingChangesCatalog: Boolean = false

    /** Runs before a note is written, with its text. */
    @Volatile
    var onNote: suspend (String) -> Unit = {}

    /** A new agent over [store], as a new process would build it. */
    fun agent(
        model: ChatModel,
        store: ExecutionStore?,
        lease: Duration? = null,
        checkpointer: Checkpointer? = null,
        booking: BookingTool = BookingTool.NeedsPerson,
        noteNeedsPerson: Boolean = false,
        use: List<AgentMiddleware<Customer>> = emptyList(),
        editable: Boolean = false,
        settings: AgentBuilder<Customer>.() -> Unit = {},
    ): Agent<Customer> = createAgent<Customer> {
        settings()
        this.model = model
        executionStore = store
        this.checkpointer = checkpointer
        middleware { use.forEach { use(it) } }
        restrictTools("desk") { request, _ -> restriction(request) }
        tools {
            readTool<HotelSearch>("search_hotels", "Find hotels in a city") { _ ->
                ops += "search"
                "hotel-1"
            }
            val book: suspend (BookingRequest, Customer, String) -> String = { request, _, key ->
                hold?.await()
                ops += "book ${request.hotel}"
                keys += key
                if (bookingChangesCatalog) catalog = "#${ops.size}"
                "booked ${request.hotel} for ${request.price}"
            }
            when (booking) {
                BookingTool.NeedsPerson -> writeTool<BookingRequest>(
                    "create_booking",
                    "Book a hotel at the quoted price",
                    allow = { request, _ -> allowBooking(request) },
                    idempotencyKey = { request, customer -> "book:${customer.principal}:${request.hotel}:${request.price}" },
                    approval = requireApproval(
                        principal = { _, customer -> customer.principal },
                        tenant = { _, _ -> "acme" },
                        domainVersion = { request, _ -> "quote@${request.price}$catalog" },
                        approvers = { _, decidedBy -> decidedBy.startsWith("manager-") },
                        expiresIn = 30.minutes,
                        lease = lease,
                        editable = editable,
                    ),
                    handler = book,
                )
                BookingTool.Plain -> writeTool<BookingRequest>(
                    "create_booking",
                    "Book a hotel at the quoted price",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { request, customer -> "book:${customer.principal}:${request.hotel}:${request.price}" },
                    handler = book,
                )
                BookingTool.Missing -> Unit
            }
            val addNote: suspend (TurnNote, Customer, String) -> String = { note, _, _ ->
                onNote(note.text)
                ops += "note ${note.text}"
                "noted"
            }
            if (noteNeedsPerson) {
                writeTool<TurnNote>(
                    "add_note",
                    "Note something on the booking",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { note, customer -> "note:${customer.principal}:${note.text}" },
                    approval = requireApproval(
                        principal = { _, customer -> customer.principal },
                        tenant = { _, _ -> "acme" },
                        domainVersion = { note, _ -> "note@${note.text}" },
                        approvers = { _, decidedBy -> decidedBy.startsWith("manager-") },
                        expiresIn = 30.minutes,
                    ),
                    handler = addNote,
                )
            } else {
                writeTool<TurnNote>(
                    "add_note",
                    "Note something on the booking",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { note, customer -> "note:${customer.principal}:${note.text}" },
                    handler = addNote,
                )
            }
        }
    }
}

/** A model that answers from one script shared by every agent built over it, as a restarted process would continue. */
internal class TurnScript(vararg responses: ModelResponse) {
    private val script = responses.toList()
    private val next = AtomicInteger()
    val requests = CopyOnWriteArrayList<ModelRequest>()

    fun model(): ChatModel = FakeModel { request ->
        requests += request
        script.getOrElse(next.getAndIncrement()) { ModelResponse(Message.Assistant("done")) }
    }
}

internal fun calls(vararg calls: ToolCall): ModelResponse =
    ModelResponse(Message.Assistant("", calls.toList()), finishReason = FinishReason.ToolCalls)

internal fun book(id: String, hotel: String = "hotel-1", price: Int = 200): ToolCall =
    ToolCall(id, "create_booking", bookingArguments(hotel, price))

internal fun search(id: String): ToolCall = ToolCall(id, "search_hotels", buildJsonObject { put("city", "Lisbon") })

internal fun note(id: String, text: String): ToolCall = ToolCall(id, "add_note", buildJsonObject { put("text", text) })

class TurnApprovalTest {
    private val clock = TestClock(at("10:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val desk = TurnDesk()
    private val alice = Customer("alice")

    private fun outputs(result: AgentResult): List<Message.ToolOutput> = result.messages.filterIsInstance<Message.ToolOutput>()

    @Test
    fun `a turn pauses before the approved write and runs it once on resume`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val paused = assertIs<Turn.AwaitingApproval>(desk.agent(script.model(), store).start("Book it", context = alice, runId = "r1", owner = aliceOwner))

        val pending = paused.approvals.single()
        assertEquals("r1", paused.runId)
        assertEquals("c1", pending.toolCallId)
        assertEquals("create_booking", pending.toolName)
        assertEquals(bookingArguments("hotel-1", 200), pending.arguments)
        assertEquals(
            ApprovalBinding(
                "r1", StepKey("tool-call:0:0", 0), "create_booking", canonicalArgumentsHash(bookingArguments("hotel-1", 200)),
                "alice", "acme", "quote@200",
            ),
            pending.binding,
        )
        assertEquals(at("10:30"), pending.expiresAt)
        assertEquals(emptyList(), desk.ops)
        assertEquals(RunStatus.Waiting, store.loadRun("r1")!!.run.status)

        val done = assertIs<Turn.Completed>(
            desk.agent(script.model(), store).resume("r1", alice, aliceOwner, ApprovalDecision.approve(pending.approvalId, by = "manager-bob")),
        )

        assertEquals("done", done.result.text)
        assertEquals("r1", done.result.runId)
        assertEquals(listOf("book hotel-1"), desk.ops)
        assertEquals(listOf("book:alice:hotel-1:200"), desk.keys)
        assertEquals("booked hotel-1 for 200", outputs(done.result).single().text)
        assertEquals(RunStatus.Finished, store.loadRun("r1")!!.run.status)
        val again = assertFailsWith<ExecutionConflictException> {
            desk.agent(script.model(), store).resume("r1", alice, aliceOwner)
        }
        assertEquals(ExecutionConflictReason.RunFinished, again.reason)
        assertEquals(listOf("book hotel-1"), desk.ops)
    }

    @Test
    fun `a rejection reaches the model as the call's result and the turn goes on`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val paused = assertIs<Turn.AwaitingApproval>(desk.agent(script.model(), store).start("Book it", context = alice, runId = "r1", owner = aliceOwner))

        val done = assertIs<Turn.Completed>(
            desk.agent(script.model(), store).resume(
                "r1", alice, aliceOwner, ApprovalDecision.reject(paused.approvals.single().approvalId, by = "manager-bob", message = "Too expensive"),
            ),
        )

        assertEquals(emptyList(), desk.ops)
        val output = outputs(done.result).single()
        assertTrue(output.isError)
        assertTrue("Too expensive" in output.text, output.text)
        val told = script.requests.last().messages.filterIsInstance<Message.ToolOutput>().single()
        assertEquals(output.text, told.text)
        assertEquals(ApprovalState.Denied, store.loadApproval("r1", paused.approvals.single().approvalId)!!.state)
    }

    @Test
    fun `an approval that expired is never used and the model is told it expired`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val paused = assertIs<Turn.AwaitingApproval>(desk.agent(script.model(), store).start("Book it", context = alice, runId = "r1", owner = aliceOwner))
        clock.set(at("10:30"))

        val late = assertFailsWith<ExecutionConflictException> {
            desk.agent(script.model(), store).resume("r1", alice, aliceOwner, ApprovalDecision.approve(paused.approvals.single().approvalId, by = "manager-bob"))
        }
        val done = assertIs<Turn.Completed>(desk.agent(script.model(), store).resume("r1", alice, aliceOwner))

        assertEquals(ExecutionConflictReason.ApprovalExpired, late.reason)
        assertEquals(emptyList(), desk.ops)
        val output = outputs(done.result).single()
        assertTrue(output.isError)
        assertTrue("expired" in output.text, output.text)
    }

    @Test
    fun `an approval approved before it expired but used after it is not used`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val paused = assertIs<Turn.AwaitingApproval>(desk.agent(script.model(), store).start("Book it", context = alice, runId = "r1", owner = aliceOwner))
        store.decideApproval("r1", paused.approvals.single().approvalId, approved = true, decidedBy = "manager-bob")
        clock.set(at("10:31"))

        val done = assertIs<Turn.Completed>(desk.agent(script.model(), store).resume("r1", alice, aliceOwner))

        assertEquals(emptyList(), desk.ops)
        assertTrue("expired" in outputs(done.result).single().text)
    }

    @Test
    fun `a decider the approver rule refuses changes nothing and nothing runs`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val paused = assertIs<Turn.AwaitingApproval>(desk.agent(script.model(), store).start("Book it", context = alice, runId = "r1", owner = aliceOwner))
        val id = paused.approvals.single().approvalId

        val refused = assertFailsWith<ExecutionConflictException> {
            desk.agent(script.model(), store).resume("r1", alice, aliceOwner, ApprovalDecision.approve(id, by = "intern"))
        }
        assertEquals(ExecutionConflictReason.ApproverRefused, refused.reason)
        assertEquals(ApprovalState.Pending, store.loadApproval("r1", id)!!.state)
        assertEquals(emptyList(), desk.ops)

        val stillPaused = assertIs<Turn.AwaitingApproval>(desk.agent(script.model(), store).resume("r1", alice, aliceOwner))
        assertEquals(listOf(id), stillPaused.approvals.map { it.approvalId })
        assertIs<Turn.Completed>(desk.agent(script.model(), store).resume("r1", alice, aliceOwner, ApprovalDecision.approve(id, by = "manager-bob")))
        assertEquals(listOf("book hotel-1"), desk.ops)
    }

    @Test
    fun `an approval decided by someone the rule now refuses is not used and a new one is asked for`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val paused = assertIs<Turn.AwaitingApproval>(desk.agent(script.model(), store).start("Book it", context = alice, runId = "r1", owner = aliceOwner))
        val first = paused.approvals.single().approvalId
        store.decideApproval("r1", first, approved = true, decidedBy = "intern")

        val again = assertIs<Turn.AwaitingApproval>(desk.agent(script.model(), store).resume("r1", alice, aliceOwner))

        assertTrue(again.approvals.single().approvalId != first)
        assertEquals(emptyList(), desk.ops)
    }

    @Test
    fun `changed arguments under the same call id need a fresh approval`() = runBlocking {
        val script = TurnScript(calls(book("c1", price = 200)), calls(book("c1", price = 300)))
        val first = assertIs<Turn.AwaitingApproval>(desk.agent(script.model(), store).start("Book it", context = alice, runId = "r1", owner = aliceOwner))

        val second = assertIs<Turn.AwaitingApproval>(
            desk.agent(script.model(), store).resume("r1", alice, aliceOwner, ApprovalDecision.approve(first.approvals.single().approvalId, by = "manager-bob")),
        )

        val pending = second.approvals.single()
        assertTrue(pending.approvalId != first.approvals.single().approvalId)
        assertEquals("c1", pending.toolCallId)
        assertEquals(bookingArguments("hotel-1", 300), pending.arguments)
        assertEquals(listOf("book hotel-1"), desk.ops)
        assertIs<Turn.Completed>(desk.agent(script.model(), store).resume("r1", alice, aliceOwner, ApprovalDecision.approve(pending.approvalId, by = "manager-bob")))
        assertEquals(listOf("book:alice:hotel-1:200", "book:alice:hotel-1:300"), desk.keys)
    }

    @Test
    fun `a step with two writes needing a person and a read runs the read, then each write once in call order`() = runBlocking {
        val script = TurnScript(calls(book("c1", hotel = "hotel-1"), search("c2"), note("c3", "late arrival"), book("c4", hotel = "hotel-2")))
        val paused = assertIs<Turn.AwaitingApproval>(desk.agent(script.model(), store).start("Book both", context = alice, runId = "r1", owner = aliceOwner))

        assertEquals(listOf("c1", "c4"), paused.approvals.map { it.toolCallId })
        assertEquals(listOf("search"), desk.ops)

        val (one, four) = paused.approvals.map { it.approvalId }
        val half = assertIs<Turn.AwaitingApproval>(
            desk.agent(script.model(), store).resume("r1", alice, aliceOwner, ApprovalDecision.approve(one, by = "manager-bob")),
        )
        assertEquals(listOf(four), half.approvals.map { it.approvalId })
        assertEquals(listOf("search"), desk.ops)

        val done = assertIs<Turn.Completed>(
            desk.agent(script.model(), store).resume("r1", alice, aliceOwner, ApprovalDecision.reject(four, by = "manager-bob", message = "One is enough")),
        )

        assertEquals(listOf("search", "book hotel-1", "note late arrival"), desk.ops)
        val outputs = outputs(done.result)
        assertEquals(listOf("c1", "c2", "c3", "c4"), outputs.map { it.toolCallId })
        assertEquals("booked hotel-1 for 200", outputs[0].text)
        assertEquals("hotel-1", outputs[1].text)
        assertEquals("noted", outputs[2].text)
        assertTrue("One is enough" in outputs[3].text)
        val sent = script.requests.last().messages
        val assistant = sent.indexOfFirst { it is Message.Assistant && it.toolCalls.isNotEmpty() }
        assertEquals(listOf("c1", "c2", "c3", "c4"), sent.drop(assistant + 1).filterIsInstance<Message.ToolOutput>().map { it.toolCallId })
    }

    @Test
    fun `two resumers start an approved write at most once`() = runBlocking {
        withTimeout(30.seconds) {
            val script = TurnScript(calls(book("c1")))
            val paused = assertIs<Turn.AwaitingApproval>(desk.agent(script.model(), store).start("Book it", context = alice, runId = "r1", owner = aliceOwner))
            store.decideApproval("r1", paused.approvals.single().approvalId, approved = true, decidedBy = "manager-bob")
            val started = StartedSignal(store)
            val hold = CompletableDeferred<Unit>()
            desk.hold = hold

            val first = async { desk.agent(script.model(), started).resume("r1", alice, aliceOwner) }
            started.written.await()
            val second = runCatching { desk.agent(script.model(), store).resume("r1", alice, aliceOwner) }
            hold.complete(Unit)

            assertIs<Turn.Completed>(first.await())
            val conflict = assertIs<ExecutionConflictException>(second.exceptionOrNull())
            assertEquals(ExecutionConflictReason.StepRunning, conflict.reason)
            assertEquals(listOf("book hotel-1"), desk.ops)
        }
    }

    @Test
    fun `a write whose start was recorded is never run again, StepRunning while leased and Unknown after`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val agent = { s: ExecutionStore -> desk.agent(script.model(), s, lease = 2.minutes) }
        val paused = assertIs<Turn.AwaitingApproval>(agent(store).start("Book it", context = alice, runId = "r1", owner = aliceOwner))
        store.decideApproval("r1", paused.approvals.single().approvalId, approved = true, decidedBy = "manager-bob")

        assertFailsWith<IllegalStateException> { agent(CrashAfterStart(store)).resume("r1", alice, aliceOwner) }
        val record = assertIs<StepRecord.Started>(store.loadRun("r1")!!.stepRecord(StepKey("tool-call:0:0", 0)))
        clock.set(at("10:01"))
        val running = assertFailsWith<ExecutionConflictException> { agent(store).resume("r1", alice, aliceOwner) }
        clock.set(at("10:02"))
        val unknown = assertFailsWith<ExecutionConflictException> { agent(store).resume("r1", alice, aliceOwner) }

        assertEquals(ExecutionConflictReason.StepRunning, running.reason)
        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, unknown.reason)
        assertEquals(emptyList(), desk.ops)
        assertEquals(record.intent, store.loadRun("r1")!!.stepRecord(StepKey("tool-call:0:0", 0))!!.intent)
    }

    @Test
    fun `a fresh agent over the same store resumes a turn another instance paused`() = runBlocking {
        val script = TurnScript(calls(search("c0")), calls(book("c1")))
        val paused = assertIs<Turn.AwaitingApproval>(desk.agent(script.model(), store).start("Book it", context = alice, runId = "r1", owner = aliceOwner))

        val done = assertIs<Turn.Completed>(
            desk.agent(script.model(), store).resume("r1", alice, aliceOwner, ApprovalDecision.approve(paused.approvals.single().approvalId, by = "manager-bob")),
        )

        assertEquals(listOf("search", "book hotel-1"), desk.ops)
        assertEquals(listOf("c0", "c1"), outputs(done.result).map { it.toolCallId })
        assertEquals(listOf(Message.User("Book it")), done.result.messages.take(1))
    }

    @Test
    fun `invoke and stream refuse a step that needs a person before any of its tools runs`() = runBlocking {
        val invoked = assertFailsWith<KaitConfigurationException> {
            desk.agent(TurnScript(calls(search("c0"), book("c1"))).model(), store).invoke("Book it", context = alice)
        }
        val events = CopyOnWriteArrayList<AgentEvent>()
        val streamed = assertFailsWith<KaitConfigurationException> {
            desk.agent(TurnScript(calls(search("c0"), book("c1"))).model(), store).stream("Book it", context = alice)
                .collect { events += it }
        }

        listOf(invoked, streamed).forEach {
            assertEquals("KAIT-E135", it.code)
            assertTrue("agent.start" in it.message!!, it.message)
        }
        assertEquals(emptyList(), desk.ops)
        assertEquals(emptyList(), events.filterIsInstance<AgentEvent.ToolStarted>())
    }

    @Test
    fun `a run scope's tool port refuses a tool that needs a person`() = runBlocking {
        val agent = desk.agent(TurnScript().model(), store)
        val refused = assertFailsWith<KaitConfigurationException> {
            agent.runScope(alice) { tools.call(book("c1"), step = 0, index = 0) }
        }
        assertEquals("KAIT-E135", refused.code)
        assertEquals(emptyList(), desk.ops)
    }

    @Test
    fun `no public route admits a tool that needs a person, whatever approval record the caller holds`() = runBlocking {
        val tool = bookingTools().build().single()
        val arguments = bookingArguments("hotel-1", 200)
        val needs = assertIs<ToolAdmission.NeedsApproval>(tool.admit(arguments, alice))
        assertEquals("alice", needs.principal)
        assertEquals("acme", needs.tenant)
        assertEquals("quote@200", needs.domainVersion)

        // Kotlin's internal members are public in bytecode under a name with '$'; Kotlin code cannot call them.
        val takesRecord = { method: java.lang.reflect.Method ->
            '$' !in method.name && method.parameterTypes.any { it == ApprovalRecord::class.java }
        }
        assertEquals(emptyList(), ToolAdmission.NeedsApproval::class.java.methods.filter(takesRecord).map { it.name })
        val runtimeOnly = Agent::class.java.declaredMethods.filter(takesRecord)
        assertTrue(runtimeOnly.isNotEmpty(), "the runtime's approval admission must exist on Agent")
        runtimeOnly.forEach { assertTrue(java.lang.reflect.Modifier.isProtected(it.modifiers), "${it.name} must be protected") }

        val managedTool = bookingTools().buildManaged().single()
        val managed = assertFailsWith<KaitConfigurationException> { managedTool.call(arguments, alice) }
        assertEquals("KAIT-E135", managed.code)
        val port = listOf(tool).asUnmanagedPort(alice, "r2").call(book("c1"), step = 0, index = 0)
        assertEquals(ToolCallOutcome.Rejected, port.outcome)
        assertTrue("KAIT-E135" in port.text, port.text)
        assertEquals(emptyList(), desk.ops)
    }

    @Test
    fun `a write without an approval is admitted past restrictTools, middleware and callAfterApproval, not past its own check`() = runBlocking {
        val tool = ToolsBuilder<Customer>().apply {
            writeTool<TurnNote>(
                "add_note",
                "Note something on the booking",
                allow = { note, _ -> if (note.text == "secret") ToolDecision.Deny("not this text") else ToolDecision.Allow },
                idempotencyKey = { note, customer -> "note:${customer.principal}:${note.text}" },
            ) { note, _, key -> "noted".also { desk.ops += "note ${note.text} under $key" } }
        }.build().single()
        fun agent(block: AgentBuilder<Customer>.() -> Unit = {}) = createAgent<Customer> {
            model = TurnScript(calls(note("c1", "late"))).model()
            block()
            middleware { use(object : AgentMiddleware<Customer> { override val tools = listOf(tool) }) }
        }
        val restricted = agent { restrictTools("desk") { _, _ -> ToolDecision.Deny("the desk is closed") } }
        val answered = agent { middleware { wrapToolCall { request, _ -> ToolResult(request.call.id, "answered here") } } }
        assertTrue("the desk is closed" in outputs(restricted.invoke("Note it", context = alice)).single().text)
        assertEquals("answered here", outputs(answered.invoke("Note it", context = alice)).single().text)
        val held = agent().runScope(store, "r1", alice) {
            callAfterApproval("note", 1, "add_note", note("c1", "late").arguments, "alice", "acme", "1", at("10:30"))
        }
        assertIs<ApprovalCall.Waiting>(held)
        assertEquals(emptyList(), desk.ops)

        val admitted = assertIs<ToolAdmission.Admitted>(tool.admit(note("c1", "late").arguments, alice))

        assertIs<ToolAdmission.Denied>(tool.admit(note("c1", "secret").arguments, alice))
        assertEquals("noted", admitted.execute(admitted.declaredIdempotencyKey!!))
        assertEquals(listOf("note late under note:alice:late"), desk.ops)
    }

    @Test
    fun `streamTurn sends the run's events and ends with the turn`() = runBlocking {
        val script = TurnScript(calls(search("c0"), book("c1")))
        val items = desk.agent(script.model(), store).streamTurn("Book it", context = alice, runId = "r1", owner = aliceOwner).toList()

        val paused = assertIs<Turn.AwaitingApproval>(items.last())
        val events = items.dropLast(1).map { assertIs<TurnEvent.Progress>(it).event }
        assertEquals(listOf("c0"), events.filterIsInstance<AgentEvent.ToolStarted>().map { it.id })
        assertEquals(listOf("c0"), events.filterIsInstance<AgentEvent.ToolFinished>().map { it.id })
        assertEquals(listOf("search"), desk.ops)

        val done = assertIs<Turn.Completed>(
            desk.agent(script.model(), store).resume("r1", alice, aliceOwner, ApprovalDecision.approve(paused.approvals.single().approvalId, by = "manager-bob")),
        )
        assertEquals("done", done.result.text)
        val completed = desk.agent(TurnScript().model(), store).streamTurn("Hello", context = alice, runId = "r2", owner = aliceOwner).toList()
        assertEquals("done", assertIs<Turn.Completed>(completed.last()).result.text)
        assertTrue(completed.dropLast(1).all { it is TurnEvent.Progress })
    }

    @Test
    fun `duplicate call ids in one step are separate approvals decided by position`() = runBlocking {
        val script = TurnScript(calls(book("c1", hotel = "hotel-1"), book("c1", hotel = "hotel-2")))
        val paused = assertIs<Turn.AwaitingApproval>(desk.agent(script.model(), store).start("Book both", context = alice, runId = "r1", owner = aliceOwner))

        assertEquals(listOf("c1", "c1"), paused.approvals.map { it.toolCallId })
        assertEquals(
            listOf(bookingArguments("hotel-1", 200), bookingArguments("hotel-2", 200)),
            paused.approvals.map { it.arguments },
        )
        assertEquals(2, paused.approvals.map { it.approvalId }.toSet().size)
        assertEquals(emptyList(), desk.ops)

        val done = assertIs<Turn.Completed>(
            desk.agent(script.model(), store).resume(
                "r1", alice, aliceOwner,
                ApprovalDecision.approve(paused.approvals[0].approvalId, by = "manager-bob"),
                ApprovalDecision.reject(paused.approvals[1].approvalId, by = "manager-bob", message = "One is enough"),
            ),
        )

        assertEquals("done", done.result.text)
        assertEquals(listOf("book hotel-1"), desk.ops)
    }

    @Test
    fun `a streamed reply that pauses on its last chunk ends with the awaiting turn`() = runBlocking {
        val model = object : ChatModel {
            override suspend fun complete(request: ModelRequest): ModelResponse = ModelResponse(Message.Assistant("done"))

            override fun stream(request: ModelRequest): Flow<ModelChunk> = flow {
                emit(ModelChunk(textDelta = "Booking "))
                emit(ModelChunk(textDelta = "now"))
                emit(ModelChunk(toolCalls = listOf(book("c1")), finishReason = FinishReason.ToolCalls))
            }
        }

        val items = desk.agent(model, store).streamTurn("Book it", context = alice, runId = "r1", owner = aliceOwner).toList()

        val paused = assertIs<Turn.AwaitingApproval>(items.last())
        assertEquals("c1", paused.approvals.single().toolCallId)
        val events = items.dropLast(1).map { assertIs<TurnEvent.Progress>(it).event }
        assertEquals(listOf("Booking ", "now"), events.filterIsInstance<AgentEvent.Token>().map { it.text })
        assertTrue(events.none { it is AgentEvent.Completed })
        assertEquals(emptyList(), desk.ops)
    }

    @Test
    fun `an agent with a tool that needs a person needs an execution store`() {
        val missing = assertFailsWith<KaitConfigurationException> { desk.agent(TurnScript().model(), store = null) }
        assertEquals("KAIT-E216", missing.code)
        assertTrue("executionStore" in missing.message!!)
    }

    @Test
    fun `a run id used before cannot start another turn`() = runBlocking {
        assertIs<Turn.Completed>(desk.agent(TurnScript().model(), store).start("Hello", context = alice, runId = "r1", owner = aliceOwner))
        assertIs<Turn.AwaitingApproval>(desk.agent(TurnScript(calls(book("c1"))).model(), store).start("Book", context = alice, runId = "r2", owner = aliceOwner))

        val finished = assertFailsWith<ExecutionConflictException> {
            desk.agent(TurnScript().model(), store).start("Hello again", context = alice, runId = "r1", owner = aliceOwner)
        }
        val paused = assertFailsWith<ExecutionConflictException> {
            desk.agent(TurnScript(calls(book("c1"))).model(), store).start("Book again", context = alice, runId = "r2", owner = aliceOwner)
        }

        assertEquals(ExecutionConflictReason.RunFinished, finished.reason)
        assertEquals(ExecutionConflictReason.StaleVersion, paused.reason)
        assertEquals(emptyList(), desk.ops)
    }

    /** The booking tool alone, built the way the agent builds it. */
    private fun bookingTools(): ToolsBuilder<Customer> =
        ToolsBuilder<Customer>().apply {
            writeTool<BookingRequest>(
                "create_booking",
                "Book a hotel at the quoted price",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { request, customer -> "book:${customer.principal}:${request.hotel}:${request.price}" },
                approval = requireApproval(
                    principal = { _, customer -> customer.principal },
                    tenant = { _, _ -> "acme" },
                    domainVersion = { request, _ -> "quote@${request.price}" },
                    approvers = { _, decidedBy -> decidedBy.startsWith("manager-") },
                    expiresIn = 30.minutes,
                ),
            ) { request, _, _ ->
                desk.ops += "book ${request.hotel}"
                "booked ${request.hotel} for ${request.price}"
            }
        }
}

/** Completes [written] once a step start is stored, so a test can race a second resumer against the first. */
internal class StartedSignal(private val store: RunLeases) : RunLeases by store {
    val written = CompletableDeferred<Unit>()

    override suspend fun startStep(runId: String, step: StepKey, intent: JsonElement, expectedVersion: Long): Long =
        store.startStep(runId, step, intent, expectedVersion).also { written.complete(Unit) }
}

/** Stores a step start, then fails, as a process that stops right after recording that a write is executing. */
internal class CrashAfterStart(private val store: RunLeases) : RunLeases by store {
    override suspend fun startStep(runId: String, step: StepKey, intent: JsonElement, expectedVersion: Long): Long {
        store.startStep(runId, step, intent, expectedVersion)
        throw IllegalStateException("process stopped after recording the start")
    }
}
