@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.middleware

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.ApprovalBinding
import dev.ryvn.kait.ApprovalCall
import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.LimitExceededException
import dev.ryvn.kait.MaxStepsExceededException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.RunEnd
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolCallRequest
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolDeniedException
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.ToolResult
import dev.ryvn.kait.ToolsBuilder
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnEvent
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.childAgent
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.resume
import dev.ryvn.kait.runScope
import dev.ryvn.kait.start
import dev.ryvn.kait.streamResume
import dev.ryvn.kait.streamTurn
import dev.ryvn.kait.test.CrashTest
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.test.StorePoint
import dev.ryvn.kait.test.FaultyStore as StoppingStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
import java.time.Clock
import java.time.Duration as JavaDuration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * Everyone who says how a managed tool call ended says the same, once: the stream's ToolFinished event, the listener, the
 * run's record, the call's stored step, and the result the model reads next. Each cell is one way a call can end, for a
 * write that needs no person, one that was approved, one approved with changed arguments, a read, and a call to a child
 * agent, over a store that works and over one that does not take the start or the end.
 *
 * A disabled test is a cell where they disagree today: it asserts what they should say, and fails when enabled.
 */
class SettlementProductTest {
    @Serializable
    private data class Room(val id: String)

    private class Heard(private val then: suspend () -> Unit = {}) : AgentListener<Unit> {
        val calls = mutableListOf<ToolCallRecord>()
        val runs = mutableListOf<RunSummary>()

        override suspend fun onToolCall(call: ToolCallRecord, context: Unit) {
            calls += call
            then()
        }

        override suspend fun onRunEnd(run: RunSummary, context: Unit) {
            runs += run
        }
    }

    private class SetClock(var now: Instant = Instant.parse("2026-01-05T09:00:00Z")) : Clock() {
        override fun instant(): Instant = now

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this
    }

    /** [kept], with what it does at each write that decides a call's end open to a test. */
    private class FaultyStore(val kept: InMemoryExecutionStore) : ExecutionStore by kept, RunLeases, RunRecords {
        var requestApproval: suspend (suspend () -> Long) -> Long = { it() }
        var startStep: suspend (suspend () -> Long) -> Long = { it() }
        var endStep: suspend (suspend () -> Long) -> Long = { it() }
        var proposedEvent: suspend (suspend () -> Unit) -> Unit = { it() }
        var endEvent: suspend (suspend () -> Unit) -> Unit = { it() }
        var saveRun: suspend (String, RunStatus, suspend () -> Long) -> Long = { _, _, save -> save() }

        override suspend fun saveRun(runId: String, status: RunStatus, state: JsonElement, expectedVersion: Long): Long =
            saveRun(runId, status) { kept.saveRun(runId, status, state, expectedVersion) }

        override suspend fun requestApproval(
            runId: String,
            approvalId: String,
            binding: ApprovalBinding,
            expiresAt: Instant,
            expectedVersion: Long,
        ): Long = requestApproval { kept.requestApproval(runId, approvalId, binding, expiresAt, expectedVersion) }

        override suspend fun startStep(runId: String, step: StepKey, intent: JsonElement, expectedVersion: Long): Long =
            startStep { kept.startStep(runId, step, intent, expectedVersion) }

        override suspend fun completeStep(runId: String, step: StepKey, result: JsonElement, expectedVersion: Long): Long =
            endStep { kept.completeStep(runId, step, result, expectedVersion) }

        override suspend fun failStep(runId: String, step: StepKey, error: JsonElement, expectedVersion: Long): Long =
            endStep { kept.failStep(runId, step, error, expectedVersion) }

        override suspend fun appendRunEvent(runId: String, eventId: String, event: JsonObject) {
            val append: suspend () -> Unit = { kept.appendRunEvent(runId, eventId, event) }
            when {
                event.getValue("kind").jsonPrimitive.content == "tool.proposed" -> proposedEvent(append)
                event.getValue("data").jsonObject["from"]?.jsonPrimitive?.content == "Executing" -> endEvent(append)
                else -> append()
            }
        }

        override suspend fun <T> withRunLease(runId: String, block: suspend () -> T): T = kept.withRunLease(runId, block)

        override suspend fun checkRunLease(runId: String) = kept.checkRunLease(runId)

        override suspend fun runRecord(runId: String): JsonObject = kept.runRecord(runId)
    }

    /**
     * One call and what happens to it: its [handler], the middleware [around] it inside the listener, its [store] and the
     * [limit] of its run. [heard] runs once the listener was told.
     */
    private class Case(
        val tool: String = "book",
        val argumentsError: String? = null,
        val handler: suspend () -> String = { "the room is booked" },
        val around: suspend (ToolCallRequest, suspend () -> ToolResult) -> ToolResult = { _, handler -> handler() },
        val allow: suspend () -> ToolDecision = { ToolDecision.Allow },
        val onRejected: suspend () -> Unit = {},
        val finishReason: FinishReason = FinishReason.ToolCalls,
        val limit: Duration? = null,
        val heard: suspend () -> Unit = {},
        val store: FaultyStore.() -> Unit = {},
    )

    /** Whether a person is asked about the call, and what they answer. */
    private enum class Person { NotAsked, Approves, Edits }

    /**
     * What each reader says of one call: the outcomes of its ToolFinished [events], of what the listener [heard] and of
     * its end in the run's [record], how its [step] is stored, how many calls the record lists as [uncertain], what
     * the [model] reads, and what its turn says of it while it is [paused] by a later call, if it is.
     */
    private data class Told(
        val events: List<String>,
        val heard: List<String>,
        val record: List<String>,
        val step: String,
        val uncertain: Int,
        val model: String,
        val paused: String = "nothing",
    )

    private companion object {
        fun room(id: String): JsonObject = buildJsonObject { put("id", id) }

        fun calls(vararg calls: ToolCall, finishReason: FinishReason = FinishReason.ToolCalls): ModelResponse =
            ModelResponse(Message.Assistant("", calls.toList()), finishReason = finishReason)
    }

    private val clock = SetClock()
    private val kept = InMemoryExecutionStore(clock = clock)
    private val owner = TurnOwner(principal = "alice", tenant = "acme")
    private val elsewhere = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @AfterTest
    fun stop() = elsewhere.cancel()

    private fun word(outcome: ToolCallOutcome, isError: Boolean): String = when (isError) {
        (outcome != ToolCallOutcome.Completed) -> outcome.name
        true -> "${outcome.name}, as an error"
        false -> "${outcome.name}, as no error"
    }

