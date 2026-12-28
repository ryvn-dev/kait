@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.limitCountsByName
import dev.ryvn.kait.core.modelCallLimitMiddleware
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.toolCallLimitMiddleware
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class TurnLimitsTest {
    private val clock = TestClock(at("10:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val desk = TurnDesk()
    private val alice = Customer("alice")

    private suspend fun paused(script: TurnScript, use: List<AgentMiddleware<Customer>>): String =
        assertIs<Turn.AwaitingApproval>(
            desk.agent(script.model(), store, use = use).start("Book it", context = alice, runId = "r1", owner = aliceOwner),
        ).approvals.single().approvalId

    @Test
    fun `a model call limit counts the calls made before the pause`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val id = paused(script, listOf(modelCallLimitMiddleware(1)))

        assertFailsWith<LimitExceededException> {
            desk.agent(script.model(), store, use = listOf(modelCallLimitMiddleware(1)))
                .resume("r1", alice, aliceOwner, ApprovalDecision.approve(id, by = "manager-bob"))
        }
        Unit
    }

    @Test
    fun `a tool call limit counts the reads that ran before the pause`() = runBlocking {
        val script = TurnScript(calls(search("c1"), book("c2")))
        val id = paused(script, listOf(toolCallLimitMiddleware(1)))

        assertFailsWith<LimitExceededException> {
            desk.agent(script.model(), store, use = listOf(toolCallLimitMiddleware(1)))
                .resume("r1", alice, aliceOwner, ApprovalDecision.approve(id, by = "manager-bob"))
        }
        assertEquals(listOf("search"), desk.ops)
    }

    @Test
    fun `a cap on one tool goes on counting its calls after a pause, and no other tool's`() = runBlocking {
        val cap = { listOf<AgentMiddleware<Customer>>(toolCallLimitMiddleware("search_hotels", 2)) }
        val script = TurnScript(calls(search("c1"), book("c2")), calls(search("c3"), note("c4", "found")), calls(search("c5")))
        val id = paused(script, cap())

        val over = assertFailsWith<LimitExceededException> {
            desk.agent(script.model(), store, use = cap()).resume("r1", alice, aliceOwner, ApprovalDecision.approve(id, by = "manager-bob"))
        }

        assertTrue("limit of 2 for tool 'search_hotels'" in over.message!!, over.message)
        assertEquals(listOf("search", "book hotel-1", "search", "note found"), desk.ops)
    }

    @Test
    fun `a limit goes on counting when another middleware was added before it`() = runBlocking {
        val limits = listOf<() -> AgentMiddleware<Customer>>(
            { modelCallLimitMiddleware(1) }, { toolCallLimitMiddleware(1) }, { toolCallLimitMiddleware("search_hotels", 1) },
        )
        for (limit in limits) {
            val store = InMemoryExecutionStore(clock = clock)
            val desk = TurnDesk()
            val script = TurnScript(calls(search("c1"), book("c2")), calls(search("c3")))
            val id = assertIs<Turn.AwaitingApproval>(
                desk.agent(script.model(), store, use = listOf(limit())).start("Book it", alice, "r1", owner = aliceOwner),
            ).approvals.single().approvalId

            val added = object : AgentMiddleware<Customer> {}
            assertFailsWith<LimitExceededException> {
                desk.agent(script.model(), store, use = listOf(added, limit()))
                    .resume("r1", alice, aliceOwner, ApprovalDecision.approve(id, by = "manager-bob"))
            }
        }
    }

    @Test
    fun `a turn's counts go by the names the manifest gives its limits`() = runBlocking {
        val use = listOf<AgentMiddleware<Customer>>(
            toolCallLimitMiddleware("search_hotels", 9), modelCallLimitMiddleware(9), toolCallLimitMiddleware(9),
            toolCallLimitMiddleware("add_note", 9), toolCallLimitMiddleware("search_hotels", 8), toolCallLimitMiddleware(8),
        )
        val agent = desk.agent(TurnScript(calls(search("c1"), book("c2"))).model(), store, use = use)
        assertIs<Turn.AwaitingApproval>(agent.start("Book it", alice, "r1", owner = aliceOwner))

        val stored = store.loadRun("r1")!!.run.state.jsonObject.getValue("limits").jsonObject
        val declared = agent.manifest().getValue("limits").jsonObject.getValue("declared").jsonArray
            .map { it.jsonObject.getValue("name").jsonPrimitive.content }.filter { "Calls" in it && it != "retries" }
        assertEquals(
            listOf("toolCalls:search_hotels#1", "modelCalls#1", "toolCalls#1", "toolCalls:add_note#1", "toolCalls:search_hotels#2", "toolCalls#2"),
            declared,
        )
        assertEquals(declared.toSet(), stored.keys)
        assertEquals(1, stored.getValue("toolCalls:search_hotels#2").jsonObject.getValue("used").jsonPrimitive.int)
    }

    @Test
    fun `the counts of one name are numbered in the order of their middleware`() {
        assertEquals(
            mapOf("modelCalls#1" to 7, "modelCalls#2" to 1, "toolCalls:add_note#1" to 4),
            limitCountsByName(mapOf("modelCalls@10" to 1, "modelCalls@2" to 7, "toolCalls:add_note@11" to 4)),
        )
    }

    @Test
    fun `a cap on one tool counts a write a crash left recorded`() = runBlocking {
        for (use in listOf<() -> AgentMiddleware<Customer>>({ toolCallLimitMiddleware("add_note", 2) }, { toolCallLimitMiddleware(2) })) {
            val store = InMemoryExecutionStore()
            val desk = TurnDesk()
            val script = TurnScript(calls(note("c1", "one"), note("c2", "two")), calls(note("c3", "three")))
            // The process stops after both notes were written and before the turn is saved again.
            var stopped = false
            val stops = WatchedStore(store) { _, _, _ -> if (desk.ops.size == 2 && !stopped) throw IOException("the process stopped") }
            assertFailsWith<IOException> { desk.agent(script.model(), stops, use = listOf(use())).start("Note it", alice, "r1", owner = aliceOwner) }
            stopped = true
            assertEquals(listOf("note one", "note two"), desk.ops)

            assertFailsWith<LimitExceededException> { desk.agent(script.model(), store, use = listOf(use())).resume("r1", alice, aliceOwner) }

            assertEquals(listOf("note one", "note two"), desk.ops, "a third call got past a cap of 2")
        }
    }

    @Test
    fun `a write whose outcome was unknown counts once, before and after it is reconciled`() = runBlocking {
        val cap = { listOf<AgentMiddleware<Customer>>(toolCallLimitMiddleware("add_note", 2)) }
        val script = TurnScript(calls(note("c1", "one")), calls(note("c2", "two")), calls(note("c3", "three")))
        desk.onNote = { if (it == "one") throw IOException("the connection dropped") }

        // The unknown write is what the caller has to settle first, so it is what the stopped turn reports.
        val stopped = assertFailsWith<ExecutionConflictException> {
            desk.agent(script.model(), store, use = cap()).start("Note it", alice, "r1", owner = aliceOwner)
        }
        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, stopped.reason)
        clock.passWriteLeases()
        store.reconcileCompleted("r1", StepKey("tool-call:0:0", 0), "noted")

        assertFailsWith<LimitExceededException> { desk.agent(script.model(), store, use = cap()).resume("r1", alice, aliceOwner) }

        assertEquals(listOf("note two"), desk.ops)
    }

    /** What each save of run r1 keeps of the limit [name]: what is used and what each call without a result holds. */
    private fun savedCounts(name: String, saves: List<JsonObject>): List<Pair<Int, Map<String, Int>>> = saves
        .mapNotNull { it["limits"]?.jsonObject?.get(name)?.jsonObject }
        .map { count -> count.getValue("used").jsonPrimitive.int to count.getValue("held").jsonObject.mapValues { it.value.jsonPrimitive.int } }
        .fold(emptyList()) { kept, count -> if (kept.lastOrNull() == count) kept else kept + count }

    @Test
    fun `the save that enters a step holds each call a cap counts and the next one has them as used`() = runBlocking {
        val saves = CopyOnWriteArrayList<JsonObject>()
        val watched = object : ExecutionStore by store {
            override suspend fun saveRun(runId: String, status: RunStatus, state: JsonElement, expectedVersion: Long): Long =
                store.saveRun(runId, status, state, expectedVersion).also { saves += state.jsonObject }
        }
        val use = { listOf<AgentMiddleware<Customer>>(toolCallLimitMiddleware("add_note", 9), toolCallLimitMiddleware(9)) }
        val script = TurnScript(calls(search("c1"), book("c2"), note("c3", "x")), calls(note("c4", "y")))
        val id = assertIs<Turn.AwaitingApproval>(
            desk.agent(script.model(), watched, use = use()).start("Book it", alice, "r1", owner = aliceOwner),
        ).approvals.single().approvalId

        assertIs<Turn.Completed>(
            desk.agent(script.model(), watched, use = use()).resume("r1", alice, aliceOwner, ApprovalDecision.approve(id, by = "manager-bob")),
        )

        assertEquals(
            listOf(0 to emptyMap(), 0 to mapOf("0:2" to 1), 1 to emptyMap(), 1 to mapOf("1:0" to 1), 2 to emptyMap()),
            savedCounts("toolCalls:add_note#1", saves),
        )
        assertEquals(
            listOf(
                0 to emptyMap(), 0 to mapOf("0:0" to 1, "0:1" to 1, "0:2" to 1), 1 to mapOf("0:1" to 1, "0:2" to 1), 3 to emptyMap(),
                3 to mapOf("1:0" to 1), 4 to emptyMap(),
            ),
            savedCounts("toolCalls#1", saves),
        )
    }

    @Test
    fun `an agent without the cap that finishes a step counts the calls the step held`() = runBlocking {
        val cap = { listOf<AgentMiddleware<Customer>>(toolCallLimitMiddleware("create_booking", 1)) }
        val script = TurnScript(calls(book("c1"), book("c2", hotel = "hotel-2")), calls(book("c3", hotel = "hotel-3")))
        val asked = assertIs<Turn.AwaitingApproval>(
            desk.agent(script.model(), store, use = cap()).start("Book it", alice, "r1", owner = aliceOwner),
        ).approvals

        val again = assertIs<Turn.AwaitingApproval>(
            desk.agent(script.model(), store).resume(
                "r1", alice, aliceOwner, ApprovalDecision.approve(asked[0].approvalId, by = "manager-bob"),
                ApprovalDecision.reject(asked[1].approvalId, by = "manager-bob", message = "no"),
            ),
        ).approvals.single()

        val kept = store.loadRun("r1")!!.run.state.jsonObject.getValue("limits").jsonObject.getValue("toolCalls:create_booking#1").jsonObject
        assertEquals(buildJsonObject { put("used", 1); put("held", buildJsonObject { }) }, kept, "the booking that ran and not the one refused")
        assertFailsWith<LimitExceededException> {
            desk.agent(script.model(), store, use = cap()).resume("r1", alice, aliceOwner, ApprovalDecision.approve(again.approvalId, by = "manager-bob"))
        }
        assertEquals(listOf("book hotel-1"), desk.ops)
    }

    @Test
    fun `a write whose outcome is unknown stays held in the turn`() = runBlocking {
        val cap = { listOf<AgentMiddleware<Customer>>(toolCallLimitMiddleware("add_note", 2)) }
        desk.onNote = { throw IOException("the connection dropped") }
        assertFailsWith<ExecutionConflictException> {
            desk.agent(TurnScript(calls(note("c1", "one"))).model(), store, use = cap()).start("Note it", alice, "r1", owner = aliceOwner)
        }

        val kept = store.loadRun("r1")!!.run.state.jsonObject.getValue("limits").jsonObject.getValue("toolCalls:add_note#1").jsonObject
        assertEquals(buildJsonObject { put("used", 0); put("held", buildJsonObject { put("0:0", 1) }) }, kept)
    }

    @Test
    fun `a cap on a tool the agent does not have is refused when the agent is built`() {
        val refused = assertFailsWith<KaitConfigurationException> {
            desk.agent(TurnScript().model(), store, use = listOf(toolCallLimitMiddleware("search_hotel", 2)))
        }

        assertEquals("KAIT-E216", refused.code)
        assertTrue("search_hotels" in refused.message!!, refused.message)
    }

    @Test
    fun `an approved call counts once against the tool call limit`() = runBlocking {
        val script = TurnScript(calls(book("c1")), calls(search("c2")))
        val id = paused(script, listOf(toolCallLimitMiddleware(1)))
        val agent = { desk.agent(script.model(), store, use = listOf(toolCallLimitMiddleware(1))) }
        assertIs<Turn.AwaitingApproval>(agent().resume("r1", alice, aliceOwner))

        assertFailsWith<LimitExceededException> {
            agent().resume("r1", alice, aliceOwner, ApprovalDecision.approve(id, by = "manager-bob"))
        }

        assertEquals(listOf("book hotel-1"), desk.ops, "the booking had room, the search after it had none")
    }

    @Test
    fun `a turn stopped after any change to its store counts each call once`() = runBlocking {
        val agent = { over: ExecutionStore, script: TurnScript, desk: TurnDesk ->
            desk.agent(script.model(), over, use = listOf(toolCallLimitMiddleware(2)))
        }
        val script = { TurnScript(calls(search("c1"), note("c2", "late arrival")), calls(search("c3"))) }
        val uncut = CutStore(InMemoryExecutionStore())
        assertFailsWith<LimitExceededException> { agent(uncut, script(), TurnDesk()).start("Note it", alice, "r1", owner = aliceOwner) }

        var resumed = 0
        for (cut in 1 until uncut.writes.get()) {
            val cutStore = CutStore(InMemoryExecutionStore()).apply { cutAt = cut }
            val cutScript = script()
            val cutDesk = TurnDesk()
            val first = launch(start = CoroutineStart.LAZY) {
                agent(cutStore, cutScript, cutDesk).start("Note it", alice, "r1", owner = aliceOwner)
            }
            cutStore.job = first
            first.join()
            cutStore.cutAt = 0
            // Stopped between the note's start and its end, the turn waits for a reconciler, whatever the limit.
            if (cutStore.loadRun("r1")!!.outcomeUnknown.isNotEmpty()) continue

            assertFailsWith<LimitExceededException>("cut $cut") { agent(cutStore, cutScript, cutDesk).resume("r1", alice, aliceOwner) }

            assertEquals(2, cutScript.requests.size, "cut $cut: the first two calls had room")
            assertEquals(1, cutDesk.ops.count { it == "note late arrival" }, "cut $cut")
            resumed++
        }
        assertTrue(resumed > 3, "only $resumed cuts were resumed")
    }

    @Test
    fun `provider attempts and usage add up over the pause`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val id = paused(script, emptyList())

        val done = desk.agent(script.model(), store)
            .resume("r1", alice, aliceOwner, ApprovalDecision.approve(id, by = "manager-bob"))

        val result = assertIs<Turn.Completed>(done).result
        assertEquals(2, result.providerAttempts)
        assertEquals(2, script.requests.size)
    }
}
