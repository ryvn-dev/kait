@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** `requireApproval(onlyWhen = ...)`: which calls wait for a person, asked once and kept with the step. */
class ConditionalApprovalTest {
    private val store = InMemoryExecutionStore(clock = TestClock(at("10:00")))
    private val alice = Customer("alice")
    private val ops = CopyOnWriteArrayList<String>()

    /** Each price the condition was asked about, in order. */
    private val asked = CopyOnWriteArrayList<Int>()

    @Volatile
    private var condition: (Int) -> Boolean = { it > 500 }

    @Volatile
    private var allow: (Int) -> ToolDecision = { ToolDecision.Allow }

    /** A new agent over [store], as another process would build it; without [conditional] every booking needs a person. */
    private fun agent(
        script: TurnScript,
        conditional: Boolean = true,
        middleware: AgentMiddleware<Customer>? = null,
    ): Agent<Customer> = createAgent<Customer> {
        model = script.model()
        executionStore = store
        middleware?.let { middleware { use(it) } }
        tools {
            readTool<HotelSearch>("search_hotels", "Find hotels in a city") { _ ->
                ops += "search"
                "hotel-1"
            }
            val always = requireApproval<BookingRequest>(
                principal = { _, customer -> customer.principal },
                tenant = { _, _ -> "acme" },
                domainVersion = { request, _ -> "quote@${request.price}" },
                approvers = { _, decidedBy -> decidedBy.startsWith("manager-") },
                expiresIn = 30.minutes,
            )
            val overLimit = requireApproval<BookingRequest>(
                principal = { _, customer -> customer.principal },
                tenant = { _, _ -> "acme" },
                domainVersion = { request, _ -> "quote@${request.price}" },
                approvers = { _, decidedBy -> decidedBy.startsWith("manager-") },
                expiresIn = 30.minutes,
                onlyWhen = { request, _ ->
                    asked += request.price
                    condition(request.price)
                },
            )
            writeTool<BookingRequest>(
                "create_booking",
                "Book a hotel at the quoted price",
                allow = { request, _ -> allow(request.price) },
                idempotencyKey = { request, customer -> "book:${customer.principal}:${request.hotel}:${request.price}" },
                approval = if (conditional) overLimit else always,
            ) { request, _, _ ->
                ops += "book ${request.price}"
                "booked for ${request.price}"
            }
        }
    }

    private suspend fun start(script: TurnScript, runId: String = "r1", agent: Agent<Customer> = agent(script)): Turn =
        agent.start("Book it", alice, runId, owner = aliceOwner)

    private fun outputs(turn: Turn): List<Message.ToolOutput> =
        assertIs<Turn.Completed>(turn).result.messages.filterIsInstance<Message.ToolOutput>()

    private suspend fun rewrite(change: (MutableMap<String, JsonElement>) -> Unit) {
        val stored = store.loadRun("r1")!!.run
        store.withRunLease("r1") { store.saveRun("r1", stored.status, JsonObject(stored.state.jsonObject.toMutableMap().also(change)), stored.version) }
    }

    @Test
    fun `only a call the condition is true for waits for a person`() = runBlocking {
        val under = start(TurnScript(calls(book("c1", price = 200))), "under")
        assertEquals("booked for 200", outputs(under).single().text)
        assertEquals(emptyList(), store.loadRun("under")!!.approvals)

        val over = assertIs<Turn.AwaitingApproval>(start(TurnScript(calls(book("c1", price = 900))), "over"))
        assertEquals("c1", over.approvals.single().toolCallId)
        assertEquals(listOf("book 200"), ops)
        assertEquals(listOf(200, 900), asked)
    }