    /** What a turn of [agent] over [store], one segment after the other, let everyone hear of its one call of [tool]. */
    private inner class Watched(val store: FaultyStore, val tool: String, val heard: Heard = Heard()) {
        val runId = "r1"
        val events = mutableListOf<AgentEvent>()
        var read: Message.ToolOutput? = null
        var paused: String = "nothing"
        private var ended: Any = "nothing"
        lateinit var agent: SimpleAgent

        /**
         * Collects one segment of the turn and returns how it ended, a [Turn] or the failure. A segment that completed
         * the turn has a ToolFinished for each ToolStarted.
         */
        suspend fun segment(items: Flow<TurnEvent>): Any {
            val before = events.size
            val last = try {
                items.collect { item -> if (item is TurnEvent.Progress) events += item.event else ended = item }
                ended
            } catch (e: Exception) {
                e
            }
            if (last is Turn.Completed) {
                val seen = events.drop(before)
                assertEquals(
                    seen.filterIsInstance<AgentEvent.ToolStarted>().map { it.name }.sorted(),
                    seen.filterIsInstance<AgentEvent.ToolFinished>().map { it.name }.sorted(),
                )
            }
            return last
        }

        suspend fun start(): Any = segment(agent.streamTurn("go", runId, owner = owner))

        suspend fun resume(vararg decisions: ApprovalDecision): Any = segment(agent.streamResume(runId, owner, *decisions))

        /** Streams a run that no store keeps. */
        suspend fun stream() {
            runCatching { agent.stream("go", Unit).collect { events += it } }
        }

        fun finished(): List<AgentEvent.ToolFinished> = events.filterIsInstance<AgentEvent.ToolFinished>().filter { it.name == tool }

        suspend fun told(): Told {
            val stored = kept.loadRun(runId)
            val record = if (stored == null) null else kept.runRecord(runId)
            val events = record?.getValue("events")?.jsonArray.orEmpty().map { it.jsonObject }
            val later = events.filter { it["kind"]?.jsonPrimitive?.content == "tool.proposed" && it["step"]?.jsonPrimitive?.content == "1" }.map { it["call"] }
            val ends = events.filter { it["call"] !in later }.mapNotNull { event ->
                val outcome = event["outcome"]?.jsonPrimitive?.content
                when (event.getValue("kind").jsonPrimitive.content) {
                    "tool.moved" -> outcome
                    "tool.substituted" -> "$outcome without its handler"
                    else -> null
                }
            }
            val end = finished().lastOrNull()
            return Told(
                events = finished().map { word(it.outcome, it.isError) },
                heard = heard.calls.filter { it.name == tool }.map { word(it.outcome, it.isError) },
                record = ends,
                step = when (val step = stored?.stepRecord(StepKey("tool-call:0:0", 0))) {
                    null -> "none"
                    is StepRecord.Started -> "started"
                    is StepRecord.Completed -> step.result.jsonObject.getValue("outcome").jsonPrimitive.content
                    is StepRecord.Failed -> step.error.jsonObject.getValue("outcome").jsonPrimitive.content
                },
                uncertain = record?.getValue("summary")?.jsonObject?.getValue("uncertain")?.jsonArray.orEmpty().size,
                model = read?.let { if (it.text == end?.result && it.isError == end.isError) "the event's result" else "'${it.text}'" } ?: "nothing",
                paused = paused,
            )
        }
    }

    /** The write of [case], which asks a person first unless [person] says otherwise. */
    private fun ToolsBuilder<Unit>.book(case: Case, person: Person) {
        if (person == Person.NotAsked) {
            writeTool<Room>("book", "Books a room.", allow = { _, _ -> case.allow() }, idempotencyKey = { room, _ -> "book:${room.id}" }) { _, _, _ ->
                case.handler()
            }
        } else {
            writeTool<Room>(
                "book", "Books a room.",
                allow = { _, _ -> case.allow() },
                idempotencyKey = { room, _ -> "book:${room.id}" },
                approval = requireApproval(
                    principal = { _, _ -> "alice" },
                    tenant = { _, _ -> "acme" },
                    domainVersion = { _, _ -> "rooms@1" },
                    approvers = { _, decidedBy -> decidedBy == "bob" },
                    expiresIn = 30.minutes,
                    editable = true,
                ),
            ) { _, _, _ -> case.handler() }
        }
    }

    /**
     * A turn whose model calls the tool of [case] once and then answers; [person] is asked about the write first. Without
     * [leased] its store offers no leases, so another worker can go on with the run while this one is at work.
     */
    private fun watched(case: Case, person: Person, calls: Int = 1, leased: Boolean = true): Watched {
        val watched = Watched(FaultyStore(kept), case.tool, Heard(case.heard))
        watched.agent = createAgent {
            model = FakeModel { request ->
                watched.read = request.messages.filterIsInstance<Message.ToolOutput>().lastOrNull()
                if (watched.read != null) return@FakeModel ModelResponse(Message.Assistant("done"))
                val asked = Array(calls) { ToolCall("call-${it + 1}", case.tool, room("r-${it + 7}"), case.argumentsError) }
                calls(*asked, finishReason = case.finishReason)
            }
            maxRetries = 0
            case.limit?.let { timeout = it }
            executionStore = if (leased) watched.store else object : RunRecords by watched.store {}
            tools {
                book(case, person)
                readTool<Room>("look", "Looks at a room.") { case.handler() }
            }
            middleware {
                use(listenerMiddleware(watched.heard))
                onToolRejected { _, _ -> case.onRejected() }
                wrapToolCall { request, handler -> case.around(request) { handler(request) } }
            }
        }
        return watched
    }

    /**
     * A turn whose one call hands a reservation to a child agent, whose write runs [case]'s handler; a person is asked
     * about that write when [person] says so. The child's next model call does [thenChild] first.
     */
    private fun delegating(case: Case, person: Person = Person.NotAsked, thenChild: () -> Unit = {}): Watched {
        val watched = Watched(FaultyStore(kept), "stock")
        val child = createAgent {
            model = FakeModel { request ->
                val wrote = request.messages.filterIsInstance<Message.ToolOutput>().lastOrNull()
                if (wrote != null) {
                    thenChild()
                    return@FakeModel ModelResponse(Message.Assistant("got: ${wrote.text}"))
                }
                calls(ToolCall("call-c", "book", room("r-7")))
            }
            maxRetries = 0
            executionStore = watched.store
            tools { book(case, person) }
        }
        watched.agent = createAgent {
            model = FakeModel { request ->
                watched.read = request.messages.filterIsInstance<Message.ToolOutput>().lastOrNull()
                if (watched.read != null) return@FakeModel ModelResponse(Message.Assistant("done"))
                calls(ToolCall("call-1", "stock", buildJsonObject { put("message", "Book the room") }))
            }
            maxRetries = 0
            executionStore = watched.store
            childAgent("stock", child, "Books rooms.") { _, _ -> case.allow() }
            middleware {
                use(listenerMiddleware(watched.heard))
                wrapToolCall { request, handler -> case.around(request) { handler(request) } }
            }
        }
        return watched
    }

    private fun approval(id: String, person: Person): ApprovalDecision =
        if (person == Person.Edits) {
            ApprovalDecision.approve(id, by = "bob", arguments = room("r-8"))
        } else {
            ApprovalDecision.approve(id, by = "bob")
        }

    /** The run of [case] up to its end: started, and resumed with the decision of [person] when one is asked. */
    private suspend fun ended(case: Case, person: Person = Person.NotAsked): Watched {
        val watched = watched(case, person)
        if (person == Person.NotAsked) {
            case.store(watched.store)
            watched.start()
        } else {
            val waiting = assertIs<Turn.AwaitingApproval>(watched.start())
            case.store(watched.store)
            watched.resume(approval(waiting.approvals.single().approvalId, person))
        }
        return watched
    }

