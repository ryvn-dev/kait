@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.childRunId
import dev.ryvn.kait.core.finishExpiredTurns
import dev.ryvn.kait.core.finishRun
import dev.ryvn.kait.core.modelCallLimitMiddleware
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.toolCallLimitMiddleware
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** The state [state], of a turn this version wrote, as 0.2.0-alpha.2 would have written it: in format 5. */
internal fun asFormatFive(state: JsonObject, vararg changes: Pair<String, JsonElement>): JsonObject {
    val added = setOf("requires", "config", "settled", "settledFrom", "limits", "children", "writeCalls")
    val counts = mapOf("completedToolCalls" to JsonArray(emptyList()), "limitCounts" to JsonObject(emptyMap())).takeIf { "messages" in state }
    return JsonObject(counts.orEmpty() + (state - added) + ("kaitTurn" to JsonPrimitive(5)) + changes)
}

/** Turns this state into what [asFormatFive] makes of it. */
internal fun MutableMap<String, JsonElement>.becomeFormatFive() {
    val older = asFormatFive(JsonObject(toMap()))
    clear()
    putAll(older)
}

/** What the state of a completed turn holds: none of its history, calls or arguments. */
internal val finishedTurnFields: Set<String> = setOf("kaitTurn", "requires", "config", "owner", "phase", "children", "notStarted")