    @Test
    fun `an answer that flips between the pause and the resume changes nothing`() = runBlocking {
        val script = TurnScript(calls(book("low", price = 200), book("high", price = 900)))
        val waiting = assertIs<Turn.AwaitingApproval>(start(script)).approvals.single()
        assertEquals("high", waiting.toolCallId)
        assertEquals(emptyList(), ops, "a write ran while its step waited for a person")

        condition = { it <= 500 }
        val still = assertIs<Turn.AwaitingApproval>(agent(script).resume("r1", alice, aliceOwner))
        assertEquals(waiting.approvalId, still.approvals.single().approvalId)
        assertEquals(emptyList(), ops)

        val done = agent(script).resume("r1", alice, aliceOwner, ApprovalDecision.reject(waiting.approvalId, by = "manager-bob", message = "too expensive"))

        assertEquals(listOf("book 200"), ops)
        assertEquals(listOf(false, true), outputs(done).map { it.isError })
        assertEquals(listOf(200, 900), asked, "the condition was asked again on a resume")
    }

    @Test
    fun `a turn stopped before its write follows the kept answer in the next process`() = runBlocking {
        val script = TurnScript(calls(book("c1", price = 200)))
        lateinit var job: Job
        val stops = object : AgentMiddleware<Customer> {
            override suspend fun wrapToolCall(
                request: ToolCallRequest,
                context: Customer,
                handler: suspend (ToolCallRequest) -> ToolResult,
            ): ToolResult {
                job.cancel()
                currentCoroutineContext().ensureActive()
                return handler(request)
            }
        }
        job = launch(start = CoroutineStart.LAZY) { start(script, agent = agent(script, middleware = stops)) }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(emptyList(), ops)

        condition = { true }
        val done = agent(script).resume("r1", alice, aliceOwner)

        assertEquals("booked for 200", outputs(done).single().text)
        assertEquals(listOf("book 200"), ops)
        assertEquals(emptyList(), store.loadRun("r1")!!.approvals)
        assertEquals(listOf(200), asked)
    }

    @Test
    fun `a condition that throws needs a person`() = runBlocking {
        condition = { throw IllegalStateException("no limit for this customer") }

        assertIs<Turn.AwaitingApproval>(start(TurnScript(calls(book("c1", price = 200)))))

        assertEquals(emptyList(), ops)
    }

    @Test
    fun `a call with damaged arguments or a wrong field is an error, and the condition is not asked`() = runBlocking {
        val damaged = ToolCall("c1", "create_booking", JsonObject(emptyMap()), argumentsError = "not JSON")
        val wrongField = ToolCall("c2", "create_booking", JsonObject(mapOf("hotel" to JsonPrimitive("hotel-1"), "cost" to JsonPrimitive(900))))

        val done = start(TurnScript(calls(damaged, wrongField)))

        val results = outputs(done)
        assertEquals(listOf("c1", "c2"), results.map { it.toolCallId })
        assertTrue(results.all { it.isError }, results.toString())
        assertEquals(emptyList(), asked)
        assertEquals(emptyList(), ops)
        assertEquals(emptyList(), store.loadRun("r1")!!.approvals)
    }

    @Test
    fun `a call the allow check denies is neither asked about nor run`() = runBlocking {
        allow = { ToolDecision.Deny("booking authority revoked") }

        val done = start(TurnScript(calls(book("c1", price = 900))))

        assertTrue("booking authority revoked" in outputs(done).single().text)
        assertEquals(emptyList(), asked)
        assertEquals(emptyList(), ops)
        assertEquals(emptyList(), store.loadRun("r1")!!.approvals)
    }

    @Test
    fun `the allow check still stops a call that needed no person when it is about to run`() = runBlocking {
        val script = TurnScript(calls(book("low", price = 200), book("high", price = 900)))
        val waiting = assertIs<Turn.AwaitingApproval>(start(script)).approvals.single()
        allow = { price -> if (price == 200) ToolDecision.Deny("booking authority revoked") else ToolDecision.Allow }

        val done = agent(script).resume("r1", alice, aliceOwner, ApprovalDecision.approve(waiting.approvalId, by = "manager-bob"))

        assertEquals(listOf("book 900"), ops)
        assertTrue("booking authority revoked" in outputs(done).first().text)
    }

    @Test
    fun `a step in which no call needs a person runs its calls in order`() = runBlocking {
        start(TurnScript(calls(book("c1", price = 200), search("c2"), book("c3", price = 300))))

        assertEquals(listOf("book 200", "search", "book 300"), ops)
    }