    /**
     * The turn of [case] whose next model step asks a person about another write: the turn pauses after the call ended, and
     * another process goes on with it once they approved.
     */
    private suspend fun endedBeforeAPause(case: Case): Watched {
        val watched = Watched(FaultyStore(kept), case.tool, Heard(case.heard))
        fun process() = createAgent {
            model = FakeModel { request ->
                val outputs = request.messages.filterIsInstance<Message.ToolOutput>()
                when (outputs.size) {
                    0 -> calls(ToolCall("call-1", case.tool, room("r-7")))
                    1 -> calls(ToolCall("call-2", "sign", room("r-7")))
                    else -> ModelResponse(Message.Assistant("done")).also { watched.read = outputs.first() }
                }
            }
            maxRetries = 0
            executionStore = watched.store
            tools {
                book(case, Person.NotAsked)
                readTool<Room>("look", "Looks at a room.") { case.handler() }
                writeTool<Room>(
                    "sign", "Signs for a room.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { room, _ -> "sign:${room.id}" },
                    approval = requireApproval({ _, _ -> "alice" }, { _, _ -> "acme" }, { _, _ -> "rooms@1" }, { _, by -> by == "bob" }, 30.minutes),
                ) { _, _, _ -> "signed" }
            }
            middleware {
                use(listenerMiddleware(watched.heard))
                wrapToolCall { request, handler -> if (request.name == "sign") handler(request) else case.around(request) { handler(request) } }
            }
        }
        watched.agent = process()
        val waiting = assertIs<Turn.AwaitingApproval>(watched.start())
        val state = kept.loadRun(watched.runId)!!.run.state.jsonObject
        val call = state.getValue("settled").jsonArray.single().jsonObject.mapValues { (_, value) -> value.toString().trim('"') }
        watched.paused = call.getValue("outcome").replaceFirstChar(Char::uppercaseChar) +
            if (call["answered"] == "middleware") " without its handler" else ""
        watched.agent = process()
        assertIs<Turn.Completed>(watched.resume(approval(waiting.approvals.single().approvalId, Person.Approves)))
        return watched
    }

    /** One story of a call that ended with [outcome], told once by everyone. */
    private fun story(
        outcome: ToolCallOutcome,
        step: String = if (outcome == ToolCallOutcome.Unknown) "started" else outcome.name.lowercase(),
        isError: Boolean = outcome != ToolCallOutcome.Completed,
        reachedMiddleware: Boolean = true,
        runGoesOn: Boolean = true,
    ): Told {
        val told = listOf(word(outcome, isError))
        return Told(
            events = told,
            heard = if (reachedMiddleware) told else emptyList(),
            record = listOf(outcome.name),
            step = step,
            uncertain = if (outcome == ToolCallOutcome.Unknown) 1 else 0,
            model = if (runGoesOn) "the event's result" else "nothing",
        )
    }

    /** What everyone says of a call that has not ended. */
    private val nothing = Told(emptyList(), emptyList(), emptyList(), step = "none", uncertain = 0, model = "nothing")

    /** One story of a call to a child agent, which has no step of its own in its parent's run. */
    private fun child(outcome: ToolCallOutcome): Told = story(outcome, step = "none").copy(uncertain = 0)

    /** The store's answer to a worker whose run another one moved on. */
    private fun conflict(): Nothing = throw ExecutionConflictException("r1", ExecutionConflictReason.StaleVersion)

    private fun reset(): Nothing = throw IOException("reset")

    /** The run of a write that returned, whose turn stopped before it saved the result and was then resumed to its end. */
    private suspend fun resumedUnsaved(person: Person): Watched {
        val watched = ended(Case(store = { endStep = { end -> end().also { saveRun = { _, _, _ -> reset() } } } }), person)
        assertEquals(1, watched.finished().size, "$person")
        watched.store.saveRun = { _, _, save -> save() }
        assertIs<Turn.Completed>(watched.resume(), "$person")
        return watched
    }

    /** A turn whose child agent waits for a person, and goes on as [resumed] says once they approved. */
    private suspend fun paused(resumed: Case): Watched {
        var now = Case()
        val watched = delegating(
            Case(handler = { now.handler() }, around = { request, handler -> now.around(request, handler) }, allow = { now.allow() }),
            Person.Approves,
        )
        val waiting = assertIs<Turn.AwaitingApproval>(watched.start())
        assertEquals(nothing, watched.told())
        now = resumed
        watched.resume(approval(waiting.approvals.single().approvalId, Person.Approves))
        return watched
    }

    /** Asserts every one of [cells] at once, so that a failure shows all that differ. */
    private fun assertCells(
        cells: Map<String, Pair<() -> Case, Told>>,
        person: Person = Person.NotAsked,
        end: suspend SettlementProductTest.(Case) -> Watched = { ended(it, person) },
    ) {
        val told = cells.mapValues { (_, cell) ->
            var told: Told? = null
            val fresh = SettlementProductTest()
            try {
                runTest { told = fresh.end(cell.first()).told() }
            } finally {
                fresh.stop()
            }
            told
        }
        assertEquals(cells.entries.joinToString("\n") { "${it.key}: ${it.value.second}" }, told.entries.joinToString("\n") { "${it.key}: ${it.value}" })
    }

    /** A handler that is still running when the middleware around it answers the call. */
    private fun leftRunning(tool: String): Case {
        val entered = CompletableDeferred<Unit>()
        return Case(
            tool,
            handler = {
                entered.complete(Unit)
                awaitCancellation()
            },
            around = { request, handler ->
                elsewhere.async { handler() }
                entered.await()
                ToolResult(request.call.id, "answered meanwhile")
            },
        )
    }

    /** A write whose start is still being stored when the middleware around it answers the call, or [limit] cuts it off. */
    private fun leftStarting(limit: Duration? = null): Case {
        val told = CompletableDeferred<Unit>()
        return Case(
            handler = { error("The handler ran.") },
            around = { request, handler ->
                val running = elsewhere.async { handler() }
                if (limit != null) running.await() else ToolResult(request.call.id, "answered meanwhile")
            },
            limit = limit,
            heard = { told.complete(Unit) },
            store = {
                startStep = { start ->
                    told.await()
                    start()
                }
            },
        )
    }

    private val answered: suspend (ToolCallRequest, suspend () -> ToolResult) -> ToolResult =
        { request, _ -> ToolResult(request.call.id, "answered from a cache") }

    @Test
    fun `everyone tells the same of a write, asked about or not, once`() {
        val completed = story(ToolCallOutcome.Completed)
        val unknown = story(ToolCallOutcome.Unknown, runGoesOn = false)
        val cells: Map<String, Pair<() -> Case, Told>> = mapOf(
            "it returned" to ({ Case() } to completed),
            "it failed with nothing done" to ({ Case(handler = { throw ToolException("book", "The hotel is full.") }) } to story(ToolCallOutcome.Failed)),
            "its handler refused it" to ({ Case(handler = { throw ToolDeniedException("book", "Not in your city.") }) } to story(ToolCallOutcome.Rejected)),
            "it threw something else" to ({ Case(handler = { reset() }) } to story(ToolCallOutcome.Unknown)),
            "a middleware's time limit cut it off" to
                ({ Case(handler = { delay(1.hours).toString() }, around = { _, handler -> withTimeout(50.milliseconds) { handler() } }) } to unknown),
            "a middleware left it running and answered" to ({ leftRunning("book") } to story(ToolCallOutcome.Unknown)),
            "a middleware rewrote its result" to
                ({ Case(around = { _, handler -> handler().withText("booked, ask at the desk") }) } to completed),
            "a middleware threw after it returned" to (
                { Case(around = { _, handler -> handler(); error("the audit log is full") }) } to
                    story(ToolCallOutcome.Completed, isError = true, runGoesOn = false)
                ),
            "a middleware threw before it ran" to
                ({ Case(around = { _, _ -> error("the audit log is full") }) } to story(ToolCallOutcome.Failed, step = "none", runGoesOn = false)),
            "a middleware refused it before it ran" to
                ({ Case(around = { _, _ -> throw LimitExceededException("too many calls") }) } to story(ToolCallOutcome.Rejected, step = "none", runGoesOn = false)),
            "a middleware answered it" to
                ({ Case(around = answered) } to completed.copy(record = listOf("Completed without its handler"), step = "none")),
            "another worker had moved the run on when it was proposed" to ({ Case(store = { proposedEvent = { conflict() } }) } to nothing),
            "another worker had moved the run on when it was to start" to ({ Case(store = { startStep = { conflict() } }) } to nothing),
            "the store took its start and lost the answer" to ({ Case(store = { startStep = { start -> start(); reset() } }) } to unknown),
            "the store lost its start" to ({ Case(store = { startStep = { reset() } }) } to unknown.copy(step = "none", uncertain = 0)),
            "the run's record did not take its end" to (
                { Case(store = { endEvent = { reset() } }) } to
                    story(ToolCallOutcome.Completed, isError = true, runGoesOn = false).copy(record = emptyList())
                ),
            "the run's time limit cut it off" to ({ Case(handler = { awaitCancellation() }, limit = 5.minutes) } to unknown),
            "the run's time limit ended before it ran" to (
                { Case(around = { _, handler -> delay(10.minutes); handler() }, limit = 5.minutes) } to
                    story(ToolCallOutcome.Cancelled, step = "none", runGoesOn = false)
                ),
            "a middleware answered it while its start was stored" to
                ({ leftStarting() } to completed.copy(record = listOf("Completed without its handler"), step = "failed")),
        )
        for (person in Person.entries) {
            assertCells(cells.mapKeys { "$person: ${it.key}" }, person)
        }
    }