/** What turn state holds since format 6, and how a turn of an earlier format becomes one. */
class TurnFormatSixTest {
    private val clock = TestClock(at("10:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val desk = TurnDesk()
    private val alice = Customer("alice")
    private val child = childRunId("r1", 0, 0)

    private suspend fun stateIn(store: ExecutionStore, runId: String = "r1"): JsonObject = store.loadRun(runId)!!.run.state.jsonObject

    private suspend fun state(runId: String = "r1"): JsonObject = stateIn(store, runId)

    private suspend fun rewrite(change: (JsonObject) -> JsonObject) {
        val stored = store.loadRun("r1")!!.run
        store.withRunLease("r1") { store.saveRun("r1", stored.status, change(stored.state.jsonObject), stored.version) }
    }

    private fun JsonObject.word(key: String): String? = (get(key) as? JsonPrimitive)?.content
    private fun JsonObject.words(vararg keys: String): List<String?> = keys.map { word(it) }
    private fun JsonObject.list(key: String): List<JsonObject> = getValue(key).jsonArray.map { it.jsonObject }
    private fun JsonObject.format(): Int = getValue("kaitTurn").jsonPrimitive.int

    private fun json(vararg fields: Pair<String, Any?>): JsonObject = JsonObject(
        fields.associate { (key, value) ->
            key to when (value) {
                null -> JsonNull
                is JsonElement -> value
                is Int -> JsonPrimitive(value)
                is Boolean -> JsonPrimitive(value)
                else -> JsonPrimitive(value.toString())
            }
        },
    )

    private suspend fun start(agent: Agent<Customer>): Turn = agent.start("Book it", alice, "r1", owner = aliceOwner)

    private suspend fun resume(agent: Agent<Customer>, vararg decisions: ApprovalDecision): Turn =
        agent.resume("r1", alice, aliceOwner, *decisions)

    private suspend fun pausedOn(agent: Agent<Customer>): List<String> =
        assertIs<Turn.AwaitingApproval>(start(agent)).approvals.map { it.approvalId }

    private fun yes(id: String) = ApprovalDecision.approve(id, by = "manager-bob")

    @Test
    fun `a turn names its format, what it requires and the configuration it runs under`() = runBlocking {
        val agent = desk.agent(TurnScript(calls(book("c1"))).model(), store, use = listOf(modelCallLimitMiddleware(9)))
        pausedOn(agent)

        val written = state()
        assertEquals(6, written.format())
        assertEquals(JsonArray(emptyList()), written["requires"])
        assertEquals(canonicalArgumentsHash(agent.manifest()).removePrefix("sha256:"), written.word("config"))
        assertEquals(JsonPrimitive(0), written["settledFrom"])
        assertEquals(json("modelCalls#1" to json("used" to 1, "held" to json())), written["limits"])
        assertEquals(emptySet(), written.keys intersect setOf("completedToolCalls", "limitCounts", "stop"))
        assertEquals(JsonArray(listOf(JsonPrimitive(0))), written["writeCalls"])
        assertEquals(emptyList(), written.list("children"))
    }

    @Test
    fun `a turn keeps how each of its calls ended, a write with its key and the arguments it ran with`() = runBlocking {
        val answers = object : AgentMiddleware<Customer> {
            override suspend fun wrapToolCall(
                request: ToolCallRequest,
                context: Customer,
                handler: suspend (ToolCallRequest) -> ToolResult,
            ): ToolResult =
                if (request.arguments["city"] == JsonPrimitive("Porto")) ToolResult(request.call.id, "cached") else handler(request)
        }
        val porto = ToolCall("c2", "search_hotels", buildJsonObject { put("city", "Porto") })
        val unknown = ToolCall("c4", "fly", JsonObject(emptyMap()))
        val script = TurnScript(calls(search("c1"), porto, book("c3"), unknown, book("c5", hotel = "hotel-2")), calls(book("c6")))
        fun agent() = desk.agent(script.model(), store, editable = true, use = listOf(answers))
        val (first, second) = pausedOn(agent())
        val edited = bookingArguments("hotel-9", 200)

        assertIs<Turn.AwaitingApproval>(
            resume(
                agent(), ApprovalDecision.approve(first, by = "manager-bob", arguments = edited),
                ApprovalDecision.reject(second, by = "manager-bob", message = "No."),
            ),
        )

        fun ended(index: Int, tool: String, writes: Boolean, vararg how: Pair<String, Any?>) = json(
            "step" to 0, "index" to index, "callId" to "c${index + 1}", "tool" to tool, "writes" to writes, *how,
        )
        assertEquals(
            listOf(
                ended(
                    0, "search_hotels", false,
                    "outcome" to "completed", "handler" to "returned", "stored" to "stored", "answered" to "handler",
                ),
                ended(
                    1, "search_hotels", false,
                    "outcome" to "completed", "handler" to "notCalled", "stored" to "nothingToStore", "answered" to "middleware",
                ),
                ended(
                    2, "create_booking", true,
                    "outcome" to "completed", "handler" to "returned", "stored" to "stored", "answered" to "handler",
                    "key" to "book:alice:hotel-9:200", "arguments" to edited,
                ),
                ended(
                    3, "fly", false,
                    "outcome" to "rejected", "handler" to "notCalled", "stored" to "nothingToStore", "answered" to "nobody",
                ),
                ended(
                    4, "create_booking", true,
                    "outcome" to "rejected", "handler" to "notCalled", "stored" to "stored", "answered" to "nobody",
                ),
            ),
            state().list("settled"),
        )
    }

    @Test
    fun `an entry says the same whether the process that ran its call lived to save it or not`() = runBlocking {
        suspend fun settled(stops: Boolean): List<JsonObject> {
            val store = InMemoryExecutionStore(clock = clock)
            val desk = TurnDesk()
            val script = TurnScript(calls(note("c1", "one"), search("c2")), calls(book("c3")))
            var stopped = !stops
            val watched = WatchedStore(store) { _, _, _ -> if (desk.ops.size == 2 && !stopped) throw IOException("the process stopped") }
            if (stops) {
                assertFailsWith<Exception> { desk.agent(script.model(), watched).start("Note it", alice, "r1", owner = aliceOwner) }
                stopped = true
                assertIs<Turn.AwaitingApproval>(desk.agent(script.model(), watched).resume("r1", alice, aliceOwner))
            } else {
                assertIs<Turn.AwaitingApproval>(desk.agent(script.model(), watched).start("Note it", alice, "r1", owner = aliceOwner))
            }
            assertEquals(1, desk.ops.count { it == "note one" })
            return stateIn(store).list("settled")
        }

        val whole = settled(stops = false)
        assertEquals(listOf("add_note", "search_hotels"), whole.map { it.word("tool") })
        assertEquals("note:alice:one", whole.first().word("key"))
        assertEquals(whole, settled(stops = true))
    }

    @Test
    fun `a write whose outcome was unknown is kept as its step says once it is reconciled`() = runBlocking {
        desk.onNote = { throw IOException("the connection dropped") }
        val script = TurnScript(calls(note("c1", "one")), calls(book("c2")), calls(book("c3")))
        assertFailsWith<ExecutionConflictException> { start(desk.agent(script.model(), store) { maxSteps = 2 }) }
        val unknown = state().list("settled").single()
        assertEquals(
            listOf("unknown", "outcomeUnknown", "handler", "note:alice:one"), unknown.words("outcome", "handler", "answered", "key"),
        )
        clock.passWriteLeases()
        store.reconcileCompleted("r1", StepKey("tool-call:0:0", 0), "noted")

        assertIs<Turn.AwaitingApproval>(resume(desk.agent(script.model(), store)))

        val now = state().list("settled").single()
        assertEquals(
            listOf("completed", "outcomeUnknown", "stored", "handler"), now.words("outcome", "handler", "stored", "answered"),
        )
        assertEquals(unknown["key"], now["key"])
    }

    @Test
    fun `state that requires what this version does not know, or uses a word it does not know, is refused and left as it is`() = runBlocking {
        val script = TurnScript(calls(search("c1"), book("c2")))
        fun agent() = desk.agent(script.model(), store, use = listOf(toolCallLimitMiddleware(9)))
        val id = pausedOn(agent()).single()
        val good = state()
        val entry = good.list("settled").single()
        fun entryWith(vararg fields: Pair<String, JsonElement>) = "settled" to JsonArray(listOf(JsonObject(entry + fields)))
        fun limit(vararg fields: Pair<String, Any?>) = "limits" to json("toolCalls#1" to json(*fields))
        val damages: List<Pair<String, JsonElement?>> = listOf(
            "requires" to JsonArray(listOf(JsonPrimitive("parts"))),
            "requires" to JsonPrimitive("parts"),
            "requires" to null,
            "config" to null,
            "config" to JsonPrimitive("abc"),
            "stop" to json("id" to "s1"),
            "settled" to null,
            "settledFrom" to null,
            "settledFrom" to JsonPrimitive(-1),
            entryWith("outcome" to JsonPrimitive("Completed")),
            entryWith("outcome" to JsonPrimitive("skipped")),
            entryWith("handler" to JsonPrimitive("paused")),
            entryWith("stored" to JsonPrimitive("elsewhere")),
            entryWith("answered" to JsonPrimitive("policy")),
            entryWith("key" to JsonPrimitive("k1")),
            entryWith("writes" to JsonPrimitive("no")),
            "settled" to JsonArray(listOf(entry, entry)),
            "limits" to null,
            limit("used" to -1, "held" to json()),
            limit("used" to 1),
            limit("used" to 1, "held" to json("first" to 1)),
            limit("used" to JsonPrimitive(1.5), "held" to json()),
            limit("used" to JsonPrimitive(9_007_199_254_740_993), "held" to json()),
            "children" to null,
            "children" to JsonArray(listOf(json("step" to 0, "index" to 0, "runId" to "r9"))),
            "writeCalls" to JsonArray(listOf(JsonPrimitive(7))),
            "kaitTurn" to JsonPrimitive(7),
        )
        for ((field, value) in damages) {
            val damaged = JsonObject(if (value == null) good - field else good + (field to value))
            rewrite { damaged }
            val version = store.loadRun("r1")!!.run.version

            val refused = assertFailsWith<KaitException>("$field = $value") { resume(agent(), yes(id)) }

            assertEquals("KAIT-E138", refused.code, "$field = $value: ${refused.message}")
            val now = store.loadRun("r1")!!
            assertEquals(damaged, now.run.state, "$field = $value")
            assertEquals(version, now.run.version, "$field = $value")
            assertEquals(ApprovalState.Pending, now.approvals.single().state, "$field = $value")
        }
        assertEquals(listOf("search"), desk.ops)
        rewrite { good }
        assertIs<Turn.Completed>(resume(agent(), yes(id)))
        assertEquals(listOf("search", "book hotel-1"), desk.ops)
    }

    @Test
    fun `a field of state this version does not know is no reason to refuse it`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val id = pausedOn(desk.agent(script.model(), store)).single()
        rewrite { JsonObject(it + ("note" to JsonPrimitive("later"))) }

        assertIs<Turn.Completed>(resume(desk.agent(script.model(), store), yes(id)))
        assertEquals(listOf("book hotel-1"), desk.ops)
    }

    @Test
    fun `a finished turn says that it finished and which calls of its last reply it never started`() = runBlocking {
        assertIs<Turn.Completed>(start(desk.agent(TurnScript(calls(search("c1"))).model(), store)))
        val state = state()
        assertEquals(setOf("kaitTurn", "requires", "config", "owner", "phase", "children", "notStarted"), state.keys)
        assertEquals("finished", state.word("phase"))
        assertEquals(emptyList(), state.list("notStarted"))

        desk.onNote = { throw ToolException("add_note", "the note book is closed") }
        val reply = calls(search("c1"), note("c2", "one"), note("c3", "two"), ToolCall("c4", "fly", JsonObject(emptyMap())))
        val stopped = desk.agent(TurnScript(reply).model(), store) {
            throwOnToolError = true
            maxParallelTools = 1
        }
        assertFailsWith<ToolException> { stopped.start("Note it", alice, "r2", owner = aliceOwner) }

        assertEquals(RunStatus.Finished, store.loadRun("r2")!!.run.status)
        assertEquals(
            listOf(
                json("step" to 0, "index" to 2, "tool" to "add_note", "writes" to true),
                json("step" to 0, "index" to 3, "tool" to "fly"),
            ),
            state("r2").list("notStarted"),
        )
        assertEquals(listOf("search", "search"), desk.ops)

        val limited = desk.agent(TurnScript(calls(search("c1")), calls(note("c2", "one"))).model(), store) { maxSteps = 2 }
        assertFailsWith<MaxStepsExceededException> { limited.start("Note it", alice, "r3", owner = aliceOwner) }

        assertEquals(listOf(json("step" to 1, "index" to 0, "tool" to "add_note", "writes" to true)), state("r3").list("notStarted"))
    }

    @Test
    fun `a turn given up says who gave it up and which calls it never started`() = runBlocking {
        for (by in listOf("finishRun", "expiry")) {
            clock.set(at("10:00"))
            val store = InMemoryExecutionStore(clock = clock)
            val agent = TurnDesk().agent(TurnScript(calls(search("c1"), book("c2"), note("c3", "one"))).model(), store)
            assertIs<Turn.AwaitingApproval>(agent.start("Book it", alice, "r1", owner = aliceOwner))
            val before = stateIn(store)

            if (by == "finishRun") {
                store.finishRun("r1")
            } else {
                clock.set(at("11:00"))
                assertEquals(listOf("r1"), store.finishExpiredTurns(grace = 5.minutes))
            }

            val state = stateIn(store)
            assertEquals(setOf("kaitTurn", "requires", "config", "owner", "phase", "by", "children", "notStarted"), state.keys, by)
            assertEquals(listOf("6", "abandoned", by), state.words("kaitTurn", "phase", "by"))
            assertEquals(before["config"], state["config"])
            assertEquals(
                listOf(
                    json("step" to 0, "index" to 1, "tool" to "create_booking", "writes" to true),
                    json("step" to 0, "index" to 2, "tool" to "add_note", "writes" to true),
                ),
                state.list("notStarted"), by,
            )
            val end = store.runRecord("r1").list("events").single { it.word("kind") == "run.finished" }
            assertEquals(by, end.word("by"))
            val refused = assertFailsWith<ExecutionConflictException> { agent.resume("r1", alice, aliceOwner) }
            assertEquals(ExecutionConflictReason.RunFinished, refused.reason)
        }
    }

    @Test
    fun `a paused turn of format 5 is not rewritten while a person still has to decide`() = runBlocking {
        val script = TurnScript(calls(search("c1"), book("c2"), book("c3", hotel = "hotel-2")))
        fun agent() = desk.agent(script.model(), store)
        val (first, second) = pausedOn(agent())
        rewrite { asFormatFive(it) }
        val before = store.loadRun("r1")!!.run

        assertEquals(2, assertIs<Turn.AwaitingApproval>(resume(agent())).approvals.size)
        assertEquals(before.state, state())
        assertEquals(before.version, store.loadRun("r1")!!.run.version)

        assertIs<Turn.AwaitingApproval>(resume(agent(), yes(first)))
        assertEquals(before.state, state())
        assertEquals(RunStatus.Waiting, store.loadRun("r1")!!.run.status)

        assertIs<Turn.Completed>(resume(agent(), yes(second)))
        assertEquals(listOf("search", "book hotel-1", "book hotel-2"), desk.ops)
    }

    @Test
    fun `a turn of format 5 that goes on is saved in format 6 before its next handler and its next model call`() = runBlocking {
        val seen = mutableListOf<String>()
        val script = TurnScript(calls(note("c1", "one"), book("c2")))
        val id = pausedOn(desk.agent(script.model(), store, noteNeedsPerson = true)).let { ids -> ids.map(::yes) }
        rewrite { asFormatFive(it) }
        desk.onNote = { seen += "handler reads format ${state().format()}" }
        val asks = FakeModel {
            seen += "model reads format ${state().format()}"
            ModelResponse(Message.Assistant("done"))
        }

        assertIs<Turn.Completed>(resume(desk.agent(asks, store, noteNeedsPerson = true), *id.toTypedArray()))

        assertEquals(listOf("handler reads format 6", "model reads format 6"), seen)
    }

    @Test
    fun `a turn of format 5 that stopped before it answered is saved in format 6 before anything else of it runs`() = runBlocking {
        for (phase in listOf("started", "model", "tools")) {
            val store = InMemoryExecutionStore(clock = clock)
            val desk = TurnDesk()
            var stops = true
            var asked = false
            val watched = WatchedStore(store) { _, _, state ->
                if (stops && phase == "started" && state.word("phase") == "model") throw IOException("the process stopped")
                if (stops && phase == "model" && asked) throw IOException("the process stopped")
                if (stops && phase == "tools" && desk.ops.isNotEmpty()) throw IOException("the process stopped")
            }
            val seen = mutableListOf<String>()
            suspend fun note(what: String) {
                if (!stops) seen += "$what ${stateIn(store).format()}"
            }
            val model = FakeModel { request ->
                note("model")
                asked = true
                when {
                    request.messages.none { it is Message.ToolOutput } -> calls(search("c1"))
                    else -> ModelResponse(Message.Assistant("done"))
                }
            }
            val hook = object : AgentMiddleware<Customer> {
                override suspend fun beforeModel(state: AgentState, context: Customer): AgentState = state.also { note("hook") }
            }
            desk.restriction = { ToolDecision.Allow.also { note("call") } }
            fun agent() = desk.agent(model, watched, use = listOf(hook)) { maxRetries = 0 }
            assertFailsWith<Exception> { agent().start("Find it", alice, "r1", owner = aliceOwner) }
            stops = false
            val stopped = store.loadRun("r1")!!.run
            assertEquals(phase, stopped.state.jsonObject.word("phase"))
            store.withRunLease("r1") { store.saveRun("r1", stopped.status, asFormatFive(stopped.state.jsonObject), stopped.version) }

            assertIs<Turn.Completed>(agent().resume("r1", alice, aliceOwner))

            assertTrue(seen.isNotEmpty() && seen.all { it.endsWith(" 6") }, "$phase: $seen")
        }
    }

    @Test
    fun `a turn of format 5 keeps the names of its calls and its counts, under the names of its limits`() = runBlocking {
        val script = TurnScript(calls(search("c1"), book("c2")), calls(book("c3")))
        fun limits() = listOf<AgentMiddleware<Customer>>(modelCallLimitMiddleware(9), toolCallLimitMiddleware("search_hotels", 9))
        val id = pausedOn(desk.agent(script.model(), store, use = limits())).single()
        rewrite {
            asFormatFive(
                it, "completedToolCalls" to JsonArray(listOf(JsonPrimitive("add_note"))),
                "limitCounts" to json("modelCalls@4" to 5, "toolCalls:search_hotels@5" to 2, "toolCalls:gone@6" to 3),
            )
        }

        assertIs<Turn.AwaitingApproval>(resume(desk.agent(script.model(), store, use = limits()), yes(id)))

        val now = state()
        assertEquals(6, now.format())
        // The search had its result in the paused step, and format 5 did not say who answered it.
        assertEquals(JsonPrimitive(1), now["settledFrom"])
        assertEquals(listOf("create_booking"), now.list("settled").map { it.word("tool") })
        assertEquals(listOf("add_note", "search_hotels"), now.getValue("completedToolCalls").jsonArray.map { it.jsonPrimitive.content })
        assertEquals(
            json(
                "modelCalls#1" to json("used" to 6, "held" to json()),
                "toolCalls:gone#1" to json("used" to 3, "held" to json()),
                "toolCalls:search_hotels#1" to json("used" to 2, "held" to json()),
            ),
            now["limits"],
        )
    }

    @Test
    fun `a count of a kind this version does not know is kept as it was, and one it knows settles what a call held`() = runBlocking {
        val script = TurnScript(calls(book("c1")), calls(book("c2")))
        fun agent() = desk.agent(script.model(), store, use = listOf(toolCallLimitMiddleware("create_booking", 9)))
        val id = pausedOn(agent()).single()
        val kept = json("used" to JsonPrimitive(9_007_199_254_740_992), "held" to json("0:0" to 40))
        rewrite {
            val counted = json("used" to 3, "held" to json("0:0" to 1))
            JsonObject(it + ("limits" to json("amount:refund#1" to kept, "toolCalls:create_booking#1" to counted)))
        }

        assertIs<Turn.AwaitingApproval>(resume(agent(), yes(id)))

        val counted = json("used" to 4, "held" to json("1:0" to 1))
        assertEquals(json("amount:refund#1" to kept, "toolCalls:create_booking#1" to counted), state()["limits"])
    }

    @Test
    fun `a call to a child agent is kept with the child's run`() = runBlocking {
        val shop = Shop()
        val seen = mutableListOf<JsonObject>()
        shop.onParentModel = { if (shop.parentRequests.get() == 2) seen += state() }
        fun parent() = shop.parent(store, shop.child(store, approval = true))
        val waiting = assertIs<Turn.AwaitingApproval>(start(parent()))
        val handed = json("step" to 0, "index" to 0, "runId" to child)
        assertEquals(listOf(handed), state().list("children"))
        assertEquals(emptyList(), state().list("settled"))

        assertIs<Turn.Completed>(resume(parent(), yes(waiting.approvals.single().approvalId)))

        val entry = seen.single().list("settled").single()
        assertEquals(
            listOf("stock", "completed", "returned", "stored", "handler"),
            entry.words("tool", "outcome", "handler", "stored", "answered"),
        )
        assertEquals(listOf(handed), state().list("children"))
        assertEquals("finished", state(child).word("phase"))
        assertEquals(6, state(child).format())
    }

    @Test
    fun `a waiting parent of format 5 is saved in format 6 before its child is touched`() = runBlocking {
        val shop = Shop()
        val order = mutableListOf<String>()
        val watched = WatchedStore(store)
        fun parent() = shop.parent(watched, shop.child(watched, approval = true))
        val waiting = assertIs<Turn.AwaitingApproval>(start(parent()))
        for (run in listOf(child, "r1")) {
            val stored = store.loadRun(run)!!.run
            store.withRunLease(run) { store.saveRun(run, stored.status, asFormatFive(stored.state.jsonObject), stored.version) }
        }
        watched.beforeSave = { runId, _, state -> order += "${if (runId == child) "child" else "parent"} ${state.format()}" }
        shop.onReserve = { order += "handler ${state().format()} ${state(child).format()}" }

        assertIs<Turn.Completed>(resume(parent(), yes(waiting.approvals.single().approvalId)))

        assertEquals("parent 6", order.first())
        assertTrue("handler 6 6" in order, "$order")
        assertEquals(listOf("lamp"), shop.reserved)
    }

    @Test
    fun `a parent refuses a finished child whose state this version does not know`() = runBlocking {
        for (change in listOf("requires" to JsonArray(listOf(JsonPrimitive("parts"))), "kaitTurn" to JsonPrimitive(7))) {
            val store = InMemoryExecutionStore(clock = clock)
            val shop = Shop()
            var stops = true
            val watched = WatchedStore(store) { runId, _, _ ->
                if (stops && runId == "r1" && store.loadRun(child)?.run?.status == RunStatus.Finished) throw IOException("the process stopped")
            }
            assertFailsWith<Exception> { shop.parent(watched, shop.child(watched)).start("Reserve", alice, "r1", owner = aliceOwner) }
            stops = false
            assertEquals(RunStatus.Finished, store.loadRun(child)!!.run.status)
            val later = object : RunLeases by watched {
                override suspend fun loadRun(runId: String): StoredRun? = store.loadRun(runId)?.let { read ->
                    if (runId != child) return@let read
                    val run = RunSnapshot(child, read.run.status, JsonObject(read.run.state.jsonObject + change), read.run.version)
                    StoredRun(run, read.steps, read.approvals)
                }
            }

            val refused = assertFailsWith<KaitException>("$change") {
                shop.parent(later, shop.child(later)).resume("r1", alice, aliceOwner)
            }

            assertEquals("KAIT-E138", refused.code, "$change: ${refused.message}")
            assertEquals(listOf("lamp"), shop.reserved)
        }
    }

    @Test
    fun `a delegation a middleware answered on a resume is recorded as one that ran elsewhere`() = runBlocking {
        val shop = Shop()
        assertIs<Turn.AwaitingApproval>(start(shop.parent(store, shop.child(store, approval = true))))
        val answers = object : AgentMiddleware<Customer> {
            override suspend fun wrapToolCall(
                request: ToolCallRequest,
                context: Customer,
                handler: suspend (ToolCallRequest) -> ToolResult,
            ): ToolResult = ToolResult(request.call.id, "from the cache")
        }
        val seen = mutableListOf<JsonObject>()
        shop.onParentModel = { seen += state() }

        assertIs<Turn.Completed>(resume(shop.parent(store, shop.child(store, approval = true)) { middleware { use(answers) } }))

        val entry = seen.single().list("settled").single()
        assertEquals(
            listOf("completed", "stillRunning", "stored", "middleware"), entry.words("outcome", "handler", "stored", "answered"),
        )
        val told = store.runRecord("r1").list("events")
        assertEquals("Substituted", told.last { it.word("kind") == "tool.moved" }.word("to"))
        assertEquals("Completed", told.single { it.word("kind") == "tool.substituted" }.word("outcome"))
        assertEquals("abandoned", state(child).word("phase"))
        assertEquals(null, state(child)["by"])
    }
}