    @Test
    fun `invoke refuses the tool whatever its condition says`() = runBlocking {
        val refused = assertFailsWith<KaitConfigurationException> {
            agent(TurnScript(calls(book("c1", price = 200)))).invoke("Book it", alice)
        }

        assertEquals("KAIT-E135", refused.code)
        assertEquals(emptyList(), ops)
        assertEquals(emptyList(), asked)
    }

    @Test
    fun `a call that needed no person does not run under an agent whose every booking needs one`() = runBlocking {
        val script = TurnScript(calls(book("low", price = 200), book("high", price = 900)))
        val waiting = assertIs<Turn.AwaitingApproval>(start(script)).approvals.single()

        val changed = assertFailsWith<KaitConfigurationException> {
            agent(script, conditional = false)
                .resume("r1", alice, aliceOwner, ApprovalDecision.approve(waiting.approvalId, by = "manager-bob"))
        }

        assertEquals("KAIT-E221", changed.code)
        assertTrue("onlyWhen" in changed.message!!, changed.message)
        assertEquals(emptyList(), ops)
        assertEquals(ApprovalState.Pending, store.loadApproval("r1", waiting.approvalId)!!.state)
    }

    @Test
    fun `a turn paused in format 3 still needs a person for every call and is never asked the condition`() = runBlocking {
        val script = TurnScript(calls(book("c1", price = 200)))
        val waiting = assertIs<Turn.AwaitingApproval>(start(script, agent = agent(script, conditional = false))).approvals.single()
        rewrite {
            it.becomeFormatFive()
            it["kaitTurn"] = JsonPrimitive(3)
            it.remove("unasked")
            it.remove("messageIds")
            it["historySize"] = JsonPrimitive(0)
        }

        assertIs<Turn.AwaitingApproval>(agent(script).resume("r1", alice, aliceOwner))
        val written = store.loadRun("r1")!!.run.state.jsonObject
        val done = agent(script).resume("r1", alice, aliceOwner, ApprovalDecision.approve(waiting.approvalId, by = "manager-bob"))

        assertEquals(JsonPrimitive(3), written["kaitTurn"], "a turn that still waits is left as it is")
        assertEquals("booked for 200", outputs(done).single().text)
        assertEquals(emptyList(), asked)
    }

    @Test
    fun `damaged answers are one coded error and nothing runs`() = runBlocking {
        val script = TurnScript(calls(book("low", price = 200), book("high", price = 900)))
        start(script)
        val damages: List<Pair<String, (MutableMap<String, JsonElement>) -> Unit>> = listOf(
            "no answers" to { it.remove("unasked") },
            "a call past the step" to { it["unasked"] = JsonArray(listOf(JsonPrimitive(2))) },
            "a call in text" to { it["unasked"] = JsonArray(listOf(JsonPrimitive("0"))) },
            "answers that are no list" to { it["unasked"] = JsonPrimitive(0) },
        )
        val good = store.loadRun("r1")!!.run.state.jsonObject
        assertEquals(JsonArray(listOf(JsonPrimitive(0))), good["unasked"])

        for ((what, damage) in damages) {
            rewrite { state -> state.putAll(good); damage(state) }

            val unreadable = assertFailsWith<KaitException>(what) { agent(script).resume("r1", alice, aliceOwner) }

            assertEquals("KAIT-E138", unreadable.code, "$what: ${unreadable.message}")
        }
        assertEquals(emptyList(), ops)
    }

    @Test
    fun `a copy of the approval keeps its condition`() {
        lateinit var approval: ToolApproval<BookingRequest, Customer>
        createAgent<Customer> {
            model = TurnScript().model()
            tools {
                approval = requireApproval(
                    principal = { _, customer -> customer.principal },
                    tenant = { _, _ -> "acme" },
                    domainVersion = { _, _ -> "v1" },
                    approvers = { _, _ -> true },
                    expiresIn = 30.minutes,
                ) { request, _ -> request.price > 500 }
            }
        }

        assertTrue(approval.conditional)
        assertTrue(approval.withExpiresIn(5.minutes).withLease(1.minutes).withEditable(true).conditional)
        assertFalse(approval.editable)
    }
}