    @Test
    fun `everyone tells the same of a read, once`() {
        fun read(outcome: ToolCallOutcome, isError: Boolean = outcome != ToolCallOutcome.Completed, runGoesOn: Boolean = true) =
            story(outcome, step = "none", isError = isError, runGoesOn = runGoesOn).copy(uncertain = 0)
        assertCells(
            mapOf(
                "it returned" to ({ Case("look") } to read(ToolCallOutcome.Completed)),
                "it failed" to ({ Case("look", handler = { reset() }) } to read(ToolCallOutcome.Failed)),
                "its handler refused it" to ({ Case("look", handler = { throw ToolDeniedException("look", "Not yours.") }) } to read(ToolCallOutcome.Rejected)),
                "a middleware left it running and answered" to ({ leftRunning("look") } to read(ToolCallOutcome.Completed)),
                "the run's time limit cut it off" to
                    ({ Case("look", handler = { awaitCancellation() }, limit = 5.minutes) } to read(ToolCallOutcome.Cancelled, runGoesOn = false)),
                "a middleware answered it" to
                    ({ Case("look", around = answered) } to read(ToolCallOutcome.Completed).copy(record = listOf("Completed without its handler"))),
            ),
        )
    }

    @Test
    fun `everyone who is told of a call the gate refused tells the same, once`() {
        assertCells(
            mapOf(
                "the gate refused it" to (
                    { Case(allow = { ToolDecision.Deny("Not in your city.") }) } to
                        story(ToolCallOutcome.Rejected, step = "none", reachedMiddleware = false)
                    ),
            ),
        )
    }

    @Test
    fun `the stream, a listener and the model are told the same of a call no store keeps, once`() {
        fun unstored(told: Told) = told.copy(record = emptyList(), step = "none", uncertain = 0)
        assertCells(
            mapOf(
                "it returned" to ({ Case() } to unstored(story(ToolCallOutcome.Completed))),
                "it failed with nothing done" to ({ Case(handler = { throw ToolException("book", "The hotel is full.") }) } to unstored(story(ToolCallOutcome.Failed))),
                "its handler refused it" to ({ Case(handler = { throw ToolDeniedException("book", "Not in your city.") }) } to unstored(story(ToolCallOutcome.Rejected))),
                "it threw something else" to ({ Case(handler = { reset() }) } to unstored(story(ToolCallOutcome.Unknown))),
                "a middleware left it running and answered" to ({ leftRunning("book") } to unstored(story(ToolCallOutcome.Unknown))),
                "a middleware answered it" to ({ Case(around = answered) } to unstored(story(ToolCallOutcome.Completed))),
                "a middleware threw after it returned" to (
                    { Case(around = { _, handler -> handler(); error("the audit log is full") }) } to
                        unstored(story(ToolCallOutcome.Completed, isError = true, runGoesOn = false))
                    ),
                "the gate refused it" to (
                    { Case(allow = { ToolDecision.Deny("Not in your city.") }) } to
                        unstored(story(ToolCallOutcome.Rejected, reachedMiddleware = false))
                    ),
            ),
        ) { case -> watched(case, Person.NotAsked).also { it.stream() } }
    }

    @Test
    fun `everyone but the collector that left tells the same of a write its cancellation cut off`() = runTest {
        for (person in Person.entries) {
            val fresh = SettlementProductTest()
            val entered = CompletableDeferred<Unit>()
            val case = Case(handler = { entered.complete(Unit); awaitCancellation() })
            val watched = fresh.watched(case, person)
            val waiting = if (person == Person.NotAsked) null else assertIs<Turn.AwaitingApproval>(watched.start()).approvals.single()
            val collector = launch {
                if (waiting == null) watched.start() else watched.resume(approval(waiting.approvalId, person))
            }
            entered.await()
            collector.cancelAndJoin()

            assertEquals(story(ToolCallOutcome.Unknown, runGoesOn = false).copy(events = emptyList()), watched.told(), "$person")
        }
    }

    @Test
    fun `a write no person was asked about is told once although the turn stops before it saves the result`() = runTest {
        assertEquals(story(ToolCallOutcome.Completed), resumedUnsaved(Person.NotAsked).told())
    }

    @Test
    fun `a call that waits for a person has not ended for anyone`() = runTest {
        val watched = watched(Case(), Person.Approves)

        assertIs<Turn.AwaitingApproval>(watched.start())

        assertEquals(nothing, watched.told())
    }

    @Test
    fun `everyone tells the same of a call a person turned down or answered too late, once`() = runTest {
        for (late in listOf(false, true)) {
            val fresh = SettlementProductTest()
            val watched = fresh.watched(Case(handler = { error("The handler ran.") }), Person.Approves)
            val waiting = assertIs<Turn.AwaitingApproval>(watched.start())
            if (late) {
                fresh.clock.now += JavaDuration.ofHours(1)
                watched.resume()
            } else {
                watched.resume(ApprovalDecision.reject(waiting.approvals.single().approvalId, by = "bob", message = "Too expensive."))
            }
            assertEquals(story(ToolCallOutcome.Rejected, reachedMiddleware = false), watched.told(), "late: $late")
        }
    }

    @Test
    fun `everyone tells the same of a call that ended before its turn paused, once, and the turn keeps it so`() {
        fun kept(told: Told) = told.copy(paused = told.record.single())
        val substituted = listOf("Completed without its handler")
        assertCells(
            mapOf(
                "a write returned" to ({ Case() } to kept(story(ToolCallOutcome.Completed))),
                "a write failed with nothing done" to
                    ({ Case(handler = { throw ToolException("book", "The hotel is full.") }) } to kept(story(ToolCallOutcome.Failed))),
                "a write's handler refused it" to
                    ({ Case(handler = { throw ToolDeniedException("book", "Not in your city.") }) } to kept(story(ToolCallOutcome.Rejected))),
                "a middleware rewrote a write's result" to
                    ({ Case(around = { _, handler -> handler().withText("booked, ask at the desk") }) } to kept(story(ToolCallOutcome.Completed))),
                "a middleware answered a write" to
                    ({ Case(around = answered) } to kept(story(ToolCallOutcome.Completed, step = "none").copy(record = substituted))),
                "the gate refused a write" to (
                    { Case(allow = { ToolDecision.Deny("Not in your city.") }) } to
                        kept(story(ToolCallOutcome.Rejected, step = "none", reachedMiddleware = false))
                    ),
                "a read returned" to ({ Case("look") } to kept(story(ToolCallOutcome.Completed, step = "none"))),
                "a read failed" to ({ Case("look", handler = { reset() }) } to kept(story(ToolCallOutcome.Failed, step = "none"))),
                "a middleware answered a read" to
                    ({ Case("look", around = answered) } to kept(story(ToolCallOutcome.Completed, step = "none").copy(record = substituted))),
            ),
        ) { case -> endedBeforeAPause(case) }
    }

    @Test
    fun `everyone tells the same of a call to a child agent, once`() {
        val rejects: () -> Unit = { throw ProviderException(400, "bad request") }
        val nothingDone: suspend () -> String = { throw ToolException("book", "The hotel is full.") }
        assertCells(
            mapOf(
                "it returned" to ({ Case() } to child(ToolCallOutcome.Completed)),
                "a middleware answered it" to
                    ({ Case(around = answered) } to child(ToolCallOutcome.Completed).copy(record = listOf("Completed without its handler"))),
                "the gate refused it" to
                    ({ Case(allow = { ToolDecision.Deny("Not in your city.") }) } to child(ToolCallOutcome.Rejected).copy(heard = emptyList())),
                "a middleware threw after it returned" to (
                    { Case(around = { _, handler -> handler(); error("the audit log is full") }) } to
                        story(ToolCallOutcome.Completed, step = "none", isError = true, runGoesOn = false)
                    ),
            ),
        ) { case -> delegating(case).also { it.start() } }
        assertCells(
            mapOf(
                "it failed with nothing written" to ({ Case(handler = nothingDone) } to child(ToolCallOutcome.Failed)),
                "it failed after its write landed" to ({ Case() } to child(ToolCallOutcome.Unknown)),
            ),
        ) { case -> delegating(case, thenChild = rejects).also { it.start() } }
    }

    @Test
    fun `everyone tells the same of a call to a child agent that waited for a person, once`() {
        assertCells(
            mapOf(
                "it returned" to ({ Case() } to child(ToolCallOutcome.Completed)),
                "a middleware answered it" to
                    ({ Case(around = answered) } to child(ToolCallOutcome.Completed).copy(record = listOf("Completed without its handler"))),
                "the gate refused it" to
                    ({ Case(allow = { ToolDecision.Deny("Not in your city.") }) } to child(ToolCallOutcome.Rejected).copy(heard = emptyList())),
            ),
        ) { case -> paused(case) }
    }

    @Test
    fun `everyone tells the same of a write whose step the store did not close`() {
        val unknown = story(ToolCallOutcome.Unknown, runGoesOn = false)
        for (person in Person.entries) {
            assertCells(
                mapOf(
                    "$person: the store lost the end of its step" to ({ Case(store = { endStep = { reset() } }) } to unknown),
                    "$person: the run's time limit ended first" to
                        ({ Case(limit = 5.minutes, store = { endStep = { end -> delay(10.minutes); end() } }) } to unknown),
                ),
                person,
            )
        }
    }

    @Test
    fun `the stream shows a write as the listener heard it although the run's time limit ended while it was told`() {
        assertCells(
            mapOf(
                "it returned" to
                    ({ Case(limit = 5.minutes, heard = { delay(10.minutes) }) } to story(ToolCallOutcome.Completed, runGoesOn = false)),
            ),
        )
    }

    @Test
    fun `the stream shows a call to an unknown tool or with damaged arguments with the text the model reads`() {
        val refused = story(ToolCallOutcome.Rejected, step = "none", reachedMiddleware = false)
        assertCells(
            mapOf(
                "it names no tool" to ({ Case("cancel") } to refused),
                "its arguments are damaged" to ({ Case(argumentsError = "no JSON object") } to refused),
            ),
        )
    }

    @Test
    fun `the run's record holds a call whose reply was cut off`() = runTest {
        val told = ended(Case(finishReason = FinishReason.Length)).told()

        assertEquals(told.events, told.record)
        assertEquals(listOf("Rejected"), told.record)
    }

    @Test
    fun `nobody tells of an approved write whose run's status is refused before its start`() {
        val refused: FaultyStore.() -> Unit = { saveRun = { _, _, _ -> conflict() } }
        for (person in listOf(Person.Approves, Person.Edits)) {
            assertCells(
                mapOf("$person" to ({ Case(handler = { error("The handler ran.") }, store = refused) } to nothing)),
                person,
            )
        }
    }

    @Test
    fun `everyone tells the same of a write whose start arrives after the run's own time limit`() {
        val late: FaultyStore.() -> Unit = {
            startStep = { start ->
                withContext(NonCancellable) {
                    delay(10.minutes)
                    start()
                }
            }
        }
        val cut: FaultyStore.() -> Unit = {
            startStep = { start ->
                delay(10.minutes)
                start()
            }
        }
        val after: FaultyStore.() -> Unit = { startStep = { start -> start().also { delay(10.minutes) } } }
        for (person in Person.entries) {
            assertCells(
                mapOf(
                    "$person late" to ({ Case(limit = 5.minutes, store = late) } to story(ToolCallOutcome.Unknown, runGoesOn = false)),
                    "$person cut" to
                        ({ Case(limit = 5.minutes, store = cut) } to story(ToolCallOutcome.Unknown, step = "none", runGoesOn = false).copy(uncertain = 0)),
                    "$person after" to ({ Case(limit = 5.minutes, store = after) } to story(ToolCallOutcome.Unknown, runGoesOn = false)),
                    "$person beside its middleware" to
                        ({ leftStarting(limit = 5.minutes) } to story(ToolCallOutcome.Cancelled, step = "failed", runGoesOn = false)),
                ),
                person,
            )
        }
    }

    @Test
    fun `a call whose first event the run's record does not take is streamed to its end`() = runTest {
        for (tool in listOf("look", "book")) {
            val test = SettlementProductTest()
            val watched = test.ended(Case(tool, handler = { error("The handler ran.") }, store = { proposedEvent = { reset() } }))
            assertEquals(listOf(ToolCallOutcome.Failed), watched.finished().map { it.outcome }, tool)
            assertEquals(1, watched.events.filterIsInstance<AgentEvent.ToolStarted>().size, tool)
        }
    }

    @Test
    fun `a worker whose run another one moved on tells nobody how its call ended, and the other tells it once`() = runTest {
        for (person in Person.entries) {
            for (reason in listOf(ExecutionConflictReason.StaleVersion, ExecutionConflictReason.RunFinished)) {
                val test = SettlementProductTest()
                try {
                    test.overtaken(person, reason)
                } finally {
                    test.stop()
                }
            }
        }
    }

    @Test
    fun `a worker that asks for an approval of a run another one moved on tells nobody how its call ended`() = runTest {
        val watched = watched(Case(handler = { error("The handler ran.") }), Person.Approves)
        watched.store.requestApproval = { conflict() }

        assertEquals(ExecutionConflictReason.StaleVersion, assertIs<ExecutionConflictException>(watched.start()).reason)
        assertEquals(nothing, watched.told())
    }

    @Test
    fun `a worker cancelled while it learns that another one moved its run on ends cancelled and tells nobody how its call ended`() {
        val asked = mapOf<String, FaultyStore.(Job) -> Unit>(
            "its start" to { job -> startStep = { job.cancel(); conflict() } },
            "its first event" to { job -> proposedEvent = { job.cancel(); conflict() } },
        )
        for ((what, refuses) in asked) for (person in Person.entries) runTest {
            val name = "$what, $person"
            val test = SettlementProductTest()
            val watched = test.watched(Case(handler = { error("The handler ran.") }), person)
            val approve = if (person == Person.NotAsked) null else test.approval(assertIs<Turn.AwaitingApproval>(watched.start()).approvals.single().approvalId, person)
            watched.heard.runs.clear()

            var end: Throwable? = null
            launch {
                watched.store.refuses(currentCoroutineContext().job)
                end = runCatching {
                    if (approve == null) watched.agent.start("go", watched.runId, owner = owner) else watched.agent.resume(watched.runId, owner, approve)
                }.exceptionOrNull()
            }.join()

            assertIs<CancellationException>(end, name)
            assertEquals(nothing, watched.told(), name)
            assertEquals(listOf<RunEnd>(RunEnd.Cancelled), watched.heard.runs.map { it.end }, name)
            test.stop()
        }
    }

    /**
     * Two workers with one run: a middleware holds the call of the first until the other called its handler, or finished
     * the turn, as [reason] says the first then finds the run.
     */
    private suspend fun overtaken(person: Person, reason: ExecutionConflictReason) {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val other = watched(Case(handler = { entered.complete(Unit); release.await(); "the room is booked" }), person)
        var otherEnd: Any? = null
        val slow = watched(
            Case(handler = { error("The handler ran twice.") }, around = { _, handler ->
                val taken = elsewhere.async { other.resume() }
                entered.await()
                if (reason == ExecutionConflictReason.RunFinished) {
                    release.complete(Unit)
                    taken.await()
                }
                try {
                    handler()
                } finally {
                    release.complete(Unit)
                    otherEnd = taken.await()
                }
            }),
            person,
            leased = false,
        )
        val started = slow.start()
        val slowEnd = if (person == Person.NotAsked) started else slow.resume(approval(assertIs<Turn.AwaitingApproval>(started).approvals.single().approvalId, person))

        assertEquals(reason, assertIs<ExecutionConflictException>(slowEnd, "$person $reason").reason)
        assertIs<Turn.Completed>(otherEnd, "$person $reason")
        assertEquals(1, slow.events.filterIsInstance<AgentEvent.ToolStarted>().size, "$person $reason")
        assertEquals(emptyList(), slow.finished().map { it.outcome }, "$person $reason")
        assertEquals(emptyList(), slow.heard.calls.map { it.outcome }, "$person $reason")
        assertEquals(story(ToolCallOutcome.Completed), other.told(), "$person $reason")
    }

    @Test
    fun `everyone tells the same of an approval that expired while a middleware held the call`() = runTest {
        // It expires within the worker's lease: a worker that stood still for longer loses the run instead.
        val case = Case(store = { clock.now += JavaDuration.ofMinutes(30).minusSeconds(10) }, around = { _, handler ->
            clock.now += JavaDuration.ofSeconds(10)
            handler()
        })
        assertEquals(story(ToolCallOutcome.Rejected), ended(case, Person.Approves).told())
    }

    @Test
    fun `a refused call whose rejection hook throws is told as refused`() {
        assertCells(
            mapOf(
                "the hook threw" to (
                    { Case(allow = { ToolDecision.Deny("Not in your city.") }, onRejected = { error("the audit log is full") }) } to
                        story(ToolCallOutcome.Rejected, step = "none", reachedMiddleware = false, runGoesOn = false)
                    ),
            ),
        )
    }

    @Test
    fun `a listener is told of a read whose end the store did not take what the stream says`() {
        assertCells(
            mapOf(
                "the run's record did not take its end" to (
                    { Case("look", store = { endEvent = { reset() } }) } to
                        story(ToolCallOutcome.Failed, step = "none", runGoesOn = false).copy(record = emptyList())
                    ),
            ),
        )
    }

    @Test
    fun `a listener is told of a read that returned and was then refused by a middleware what the stream says`() {
        assertCells(
            mapOf(
                "a middleware refused it after it returned" to (
                    { Case("look", around = { _, handler -> handler(); throw LimitExceededException("too many calls") }) } to
                        story(ToolCallOutcome.Failed, step = "none", runGoesOn = false)
                    ),
            ),
        )
    }

    @Test
    fun `an approved write that ended is told once although the turn stops before it saves the result`() = runTest {
        for (person in listOf(Person.Approves, Person.Edits)) {
            assertEquals(story(ToolCallOutcome.Completed), SettlementProductTest().resumedUnsaved(person).told(), "$person")
        }
    }

    @Test
    fun `a call a person denied is told once although another call of the reply still waits or the turn stops`() = runTest {
        for (stops in listOf(false, true)) {
            val test = SettlementProductTest()
            val watched = test.watched(Case(handler = { "booked" }), Person.Approves, calls = 2)
            val (first, second) = assertIs<Turn.AwaitingApproval>(watched.start()).approvals
            val deny = ApprovalDecision.reject(first.approvalId, by = "bob", message = "too small")
            if (stops) {
                watched.store.saveRun = { _, status, save -> if (status == RunStatus.Waiting) reset() else save() }
                assertIs<IOException>(watched.resume(deny))
                watched.store.saveRun = { _, _, save -> save() }
                assertIs<Turn.AwaitingApproval>(watched.resume())
            } else {
                assertIs<Turn.AwaitingApproval>(watched.resume(deny))
            }
            assertEquals(if (stops) emptyList() else listOf(ToolCallOutcome.Rejected), watched.finished().map { it.outcome }, "stops: $stops")

            assertIs<Turn.Completed>(watched.resume(approval(second.approvalId, Person.Approves)))

            val told = listOf(ToolCallOutcome.Rejected, ToolCallOutcome.Completed)
            assertEquals(if (stops) told.drop(1) else told, watched.finished().map { it.outcome }, "stops: $stops")
            assertEquals(listOf(ToolCallOutcome.Completed), watched.heard.calls.map { it.outcome }, "stops: $stops")
        }
    }

    @Test
    fun `a write a middleware answered is not named among the calls that ran`() = runTest {
        for (stored in listOf(false, true)) {
            val agent = createAgent {
                model = FakeModel { calls(ToolCall("call-1", "book", room("r-7")), ToolCall("call-2", "look", room("r-7")), ToolCall("call-3", "look", room("r-8"))) }
                maxSteps = 2
                if (stored) executionStore = kept
                tools {
                    writeTool<Room>("book", "Books a room.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { room, _ -> "book:${room.id}" }) { _, _, _ ->
                        error("The handler ran.")
                    }
                    readTool<Room>("look", "Looks at a room.") { "seen" }
                }
                middleware {
                    wrapToolCall { request, handler ->
                        if (request.call.id == "call-3") handler(request) else ToolResult(request.call.id, "answered from a cache")
                    }
                }
            }
            val stopped = runCatching { if (stored) agent.start("go", "r1", owner = owner) else agent.invoke("go", Unit) }.exceptionOrNull()
            assertEquals(listOf("look"), assertIs<MaxStepsExceededException>(stopped).completedToolCalls, "stored: $stored")
        }
    }

    @Test
    fun `a read a middleware answered is not named among the calls that ran after its turn paused`() = runTest {
        val agent = createAgent {
            model = FakeModel { calls(ToolCall("call-1", "look", room("r-7")), ToolCall("call-2", "book", room("r-7"))) }
            maxSteps = 2
            executionStore = kept
            tools {
                book(Case(), Person.Approves)
                readTool<Room>("look", "Looks at a room.") { error("The handler ran.") }
            }
            middleware {
                wrapToolCall { request, handler ->
                    if (request.call.name == "book") handler(request) else ToolResult(request.call.id, "answered from a cache")
                }
            }
        }
        val waiting = assertIs<Turn.AwaitingApproval>(agent.start("go", "r1", owner = owner)).approvals.single()
        val stopped = runCatching { agent.resume("r1", owner, approval(waiting.approvalId, Person.Approves)) }.exceptionOrNull()
        assertEquals(listOf("book"), assertIs<MaxStepsExceededException>(stopped).completedToolCalls)
    }

    @Test
    fun `a read after approval whose end the store does not take is told as it is stored`() = runTest {
        val watched = watched(Case("look"), Person.NotAsked)
        val until = clock.now.plusSeconds(3600)
        suspend fun look() = watched.agent.runScope(watched.store, "r1") {
            callAfterApproval("look", 1, "look", room("r-7"), "alice", "acme", "rooms@1", until)
        }
        val waiting = assertIs<ApprovalCall.Waiting>(look()).approval
        kept.decideApproval("r1", waiting.approvalId, approved = true, decidedBy = "bob")
        watched.store.endStep = { reset() }

        assertIs<IOException>(runCatching { look() }.exceptionOrNull())

        assertIs<StepRecord.Started>(kept.loadRun("r1")!!.stepRecord(StepKey("look", 1)))
        assertEquals(listOf(ToolCallOutcome.Unknown), watched.heard.calls.map { it.outcome })
    }

    @Test
    fun `a call after approval whose run's status is refused before its start runs nothing and is told by nobody`() = runTest {
        for (tool in listOf("look", "book")) {
            val watched = watched(Case(tool, handler = { error("The handler ran.") }), Person.NotAsked)
            val until = clock.now.plusSeconds(3600)
            suspend fun call() = watched.agent.runScope(watched.store, tool) {
                callAfterApproval("call", 1, tool, room("r-7"), "alice", "acme", "rooms@1", until)
            }
            val waiting = assertIs<ApprovalCall.Waiting>(call()).approval
            kept.decideApproval(tool, waiting.approvalId, approved = true, decidedBy = "bob")
            watched.store.saveRun = { _, _, _ -> conflict() }

            assertIs<ExecutionConflictException>(runCatching { call() }.exceptionOrNull(), tool)

            assertNull(kept.loadRun(tool)!!.stepRecord(StepKey("call", 1)), tool)
            assertEquals(emptyList(), watched.heard.calls.map { it.outcome }, tool)
        }
    }

    @Test
    fun `a call to a child agent that returned is told once although the turn stops before it saves the result`() = runTest {
        val watched = delegating(Case())
        var returned = false
        watched.store.saveRun = { runId, status, save ->
            if (returned && runId == "r1") reset()
            save().also { if (runId != "r1" && status == RunStatus.Finished) returned = true }
        }
        assertIs<IOException>(watched.start())
        watched.store.saveRun = { _, _, save -> save() }

        assertIs<Turn.Completed>(watched.resume())

        assertEquals(child(ToolCallOutcome.Completed), watched.told())
    }

    @Test
    fun `a call to a child agent that stopped is told once, when the resumed child ends it`() = runTest {
        var stops = true
        val watched = delegating(Case()) { if (stops) throw ProviderException(401, "credentials refused") }
        assertIs<ProviderException>(watched.start())
        stops = false

        assertIs<Turn.Completed>(watched.resume())

        assertEquals(child(ToolCallOutcome.Completed), watched.told())
    }

    @Test
    fun `everyone tells the same of a call whose child stopped after it wrote, and that a middleware then answered`() = runTest {
        var around: suspend (ToolCallRequest, suspend () -> ToolResult) -> ToolResult = { _, handler -> handler() }
        val watched = delegating(Case(around = { request, handler -> around(request, handler) })) { throw ProviderException(401, "credentials refused") }
        assertIs<ProviderException>(watched.start())
        assertEquals(nothing, watched.told())
        around = answered

        assertIs<Turn.Completed>(watched.resume())

        assertEquals(child(ToolCallOutcome.Unknown), watched.told())
    }

    @Test
    fun `a call to a child agent keeps its end when the run's record does not take it, and is told once`() = runTest {
        val watched = delegating(Case())
        var returned = false
        watched.store.saveRun = { runId, status, save -> save().also { if (runId != "r1" && status == RunStatus.Finished) returned = true } }
        watched.store.endEvent = { append -> if (returned) reset() else append() }
        assertIs<IOException>(watched.start())
        val unrecorded = watched.told()
        assertEquals(listOf("Completed, as an error"), unrecorded.events)
        assertEquals(unrecorded.events to emptyList(), unrecorded.heard to unrecorded.record)
        watched.store.endEvent = { append -> append() }

        assertIs<Turn.Completed>(watched.resume())

        val told = watched.told()
        assertEquals(unrecorded.events to unrecorded.heard, told.events to told.heard)
        assertEquals(listOf("Completed"), told.record)
    }

    @Test
    fun `the run's record says that a middleware answered a call whose child waited for a person`() = runTest {
        assertEquals(listOf("Completed without its handler"), paused(Case(around = answered)).told().record)
    }

    @Test
    fun `a call to a child agent that threw is told once although its turn could not be finished`() = runTest {
        var around: suspend (ToolCallRequest, suspend () -> ToolResult) -> ToolResult = { _, handler -> handler() }
        val watched = delegating(Case(around = { request, handler -> around(request, handler) }), Person.Approves)
        assertIs<Turn.AwaitingApproval>(watched.start())
        around = { _, _ -> throw LimitExceededException("one task a day") }
        watched.store.saveRun = { runId, status, save -> if (runId == "r1" && status == RunStatus.Finished) reset() else save() }
        assertIs<LimitExceededException>(watched.resume())
        watched.store.saveRun = { _, _, save -> save() }

        assertIs<Turn.Completed>(watched.resume())

        val told = watched.told()
        assertEquals(listOf(listOf("Rejected"), listOf("Rejected"), listOf("Rejected")), listOf(told.events, told.heard, told.record))
    }

    /**
     * One process of a turn whose first reply makes all of [calls], and what it said of them. What it says once its
     * [store] stopped is left out: a process that is gone says nothing.
     */
    private inner class Several(
        val store: ExecutionStore?,
        vararg calls: FakeStep,
        person: Person = Person.NotAsked,
        handler: suspend (room: String) -> String,
    ) {
        val finished = mutableListOf<AgentEvent.ToolFinished>()
        val heard = mutableListOf<ToolCallRecord>()
        val model = FakeModel.byRound(FakeStep.toolCalls(*calls), FakeStep.reply("done"))
        val agent: SimpleAgent = createAgent {
            model = this@Several.model
            maxRetries = 0
            executionStore = store
            tools {
                val allow: (Room) -> ToolDecision = { if (it.id == "closed") ToolDecision.Deny("The hotel is closed.") else ToolDecision.Allow }
                if (person == Person.NotAsked) {
                    writeTool<Room>("book", "Books a room.", allow = { room, _ -> allow(room) }, idempotencyKey = { room, _ -> room.id }) { room, _, _ ->
                        handler(room.id)
                    }
                } else {
                    writeTool<Room>(
                        "book", "Books a room.", allow = { room, _ -> allow(room) }, idempotencyKey = { room, _ -> room.id },
                        approval = requireApproval({ _, _ -> "alice" }, { _, _ -> "acme" }, { _, _ -> "rooms@1" }, { _, by -> by == "bob" }, 30.minutes),
                    ) { room, _, _ -> handler(room.id) }
                }
                readTool<Room>("look", "Looks at a room.") { handler(it.id) }
            }
            middleware {
                use(
                    listenerMiddleware(
                        object : AgentListener<Unit> {
                            override suspend fun onToolCall(call: ToolCallRecord, context: Unit) {
                                if (alive()) heard += call
                            }
                        },
                    ),
                )
            }
        }

        private fun alive() = (store as? StoppingStore)?.stopped != true

        private fun note(event: AgentEvent) {
            if (alive() && event is AgentEvent.ToolFinished) finished += event
        }

        suspend fun stream() = agent.stream("go", Unit).collect(::note)

        suspend fun segment(items: Flow<TurnEvent>): Turn {
            var turn: Turn? = null
            items.collect { if (it is TurnEvent.Progress) note(it.event) else turn = it as Turn }
            return turn!!
        }

        suspend fun start(): Turn = segment(agent.streamTurn("go", "r1", owner = owner))

        /** Goes on with the turn to its end: approves what waits, and settles a write left started as [find] says. */
        suspend fun goOn(find: (room: String) -> String?): Turn {
            var turn: Turn? = null
            while (turn !is Turn.Completed) {
                turn = try {
                    val waiting = (turn as? Turn.AwaitingApproval)?.approvals.orEmpty().map { approval(it.approvalId, Person.Approves) }
                    if (store!!.loadRun("r1") == null) start() else segment(agent.streamResume("r1", owner, *waiting.toTypedArray()))
                } catch (e: ExecutionConflictException) {
                    val step = e.step.takeIf { e.reason == ExecutionConflictReason.StepOutcomeUnknown } ?: throw e
                    val done = find("r-${step.id.last()}")
                    if (done != null) store!!.reconcileCompleted("r1", step, done) else store!!.reconcileFailed("r1", step, "not booked")
                    null
                }
            }
            return turn
        }

        fun told(call: Int): List<ToolCallOutcome> = finished.filter { it.id == "call_$call" }.map { it.outcome }

        fun heard(call: Int): List<ToolCallOutcome> = heard.filter { it.toolCallId == "call_$call" }.map { it.outcome }
    }

    private fun look(id: String): FakeStep = FakeStep.toolCall("look", room(id))

    private fun book(id: String): FakeStep = FakeStep.toolCall("book", room(id))

    @Test
    fun `everyone tells the same of each of several calls in one reply`() = runTest {
        for (stored in listOf(false, true)) {
            val several = Several(
                kept.takeIf { stored }, look("free"), look("full"), book("free"), book("full"), book("refused"), book("lost"), book("closed"),
            ) { room ->
                when (room) {
                    "full" -> throw ToolException("book", "The hotel is full.")
                    "refused" -> throw ToolDeniedException("book", "Not in your city.")
                    "lost" -> reset()
                    else -> room
                }
            }
            val outcomes = listOf(
                ToolCallOutcome.Completed, ToolCallOutcome.Failed, ToolCallOutcome.Completed, ToolCallOutcome.Failed,
                ToolCallOutcome.Rejected, ToolCallOutcome.Unknown, ToolCallOutcome.Rejected,
            )

            if (stored) {
                val open = assertIs<ExecutionConflictException>(runCatching { several.start() }.exceptionOrNull())
                assertEquals(ExecutionConflictReason.StepOutcomeUnknown, open.reason)
            } else {
                several.stream()
            }

            assertEquals(outcomes.map(::listOf), List(7) { several.told(it + 1) }, "stream, stored: $stored")
            assertEquals(outcomes.map(::listOf).dropLast(1) + listOf(emptyList()), List(7) { several.heard(it + 1) }, "listener, stored: $stored")
            assertEquals(
                several.finished.associate { it.id to (it.result to it.isError) },
                several.model.requests.last().messages.filterIsInstance<Message.ToolOutput>().associate { it.toolCallId to (it.text to it.isError) },
                "model, stored: $stored",
            )
        }
        val moves = kept.runRecord("r1").getValue("events").jsonArray.mapNotNull { it.jsonObject["outcome"]?.jsonPrimitive?.content }
        assertEquals(listOf("Completed", "Failed", "Completed", "Failed", "Rejected", "Unknown", "Rejected"), moves)
        val steps = List(7) { kept.loadRun("r1")!!.stepRecord(StepKey("tool-call:0:$it", 0)) }
        assertEquals(
            listOf("none", "none", "Completed", "Failed", "Failed", "Started", "none"), steps.map { it?.let { step -> step::class.simpleName } ?: "none" },
        )
    }

    @Test
    fun `a call whose end the store refuses changes nothing that is told of the calls before it`() = runTest {
        val store = StoppingStore(kept)
        store.refuse(StorePoint.StepEnd, nth = 2)
        val several = Several(store, book("r-0"), book("r-1"), book("r-2")) { it }

        assertIs<ExecutionConflictException>(runCatching { several.start() }.exceptionOrNull())

        store.assertEveryFaultFired()
        val told = listOf(listOf(ToolCallOutcome.Completed), listOf(ToolCallOutcome.Unknown), emptyList())
        assertEquals(told, List(3) { several.told(it + 1) })
        assertEquals(told, List(3) { several.heard(it + 1) })
    }

    @Test
    fun `wherever the process stops, a write is told as the store has it and not again after a restart`() = runTest {
        for (person in listOf(Person.NotAsked, Person.Approves)) {
            var before: Several? = null
            var after: Several? = null
            fun CrashTest.Process.several() = Several(store, look("r-0"), book("r-1"), book("r-2"), person = person) { if (it == "r-0") it else system.act(it) }
            var untold = 0
            CrashTest.atEveryPoint(
                createStore = { InMemoryExecutionStore(clock = it) },
                run = { several().also { before = it }.goOn(system::find) },
                restart = { several().also { after = it }.goOn(system::find) },
            ) { crash ->
                crash.system.assertNoDuplicateEffects()
                for (call in 2..3) {
                    val step = crash.storedBeforeRestart?.stepRecord(StepKey("tool-call:0:${call - 1}", 0))
                    val heard = before!!.heard(call)
                    val told = before!!.told(call)
                    // A stream hands events over from a buffer, whose last ones a process takes with it when it stops.
                    if (told.isNotEmpty() || crash.point.kind == CrashTest.Kind.Refuse) assertEquals(heard, told, "$person, call $call")
                    val stored = when (step) {
                        null -> ToolCallOutcome.Failed
                        is StepRecord.Started -> ToolCallOutcome.Unknown
                        is StepRecord.Completed -> ToolCallOutcome.Completed
                        is StepRecord.Failed -> ToolCallOutcome.Failed
                    }
                    assertTrue(heard.isEmpty() || heard == listOf(stored), "$person, call $call: told $heard, stored $stored")
                    if (heard.isEmpty() && step is StepRecord.Completed) untold++
                    val again = if (step == null) listOf(ToolCallOutcome.Completed) else emptyList()
                    assertEquals(again, after!!.told(call), "$person, after the restart, call $call")
                    assertEquals(again, after!!.heard(call), "$person, listener after the restart, call $call")
                }
            }
            assertEquals(2, untold, "$person: a stop right after each write's end was stored")
        }
    }
}
