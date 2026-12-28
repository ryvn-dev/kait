package dev.ryvn.kait.records

import dev.ryvn.kait.Agent
import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.ApprovalCall
import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.DurableStepFailedException
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelChunk
import dev.ryvn.kait.ModelPortRequest
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.ToolResult
import dev.ryvn.kait.ToolRetryPolicy
import dev.ryvn.kait.ToolSpec
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnEvent
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.childAgent
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.finishRun
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.core.retryMiddleware
import dev.ryvn.kait.core.toolCallLimitMiddleware
import dev.ryvn.kait.manifest
import dev.ryvn.kait.resume
import dev.ryvn.kait.runScope
import dev.ryvn.kait.start
import dev.ryvn.kait.streamResume
import dev.ryvn.kait.streamTurn
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.test.FaultyStore
import dev.ryvn.kait.test.ProcessStopped
import dev.ryvn.kait.test.StorePoint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test
import java.io.IOException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@Serializable
data class RecordedLookup(val city: String)

@Serializable
data class RecordedBooking(val hotel: String)

/**
 * What the runtime records in a [RunRecords] store while turns and run scopes run: model calls and their attempts,
 * tool calls and their moves, replays and substitutions, and how each run ended, with nothing private in any event.
 * Each store's test extends it with a store over new storage and another store over the same storage, as a restarted
 * process opens it.
 */
@OptIn(ExperimentalKaitApi::class)
abstract class RunRecordsRuntimeContract {
    /** A store over new, empty storage. */
    protected abstract fun runtimeStore(): RunRecords

    /** Another store over the storage of the last [runtimeStore], as a restarted process opens it. */
    protected abstract fun reopenedStore(): RunRecords

    /** Fills the record of [runId] with events until [room] more fit. */
    protected abstract suspend fun fillRecord(runId: String, room: Int)

    protected open fun disposeRuntime() {}

    @AfterEach
    fun disposeRuntimeStores() = disposeRuntime()

    private val owner = TurnOwner(principal = "sam", tenant = "acme")
    private val lookups = AtomicInteger()
    private val bookings = AtomicInteger()

    private fun events(record: JsonObject): List<JsonObject> = record["events"]!!.jsonArray.map { it.jsonObject }

    private fun kinds(record: JsonObject): List<String> = events(record).map { it["kind"]!!.jsonPrimitive.content }

    private fun summary(record: JsonObject): JsonObject = record["summary"]!!.jsonObject

    private fun text(event: JsonObject, field: String): String? = event[field]?.jsonPrimitive?.content

    private fun moves(record: JsonObject): List<String> =
        events(record).filter { text(it, "kind") == "tool.moved" }.map { "${text(it, "from")} ${text(it, "event")} ${text(it, "to")}" }

    private fun agent(
        store: RunRecords,
        model: ChatModel,
        lookupFails: Int = 0,
        lookupWait: kotlin.time.Duration = 1.milliseconds,
        holdBooking: CompletableDeferred<Unit>? = null,
        approve: Boolean = true,
        expiresIn: kotlin.time.Duration = 30.minutes,
        substitute: Boolean = false,
        names: Pair<String, String> = "find_hotel" to "book_hotel",
        errorText: String = "busy",
        ending: suspend () -> Unit = {},
    ): Agent<Unit> = createAgent<Unit> {
        this.model = model
        executionStore = store
        middleware {
            use(retryMiddleware(maxRetries = 1, initialBackoff = 1.milliseconds))
            if (substitute) wrapToolCall { request, handler -> if (request.name == names.second) ToolResult(request.call.id, "answered") else handler(request) }
        }
        tools {
            readTool<RecordedLookup>(
                names.first, "Finds a hotel.",
                retry = ToolRetryPolicy.Transient(maxAttempts = 2, initialBackoff = lookupWait),
            ) { lookup ->
                if (lookups.incrementAndGet() <= lookupFails) throw IllegalStateException(errorText)
                ending()
                "Grand in ${lookup.city}"
            }
            val book: suspend (RecordedBooking, Unit, String) -> String = { booking, _, _ ->
                bookings.incrementAndGet()
                holdBooking?.await()
                ending()
                "booked ${booking.hotel}"
            }
            if (approve) {
                writeTool<RecordedBooking>(
                    names.second, "Books the hotel.",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { booking, _ -> "book:${booking.hotel}" },
                    approval = requireApproval(
                        principal = { _, _ -> owner.principal },
                        tenant = { _, _ -> owner.tenant },
                        domainVersion = { _, _ -> "rates@1" },
                        approvers = { _, by -> by.startsWith("manager") },
                        expiresIn = expiresIn,
                    ),
                    handler = book,
                )
            } else {
                writeTool<RecordedBooking>(
                    names.second, "Books the hotel.",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { booking, _ -> "book:${booking.hotel}" },
                    handler = book,
                )
            }
        }
    }

    private fun lookup(city: String = "Oslo") = FakeStep.toolCall("find_hotel", buildJsonObject { put("city", city) })

    private fun book(hotel: String = "Grand") = FakeStep.toolCall("book_hotel", buildJsonObject { put("hotel", hotel) })

    private suspend fun approvedTurn(agent: Agent<Unit>, runId: String, message: String = "Book the Grand", by: String = "manager-ann"): Turn {
        val paused = agent.start(message, Unit, runId, owner = owner) as Turn.AwaitingApproval
        return agent.resume(runId, Unit, owner, ApprovalDecision.approve(paused.approvals.single().approvalId, by = by))
    }

    @Test
    fun `oneCall - a turn that pauses, is approved, retries a read and completes reads done with one approval`() = runBlocking {
        val store = runtimeStore()
        val agent = agent(store, FakeModel.ofSteps(lookup(), book(), FakeStep.reply("Booked.")), lookupFails = 1)

        val turn = approvedTurn(agent, "one-call")

        assertTrue(turn is Turn.Completed)
        assertEquals(1, bookings.get())
        val record = store.runRecord("one-call")
        val kinds = kinds(record)
        assertEquals(1, kinds.count { it == "approval.requested" }, kinds.toString())
        assertEquals(1, kinds.count { it == "approval.approved" }, kinds.toString())
        assertEquals(1, kinds.count { it == "approval.used" }, kinds.toString())
        val toolAttempts = events(record).filter { text(it, "kind") == "attempt.started" && text(it, "target") == "tool" }
        assertEquals(listOf("1", "2", "1"), toolAttempts.map { text(it, "attempt") }, "two attempts of the read, one of the write")
        assertEquals(toolAttempts[0]["call"], toolAttempts[1]["call"], "both read attempts belong to one logical call")
        assertAttemptsHaveIds(record, attempts = 6)
        assertEquals(1, kinds.count { it == "retry.scheduled" }, kinds.toString())
        assertEquals(3, kinds.count { it == "model.started" }, kinds.toString())
        assertEquals(events(record).size - 1L, record["through"]!!.jsonPrimitive.long)
        assertEquals("finished", text(summary(record), "status"))
        assertEquals("done", text(summary(record), "next"))
        assertEquals("run.finished", kinds.last())
    }

    @Test
    fun `a plain read call adds six events and a model call four`() = runBlocking {
        val store = runtimeStore()
        val agent = agent(store, FakeModel.ofSteps(lookup(), FakeStep.reply("Found.")))

        agent.start("Find a hotel", Unit, "writes", owner = owner)

        val record = store.runRecord("writes")
        val byCall = events(record).filter { it["call"] != null }.groupBy { it["call"] }.values.map { call -> call.map { text(it, "kind") } }
        val model = listOf("model.started", "attempt.started", "attempt.completed", "model.completed")
        val tool = listOf("tool.proposed", "tool.moved", "tool.moved", "attempt.started", "attempt.completed", "tool.moved")
        assertEquals(listOf(model, tool, model), byCall)
        assertEquals(
            listOf("Proposed GateAllowed Authorized", "Authorized HandlerCalled Executing", "Executing EndedCompleted Confirmed"),
            moves(record),
        )
        assertEquals(listOf("model.completed", "run.finished"), kinds(record).takeLast(2))
    }

    @Test
    fun `a model call retried after a provider failure records both attempts and the retry under one call`() = runBlocking {
        val store = runtimeStore()
        val model = FakeModel.ofSteps(FakeStep.error(ProviderException(503, "overloaded")), FakeStep.reply("Hello."))
        val agent = agent(store, model)

        agent.start("Hi", Unit, "model-retry", owner = owner)

        val record = store.runRecord("model-retry")
        val modelEvents = events(record).filter { text(it, "kind")!!.let { kind -> kind.startsWith("model.") || kind.startsWith("attempt.") || kind.startsWith("retry.") } }
        assertEquals(
            listOf("model.started", "attempt.started", "attempt.failed", "retry.scheduled", "attempt.started", "attempt.completed", "model.completed"),
            modelEvents.map { text(it, "kind") },
        )
        assertEquals(1, modelEvents.map { it["call"] }.toSet().size)
        assertEquals("KAIT-E301", text(modelEvents[2], "code"))
        assertEquals("503", text(modelEvents[2], "status"))
        assertEquals("policy", text(modelEvents[3], "source"))
        assertEquals(text(modelEvents[1], "attemptId"), text(modelEvents[3], "attemptId"), "the retry names the attempt that failed")
        assertAttemptsHaveIds(record, attempts = 2)
        assertEquals("done", text(summary(record), "next"))
    }

    @Test
    fun `privacy - runtime events hold no prompt, argument, tool name, user, id or error text`() = runBlocking {
        val store = runtimeStore()
        val canaries = mapOf(
            "prompt" to "prompt-canary-q7", "argument" to "argument-canary-w4", "lookupTool" to "lookup_canary_k3",
            "bookTool" to "book_canary_m8", "answer" to "answer-canary-z9", "error" to "error-canary-x1",
            "modelError" to "model-error-canary-y0", "run" to "run-canary-u8", "user" to "user-canary-p2",
            "tenant" to "tenant-canary-t6", "decider" to "manager-canary-d4", "callId" to "callid-canary-c5",
            "conversation" to "conversation-canary-v3",
        )
        val model = FakeModel.ofSteps(
            FakeStep.error(ProviderException(503, canaries.getValue("modelError"))),
            FakeStep.toolCall(canaries.getValue("lookupTool"), buildJsonObject { put("city", canaries.getValue("argument")) })
                .let { (it as FakeStep.ToolCallStep).withId(canaries.getValue("callId")) },
            FakeStep.toolCall(canaries.getValue("bookTool"), buildJsonObject { put("hotel", canaries.getValue("argument")) }),
            FakeStep.reply(canaries.getValue("answer")),
        )
        val canaryOwner = TurnOwner(principal = canaries.getValue("user"), tenant = canaries.getValue("tenant"))
        val agent = createAgent<Unit> {
            this.model = model
            executionStore = store
            checkpointer = InMemoryCheckpointer()
            middleware { use(retryMiddleware(maxRetries = 1, initialBackoff = 1.milliseconds)) }
            tools {
                readTool<RecordedLookup>(
                    canaries.getValue("lookupTool"), "Finds a hotel.",
                    retry = ToolRetryPolicy.Transient(maxAttempts = 2, initialBackoff = 1.milliseconds),
                ) { lookup ->
                    if (lookups.incrementAndGet() == 1) throw ToolException(canaries.getValue("lookupTool"), canaries.getValue("error"))
                    "found ${lookup.city}"
                }
                writeTool<RecordedBooking>(
                    canaries.getValue("bookTool"), "Books the hotel.",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { booking, _ -> "key-${booking.hotel}" },
                    approval = requireApproval(
                        principal = { _, _ -> canaries.getValue("user") },
                        tenant = { _, _ -> canaries.getValue("tenant") },
                        domainVersion = { _, _ -> "rates@1" },
                        approvers = { _, _ -> true },
                        expiresIn = 30.minutes,
                    ),
                ) { booking, _, key -> "booked ${booking.hotel} under $key" }
            }
        }

        val runId = canaries.getValue("run")
        val paused = agent.start(canaries.getValue("prompt"), Unit, runId, canaries.getValue("conversation"), canaryOwner) as Turn.AwaitingApproval
        val approvalId = paused.approvals.single().approvalId
        val turn = agent.resume(runId, Unit, canaryOwner, ApprovalDecision.approve(approvalId, by = canaries.getValue("decider")))

        assertTrue(turn is Turn.Completed)
        val exported = store.runRecord(runId).toString()
        assertTrue(kinds(store.runRecord(runId)).containsAll(listOf("model.started", "tool.proposed", "tool.moved", "attempt.failed", "approval.used")))
        (canaries.values + approvalId + "rates@1").forEach { canary ->
            assertFalse(exported.contains(canary), "the record shows $canary")
        }
    }

    @Test
    fun `cancelCuts - cancelled at the model, a retry wait, a handler or an append, the record keeps its prefix and nothing runs later`() = runBlocking {
        val store = runtimeStore()
        val modelEntered = CompletableDeferred<Unit>()
        val waiting = object : ChatModel {
            override suspend fun complete(request: ModelRequest): ModelResponse {
                modelEntered.complete(Unit)
                awaitCancellation()
            }

            override fun stream(request: ModelRequest): Flow<ModelChunk> = flow {
                modelEntered.complete(Unit)
                awaitCancellation()
            }
        }
        val atModel = launch(Dispatchers.Default) { agent(store, waiting).start("Hi", Unit, "cut-model", owner = owner) }
        modelEntered.await()
        atModel.cancelAndJoin()
        val modelCut = store.runRecord("cut-model")
        assertEquals(listOf("run.cancelled", "lease.released"), kinds(modelCut).takeLast(2), kinds(modelCut).toString())
        assertEquals("CANCELLED", text(summary(modelCut), "lastCode"))
        assertEquals("resume", text(summary(modelCut), "next"))

        val atRetry = launch(Dispatchers.Default) {
            agent(store, FakeModel.ofSteps(lookup(), FakeStep.reply("Found.")), lookupFails = 1, lookupWait = 1.minutes)
                .start("Find a hotel", Unit, "cut-retry", owner = owner)
        }
        // The run is created when the turn starts; until then its record is not found.
        while (runCatching { kinds(store.runRecord("cut-retry")) }.getOrDefault(emptyList()).none { it == "retry.scheduled" }) delay(5)
        atRetry.cancelAndJoin()
        assertEquals(1, lookups.get(), "no attempt after the cut")
        val retryCut = store.runRecord("cut-retry")
        assertFalse(events(retryCut).any { text(it, "kind") == "attempt.started" && text(it, "attempt") == "2" })
        assertEquals(listOf("run.cancelled", "lease.released"), kinds(retryCut).takeLast(2))

        val hold = CompletableDeferred<Unit>()
        val atHandler = launch(Dispatchers.Default) {
            agent(store, FakeModel.ofSteps(book(), FakeStep.reply("Booked.")), holdBooking = hold, approve = false)
                .start("Book", Unit, "cut-handler", owner = owner)
        }
        while (bookings.get() == 0) delay(5)
        atHandler.cancelAndJoin()
        val handlerCut = store.runRecord("cut-handler")
        // The write's step lease is still live: another process may not take it yet, so the record says wait.
        assertEquals("running", text(summary(handlerCut), "status"))
        assertEquals("wait", text(summary(handlerCut), "next"))
        assertEquals(1, summary(handlerCut)["uncertain"]!!.jsonArray.size)
        assertTrue(moves(handlerCut).contains("Authorized HandlerCalled Executing"))
        val resumed = runCatching { agent(store, FakeModel.ofSteps(FakeStep.reply("Done."))).resume("cut-handler", Unit, owner) }
        assertTrue(resumed.isFailure, "a turn with a write of unknown outcome does not run it again")
        assertEquals(1, bookings.get(), "the write is never dispatched again")

        val appendEntered = CompletableDeferred<Unit>()
        val stalling = object : RunRecords by store {
            override suspend fun appendRunEvent(runId: String, eventId: String, event: JsonObject) {
                val kind = event["kind"]?.jsonPrimitive?.content
                val target = event["data"]?.jsonObject?.get("target")?.jsonPrimitive?.content
                if (runId == "cut-append" && kind == "attempt.started" && target == "tool") {
                    appendEntered.complete(Unit)
                    awaitCancellation()
                }
                store.appendRunEvent(runId, eventId, event)
            }
        }
        val atAppend = launch(Dispatchers.Default) {
            agent(stalling, FakeModel.ofSteps(book("Plaza"), FakeStep.reply("Booked.")), approve = false)
                .start("Book", Unit, "cut-append", owner = owner)
        }
        appendEntered.await()
        atAppend.cancelAndJoin()
        assertEquals(1, bookings.get(), "the handler whose attempt was not recorded never ran")
        val appendCut = store.runRecord("cut-append")
        assertEquals("run.cancelled", kinds(appendCut).last())
    }

    @Test
    fun `sealed - a finished run replays its stored call without its handler and its record takes no fresh event`() = runBlocking {
        val store = runtimeStore()
        val agent = agent(store, FakeModel.ofSteps(), approve = false)
        suspend fun pay(): ApprovalCall = agent.runScope(store, "sealed", Unit) {
            callAfterApproval(
                "pay", 1, "book_hotel", buildJsonObject { put("hotel", "Grand") }, "sam", "acme", "rates@1",
                Instant.now().plusSeconds(1800),
            )
        }
        val waiting = pay() as ApprovalCall.Waiting
        store.decideApproval("sealed", waiting.approval.approvalId, true, "manager-ann")
        assertTrue(pay() is ApprovalCall.Done)
        val stored = store.loadRun("sealed")!!
        store.saveRun("sealed", RunStatus.Finished, stored.run.state, stored.run.version)
        val sealed = store.runRecord("sealed")

        val replayed = pay()

        assertEquals("booked Grand", (replayed as ApprovalCall.Done).result.text)
        assertEquals(1, bookings.get(), "the stored call is read back, not run again")
        fun withoutTimeOfRead(record: JsonObject) = record + ("read" to record.getValue("read").jsonObject - "atMs")
        assertEquals(withoutTimeOfRead(sealed), withoutTimeOfRead(store.runRecord("sealed")))
        assertEquals("run.finished", kinds(sealed).last())
        assertEquals(1, moves(sealed).count { it == "Authorized HandlerCalled Executing" })
        val refused = try {
            store.appendRunEvent(
                "sealed", UUID.randomUUID().toString(),
                buildJsonObject {
                    put("v", 1)
                    put("kind", "model.started")
                    put("data", buildJsonObject { put("call", UUID.randomUUID().toString()); put("step", 0) })
                    put("refs", buildJsonObject { })
                },
            )
            null
        } catch (e: ExecutionConflictException) {
            e
        }
        assertEquals(ExecutionConflictReason.RunFinished, refused?.reason)
    }

    @Test
    fun `approvalReplay - a substituted call and a denied one record no handler move`() = runBlocking {
        val store = runtimeStore()
        val substituting = agent(store, FakeModel.ofSteps(book(), FakeStep.reply("Done.")), substitute = true)
        approvedTurn(substituting, "substituted")
        val substituted = store.runRecord("substituted")
        assertTrue(moves(substituted).contains("Authorized AnsweredWithoutHandler Substituted"), moves(substituted).toString())
        assertEquals(1, kinds(substituted).count { it == "tool.substituted" })
        assertFalse(moves(substituted).any { it.contains("HandlerCalled") })

        val denying = agent(store, FakeModel.ofSteps(book(), FakeStep.reply("Not booked.")))
        val paused = denying.start("Book", Unit, "denied", owner = owner) as Turn.AwaitingApproval
        denying.resume("denied", Unit, owner, ApprovalDecision.reject(paused.approvals.single().approvalId, by = "manager-ann", message = "no"))
        val denied = store.runRecord("denied")
        assertEquals(1, kinds(denied).count { it == "approval.denied" })
        assertTrue(moves(denied).any { it.endsWith("Rejected") }, moves(denied).toString())
        assertFalse(moves(denied).any { it.contains("HandlerCalled") })
        assertEquals(0, bookings.get())
    }

    @Test
    fun `approvalReplay - an expired approval and a plain replay record no handler move, and aliases hold across a restart`() = runBlocking {
        val store = runtimeStore()
        val expiring = agent(store, FakeModel.ofSteps(book(), FakeStep.reply("Expired.")), expiresIn = 1.seconds)
        val paused = expiring.start("Book", Unit, "expired", owner = owner) as Turn.AwaitingApproval
        delay(1_200)
        val late = runCatching {
            expiring.resume("expired", Unit, owner, ApprovalDecision.approve(paused.approvals.single().approvalId, by = "manager-ann"))
        }
        val expired = store.runRecord("expired")
        assertTrue(late.isFailure || kinds(expired).contains("approval.expired"), kinds(expired).toString())
        assertFalse(moves(expired).any { it.contains("HandlerCalled") })
        assertEquals(0, bookings.get())

        val first = agent(store, FakeModel.ofSteps(book(), FakeStep.reply("Booked.")))
        val waiting = first.start("Book", Unit, "restarted", owner = owner) as Turn.AwaitingApproval
        val reopened = reopenedStore()
        val second = agent(reopened, FakeModel.ofSteps(FakeStep.reply("Booked.")))
        second.resume("restarted", Unit, owner, ApprovalDecision.approve(waiting.approvals.single().approvalId, by = "manager-ann"))
        val record = reopened.runRecord("restarted")
        val requested = events(record).single { text(it, "kind") == "approval.requested" }
        val used = events(record).single { text(it, "kind") == "approval.used" }
        val handled = events(record).single { text(it, "kind") == "tool.moved" && text(it, "event") == "HandlerCalled" }
        assertEquals(text(requested, "op"), text(used, "op"))
        assertEquals(text(requested, "op"), text(handled, "op"), "the resumed call shows under the alias its approval was asked for")
        assertEquals(text(requested, "approval"), text(used, "approval"))
        assertEquals(1, bookings.get())

        val scope = agent(reopened, FakeModel.ofSteps(), approve = false)
        suspend fun pay(): ApprovalCall = scope.runScope(reopened, "replayed", Unit) {
            callAfterApproval(
                "pay", 1, "book_hotel", buildJsonObject { put("hotel", "Plaza") }, "sam", "acme", "rates@1",
                Instant.now().plusSeconds(1800),
            )
        }
        val pending = pay() as ApprovalCall.Waiting
        reopened.decideApproval("replayed", pending.approval.approvalId, true, "manager-ann")
        pay()
        pay()
        val replayed = reopened.runRecord("replayed")
        assertEquals(2, bookings.get())
        assertEquals(1, kinds(replayed).count { it == "tool.replayed" }, kinds(replayed).toString())
        assertEquals(1, moves(replayed).count { it.contains("HandlerCalled") })
    }

    @Test
    fun `a write whose attempt completed without a recorded outcome stays uncertain`() = runBlocking {
        val store = runtimeStore()
        val completing = CompletableDeferred<Unit>()
        val stalling = object : RunRecords by store {
            override suspend fun completeStep(runId: String, step: dev.ryvn.kait.StepKey, result: kotlinx.serialization.json.JsonElement, expectedVersion: Long): Long {
                completing.complete(Unit)
                awaitCancellation()
            }
        }
        val running = launch(Dispatchers.Default) {
            agent(stalling, FakeModel.ofSteps(book(), FakeStep.reply("Booked.")), approve = false).start("Book", Unit, "landed", owner = owner)
        }
        completing.await()
        val record = store.runRecord("landed")
        running.cancelAndJoin()

        assertEquals(1, bookings.get())
        assertTrue(kinds(record).contains("attempt.completed"), kinds(record).toString())
        assertFalse(moves(record).any { it.startsWith("Executing") }, moves(record).toString())
        // Its owner's step lease is live, so the record says wait; the write stays uncertain either way.
        assertEquals("wait", text(summary(record), "next"))
        assertEquals(1, summary(record)["uncertain"]!!.jsonArray.size)
    }

    @Test
    fun `a record that fails before a handler stops the handler, and the run is not run again`() = runBlocking {
        val store = runtimeStore()
        val failing = object : RunRecords by store {
            override suspend fun appendRunEvent(runId: String, eventId: String, event: JsonObject) {
                if (event["kind"]?.jsonPrimitive?.content == "tool.moved" &&
                    event["data"]?.jsonObject?.get("event")?.jsonPrimitive?.content == "HandlerCalled"
                ) {
                    throw IllegalStateException("the record store is down")
                }
                store.appendRunEvent(runId, eventId, event)
            }
        }

        val outcome = runCatching {
            agent(failing, FakeModel.ofSteps(book(), FakeStep.reply("Booked."), FakeStep.reply("Again.")), approve = false)
                .start("Book", Unit, "store-down", owner = owner)
        }

        assertEquals(0, bookings.get(), "the handler is not dispatched")
        assertTrue(outcome.isFailure)
        val record = store.runRecord("store-down")
        assertFalse(moves(record).any { it.contains("HandlerCalled") })
        // The step was started before the handler, so it stays uncertain until reconciled, and its lease is live.
        assertEquals(1, summary(record)["uncertain"]!!.jsonArray.size)
        assertEquals("wait", text(summary(record), "next"))
        assertEquals(0, bookings.get())
    }

    @Test
    fun `a write that ran while its run's record filled up ends as it ended, in its step and for everyone told`() = runBlocking {
        for (room in 0..1) for (approve in listOf(false, true)) for (fails in listOf(false, true)) {
            val runId = "full-$room-$approve-$fails"
            val store = runtimeStore()
            bookings.set(0)
            val booking = agent(store, FakeModel.ofSteps(book(), FakeStep.reply("Booked."), FakeStep.reply("Again.")), approve = approve) {
                fillRecord(runId, room)
                if (fails) throw ToolException("book_hotel", "no room left")
            }
            val events = mutableListOf<TurnEvent>()

            val stopped = runCatching {
                booking.streamTurn("Book", Unit, runId, owner = owner).collect { events += it }
                val paused = events.last() as Turn.AwaitingApproval
                booking.streamResume(runId, Unit, owner, ApprovalDecision.approve(paused.approvals.single().approvalId, by = "manager-ann"))
                    .collect { events += it }
            }.exceptionOrNull()

            val told = events.mapNotNull { (it as? TurnEvent.Progress)?.event as? AgentEvent.ToolFinished }.single()
            assertEquals(if (fails) ToolCallOutcome.Failed else ToolCallOutcome.Completed, told.outcome, runId)
            val step = store.loadRun(runId)!!.steps.single()
            assertTrue(if (fails) step is StepRecord.Failed else step is StepRecord.Completed, "$runId: $step")
            // The next model call is what the full record refuses.
            assertTrue(stopped is IllegalStateException && "new run id" in stopped.message!!, "$runId: $stopped")
            assertTrue(runCatching { booking.resume(runId, Unit, owner) }.isFailure, runId)
            assertEquals(1, bookings.get(), runId)
            assertEquals(0, summary(store.runRecord(runId))["uncertain"]!!.jsonArray.size, runId)
            store.finishRun(runId)
            assertEquals("done", text(summary(store.runRecord(runId)), "next"), runId)
        }
    }

    @Test
    fun `a tool call that ran while its run's record filled up lets the step it runs in complete`() = runBlocking {
        val calls = mapOf("find_hotel" to buildJsonObject { put("city", "Oslo") }, "book_hotel" to buildJsonObject { put("hotel", "Grand") })
        for (room in 0..1) for ((tool, arguments) in calls) for (approved in listOf(false, true)) {
            val runId = "full-$room-$tool-$approved"
            val store = runtimeStore()
            val booking = agent(store, FakeModel.ofSteps(), approve = false) { fillRecord(runId, room) }
            suspend fun trip(): Any = booking.runScope(store, runId, Unit) {
                if (approved) {
                    callAfterApproval("trip", 1, tool, arguments, "sam", "acme", "rates@1", Instant.now().plusSeconds(600))
                } else {
                    durableStep<String>("trip", 1, boundTo = "trip") { tools.call(ToolCall("c1", tool, arguments), 0, 0).text }
                }
            }
            if (approved) {
                val waiting = trip() as ApprovalCall.Waiting
                store.decideApproval(runId, waiting.approval.approvalId, approved = true, decidedBy = "manager-ann")
            }

            val told = runCatching { trip() }.getOrElse { it }

            val text = (told as? ApprovalCall.Done)?.result?.text ?: told
            assertEquals(if (tool == "find_hotel") "Grand in Oslo" else "booked Grand", text, runId)
            val step = store.loadRun(runId)!!.steps.single()
            assertTrue(step is StepRecord.Completed, "$runId: $step")
            assertEquals(0, summary(store.runRecord(runId))["uncertain"]!!.jsonArray.size, runId)
        }
    }

    @Test
    fun `a run scope records its model calls and durable steps once its run exists, and how it returned`() = runBlocking {
        val store = runtimeStore()
        val agent = agent(store, FakeModel.ofSteps(FakeStep.reply("Planned.")), approve = false)

        agent.runScope(store, "scope", Unit) {
            durableStep<String>("plan", 1, boundTo = "plan") { "plan" }
            model.complete(dev.ryvn.kait.ModelPortRequest(listOf(dev.ryvn.kait.Message.User("Plan it."))))
        }

        val record = store.runRecord("scope")
        assertEquals(
            listOf(
                "run.created", "config.used", "step.started", "step.completed", "model.started", "attempt.started", "attempt.completed",
                "model.completed", "run.returned",
            ),
            kinds(record),
        )
        assertEquals("returned", text(summary(record), "status"))
        assertEquals("done", text(summary(record), "next"))
        if (record.toString().contains("Plan it.")) fail<Unit>("the record shows a prompt")
    }

    @Test
    fun `a run that failed with a failed step says inspect, and running it again gets that step's failure`() = runBlocking {
        val store = runtimeStore()
        val agent = agent(store, FakeModel.ofSteps(), approve = false)
        suspend fun order(then: Throwable?): String = agent.runScope(store, "declined", Unit) {
            val paid = runCatching { durableStep<String>("pay", 1, boundTo = "pay") { throw ToolException("pay", "declined") } }
            if (then != null) throw then
            paid.getOrThrow()
        }

        assertTrue(runCatching { order(ProviderException(503, "overloaded")) }.exceptionOrNull() is ProviderException)

        val failed = summary(store.runRecord("declined"))
        assertEquals("failed", text(failed, "status"))
        assertEquals("KAIT-E301", text(failed, "lastCode"))
        assertEquals("inspect", text(failed, "next"))
        val again = runCatching { order(null) }.exceptionOrNull()
        assertTrue(again is DurableStepFailedException, again.toString())
        assertEquals("inspect", text(summary(store.runRecord("declined")), "next"))
    }

    @Test
    fun `a step whose block left its effect open is uncertain and says reconcile`() = runBlocking {
        val store = runtimeStore()
        val agent = agent(store, FakeModel.ofSteps(), approve = false)

        val thrown = runCatching {
            agent.runScope(store, "open", Unit) { durableStep<String>("pay", 1, boundTo = "pay") { throw IOException("reset") } }
        }.exceptionOrNull()

        assertEquals("KAIT-E123", (thrown as? KaitException)?.code, thrown.toString())
        val open = summary(store.runRecord("open"))
        assertEquals("incomplete", text(open, "status"))
        assertEquals("reconcile", text(open, "next"))
        assertEquals(1, open["uncertain"]!!.jsonArray.size)
    }

    @Test
    fun `a failed write call or a denied approval answers a resume, so a run that then failed still says resume`() = runBlocking {
        val store = runtimeStore()
        val declining = createAgent<Unit> {
            model = FakeModel.ofSteps(book(), FakeStep.error(ProviderException(503, "overloaded")), FakeStep.reply("Not booked."))
            maxRetries = 0
            executionStore = store
            tools {
                writeTool<RecordedBooking>(
                    "book_hotel", "Books the hotel.",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { booking, _ -> "book:${booking.hotel}" },
                ) { _, _, _ -> throw ToolException("book_hotel", "the hotel is full") }
            }
        }
        assertTrue(runCatching { declining.start("Book", Unit, "full", owner = owner) }.isFailure)
        assertEquals("resume", text(summary(store.runRecord("full")), "next"))
        assertTrue(declining.resume("full", Unit, owner) is Turn.Completed)

        val agent = agent(store, FakeModel.ofSteps())
        suspend fun pay(fail: Boolean): ApprovalCall = agent.runScope(store, "refused", Unit) {
            val call = callAfterApproval(
                "pay", 1, "book_hotel", buildJsonObject { put("hotel", "Grand") }, "sam", "acme", "rates@1",
                Instant.now().plusSeconds(1800),
            )
            if (fail) throw ProviderException(503, "overloaded")
            call
        }
        val waiting = pay(fail = false) as ApprovalCall.Waiting
        store.decideApproval("refused", waiting.approval.approvalId, false, "manager-ann")
        assertTrue(runCatching { pay(fail = true) }.exceptionOrNull() is ProviderException)
        assertEquals("resume", text(summary(store.runRecord("refused")), "next"))
        assertTrue(pay(fail = false) is ApprovalCall.Done)
        assertEquals(0, bookings.get())
    }

    /** An agent whose one write, declared without an approval, ends as [end] says once its handler was reached. */
    private fun bookingAgent(store: RunRecords, model: ChatModel, end: () -> String): Agent<Unit> = createAgent<Unit> {
        this.model = model
        executionStore = store
        tools {
            writeTool<RecordedBooking>(
                "book_hotel", "Books the hotel.",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { asked, _ -> "book-key:${asked.hotel}" },
            ) { _, _, _ ->
                bookings.incrementAndGet()
                end()
            }
        }
    }

    /** Calls the write of [bookingAgent] in run scope [runId], in durable step [inStep] when there is one. */
    private suspend fun bookIn(
        store: RunRecords,
        runId: String,
        hotel: String = "Grand",
        inStep: StepKey? = null,
        end: () -> String = { "booked $hotel" },
    ): Result<ToolCallOutcome> = runCatching {
        val booking = bookingAgent(store, FakeModel.ofSteps(), end)
        val call = ToolCall("c1", "book_hotel", buildJsonObject { put("hotel", hotel) })
        booking.runScope(store, runId, Unit) {
            durableStep<String>("plan", 1, boundTo = "plan") { "plan" }
            if (inStep == null) {
                tools.call(call, 0, 0).outcome
            } else {
                var outcome = ToolCallOutcome.Unknown
                durableStep<String>(inStep.id, inStep.version, boundTo = "trip") { tools.call(call, 0, 0).also { outcome = it.outcome }.text }
                outcome
            }
        }
    }

    private fun uncertain(record: JsonObject): Int = summary(record)["uncertain"]!!.jsonArray.size

    private fun next(record: JsonObject): String? = text(summary(record), "next")

    @Test
    fun `a write call cut off and then completed under its key is no longer uncertain`() = runBlocking {
        val store = runtimeStore()
        assertEquals(ToolCallOutcome.Unknown, bookIn(store, "repeated") { throw IOException("reset") }.getOrThrow())
        val cut = store.runRecord("repeated")
        assertEquals(1 to "reconcile", uncertain(cut) to next(cut))

        val reopened = reopenedStore()
        assertEquals(ToolCallOutcome.Completed, bookIn(reopened, "repeated").getOrThrow())

        val settled = reopened.runRecord("repeated")
        assertEquals(0 to "done", uncertain(settled) to next(settled))
        assertFalse(listOf("book-key:", "sha256:", "\"sha256\"").any { it in settled.toString() }, "the record shows a key")
        reopened.finishRun("repeated")
        val finished = reopened.runRecord("repeated")
        assertEquals(0 to "done", uncertain(finished) to next(finished))
        assertEquals("finished", text(summary(finished), "status"))
    }

    @Test
    fun `a write call cut off stays uncertain after another write completed or its own repeat only failed`() = runBlocking {
        val store = runtimeStore()
        bookIn(store, "other") { throw IOException("reset") }.getOrThrow()
        assertEquals(ToolCallOutcome.Completed, bookIn(store, "other", hotel = "Plaza").getOrThrow())
        val other = store.runRecord("other")
        assertEquals(1 to "reconcile", uncertain(other) to next(other), "the same position under another key is another write")

        bookIn(store, "declined") { throw IOException("reset") }.getOrThrow()
        assertEquals(ToolCallOutcome.Failed, bookIn(store, "declined") { throw ToolException("book_hotel", "full") }.getOrThrow())
        val declined = store.runRecord("declined")
        assertEquals(1 to "reconcile", uncertain(declined) to next(declined), "a refused repeat says nothing of the first call")
    }

    @Test
    fun `a write cut off inside a durable step is settled when that step is reconciled, and no other write is`() = runBlocking {
        val store = runtimeStore()
        val trip = StepKey("trip", 1)
        val settling: Map<String, suspend (String) -> Unit> = mapOf(
            "completed" to { runId -> store.reconcileCompleted(runId, trip, "booked Grand") },
            "failed" to { runId -> store.reconcileFailed(runId, trip, "the hotel has no such booking") },
        )
        for ((name, reconcile) in settling) {
            for (alsoOutside in listOf(false, true)) {
                val runId = "$name-$alsoOutside"
                if (alsoOutside) bookIn(store, runId, hotel = "Plaza") { throw IOException("reset") }.getOrThrow()
                assertTrue(bookIn(store, runId, inStep = trip) { throw IOException("reset") }.isFailure)
                assertEquals("reconcile", next(store.runRecord(runId)), runId)

                reconcile(runId)

                val record = store.runRecord(runId)
                assertEquals(if (alsoOutside) 1 else 0, uncertain(record), runId)
                assertEquals(alsoOutside, next(record) == "reconcile", runId)
            }
        }
    }

    @Test
    fun `an answered turn with an unsettled write stays listed and uncertain, and ends once that write is reconciled`() = runBlocking {
        val store = runtimeStore()
        val settling: Map<String, suspend (StepKey) -> Unit> = mapOf(
            "completed" to { step -> store.reconcileCompleted("completed", step, "booked Grand") },
            "failed" to { step -> store.reconcileFailed("failed", step, "the hotel has no such booking") },
        )
        for ((runId, reconcile) in settling) {
            bookings.set(0)
            // As a turn begun without a lease, so it can be reconciled before the lease of the write's step ended.
            val unleased = object : RunRecords by store {}
            val booking = bookingAgent(unleased, FakeModel.ofSteps(book(), FakeStep.reply("Booked."), FakeStep.reply("Settled."))) {
                throw IOException("reset")
            }

            val stopped = runCatching { booking.start("Book", Unit, runId, owner = owner) }.exceptionOrNull()

            assertEquals(ExecutionConflictReason.StepOutcomeUnknown, (stopped as? ExecutionConflictException)?.reason, "$stopped")
            assertEquals(listOf(runId), store.listResumableRuns(10).map { it.runId })
            val open = store.runRecord(runId)
            // The lease of the write's step outlasts its call, so the record says wait before it says reconcile.
            assertEquals(1 to "wait", uncertain(open) to next(open))
            val step = store.loadRun(runId)!!.outcomeUnknown.single().step
            assertEquals(
                ExecutionConflictReason.StepOutcomeUnknown,
                (runCatching { store.finishRun(runId) }.exceptionOrNull() as? ExecutionConflictException)?.reason,
            )

            reconcile(step)

            val settled = store.runRecord(runId)
            assertEquals(0 to "resume", uncertain(settled) to next(settled), runId)
            val turn = booking.resume(runId, Unit, owner)
            assertEquals("Settled.", (turn as Turn.Completed).result.text)
            assertEquals(1, bookings.get())
            val done = store.runRecord(runId)
            assertEquals(0 to "done", uncertain(done) to next(done), runId)
            assertEquals("finished", text(summary(done), "status"))
            assertEquals(emptyList<String>(), store.listResumableRuns(10).map { it.runId })
        }
    }

    @Test
    fun `a run finished over a started step keeps showing that step, takes no outcome for it and says so`() = runBlocking {
        val store = runtimeStore()
        val pay = StepKey("pay", 1)
        val finishing: Map<String, suspend (String) -> Unit> = mapOf(
            "given-up" to { runId -> store.finishRun(runId, evenWithStartedSteps = true) },
            "saved" to { runId -> store.loadRun(runId)!!.run.let { store.saveRun(runId, RunStatus.Finished, it.state, it.version) } },
        )
        for ((runId, finish) in finishing) {
            runCatching {
                agent(store, FakeModel.ofSteps()).runScope(store, runId, Unit) {
                    durableStep<String>("plan", 1, boundTo = "plan") { "plan" }
                    durableStep<String>("pay", 1, boundTo = "pay") { throw IOException("reset") }
                }
            }
            finish(runId)

            val refusals = listOf(
                runCatching { store.reconcileCompleted(runId, pay, "paid") },
                runCatching { store.reconcileFailed(runId, pay, "not paid") },
            ).map { it.exceptionOrNull() as ExecutionConflictException }

            for (refused in refusals) {
                assertEquals(ExecutionConflictReason.RunFinished, refused.reason)
                assertEquals(pay, refused.step)
                assertTrue("may already have happened" in refused.message!!, refused.message)
                assertFalse("new run id" in refused.message!!, refused.message)
            }
            val settled = runCatching { store.reconcileCompleted(runId, StepKey("plan", 1), "plan") }.exceptionOrNull()
            assertEquals(ExecutionConflictReason.StepCompleted, (settled as? ExecutionConflictException)?.reason, "$settled")
            assertEquals(listOf(pay), store.loadRun(runId)!!.outcomeUnknown.map { it.step })
            val record = store.runRecord(runId)
            assertEquals(1 to "reconcile", uncertain(record) to next(record), runId)
        }
    }

    @Test
    fun `reconciling a write call that has no step says how the run record lets go of it`() = runBlocking {
        val store = runtimeStore()
        bookIn(store, "no-step") { throw IOException("reset") }.getOrThrow()

        val refused = runCatching { store.reconcileCompleted("no-step", StepKey("book_hotel", 1), "booked") }.exceptionOrNull()

        assertTrue(refused is IllegalArgumentException, "$refused")
        assertTrue("was never started" in refused!!.message!! && "same call again under that key" in refused.message!!, refused.message)
        assertEquals("reconcile", next(store.runRecord("no-step")))
    }

    @Test
    fun `a tool call under way when its scope's run is created leaves the record readable`() = runBlocking {
        for (tool in listOf("find_hotel" to buildJsonObject { put("city", "Oslo") }, "book_hotel" to buildJsonObject { put("hotel", "Grand") })) {
            val store = runtimeStore()
            val entered = CompletableDeferred<Unit>()
            val held = CompletableDeferred<Unit>()
            val agent = agent(store, FakeModel.ofSteps(), approve = false, ending = {
                entered.complete(Unit)
                held.await()
            })

            agent.runScope(store, "scope", Unit) {
                coroutineScope {
                    val call = async { tools.call(ToolCall("c1", tool.first, tool.second), 0, 0) }
                    entered.await()
                    durableStep<String>("plan", 1, boundTo = "plan") { "plan" }
                    held.complete(Unit)
                    assertEquals(ToolCallOutcome.Completed, call.await().outcome)
                }
            }

            assertEquals(listOf("run.created", "config.used", "step.started", "step.completed", "run.returned"), kinds(store.runRecord("scope")), tool.first)
        }
    }

    @Test
    fun `a model call under way when its scope's run is created leaves the record readable`() = runBlocking {
        val store = runtimeStore()
        val entered = CompletableDeferred<Unit>()
        val held = CompletableDeferred<Unit>()
        val answers = AtomicInteger()
        val model = FakeModel { _ ->
            entered.complete(Unit)
            held.await()
            if (answers.incrementAndGet() == 1) throw ProviderException(503, "busy")
            ModelResponse(Message.Assistant("Planned."))
        }

        agent(store, model, approve = false).runScope(store, "scope", Unit) {
            val port = this.model
            coroutineScope {
                val asked = async { port.complete(ModelPortRequest(listOf(Message.User("Plan it.")))) }
                entered.await()
                durableStep<String>("plan", 1, boundTo = "plan") { "plan" }
                held.complete(Unit)
                asked.await()
            }
        }

        assertEquals(2, answers.get())
        assertEquals(listOf("run.created", "config.used", "step.started", "step.completed", "run.returned"), kinds(store.runRecord("scope")))
    }

    @Test
    fun `a delegation given out through a store without records leaves the record readable once a resume ends it`() = runBlocking {
        for (refused in listOf(false, true)) {
            val store = runtimeStore()
            val leases = store as RunLeases
            val withoutRecords = object : RunLeases by leases {}
            val asked = AtomicInteger()
            fun desk(over: RunLeases) = createAgent<Unit> {
                model = FakeModel { _ ->
                    if (asked.incrementAndGet() == 1) throw ProviderException(503, "busy")
                    ModelResponse(Message.Assistant("The Grand."))
                }
                executionStore = over
                maxRetries = 0
            }
            fun parent(over: RunLeases, decision: ToolDecision) = createAgent<Unit> {
                model = FakeModel { request ->
                    if (request.messages.any { it is Message.ToolOutput }) {
                        ModelResponse(Message.Assistant("Done."))
                    } else {
                        ModelResponse(Message.Assistant("", listOf(ToolCall("p1", "desk", buildJsonObject { put("message", "Find a hotel") }))))
                    }
                }
                executionStore = over
                childAgent("desk", desk(over), "Finds hotels") { _, _ -> decision }
            }
            val stopped = runCatching { parent(withoutRecords, ToolDecision.Allow).start("Go", Unit, "trip", owner = owner) }
            assertTrue(stopped.exceptionOrNull() is ProviderException, "$stopped")

            val decision = if (refused) ToolDecision.Deny("not now") else ToolDecision.Allow
            assertTrue(parent(leases, decision).resume("trip", Unit, owner) is Turn.Completed)

            val record = store.runRecord("trip")
            assertEquals(emptyList<String>(), kinds(record).filter { it.startsWith("tool.") }, "refused: $refused")
            assertEquals("finished", text(summary(record), "status"))
        }
    }

    @Test
    fun `a resume records the end of a delegation though its version cannot read the record`() = runBlocking {
        val store = runtimeStore()
        val leases = store as RunLeases
        val readable = AtomicBoolean()
        val older = object : RunRecords by store, RunLeases {
            override suspend fun <T> withRunLease(runId: String, block: suspend () -> T): T = leases.withRunLease(runId, block)

            override suspend fun checkRunLease(runId: String) = leases.checkRunLease(runId)

            override suspend fun runRecord(runId: String): JsonObject =
                if (runId != "trip" || readable.get()) store.runRecord(runId) else throw KaitConfigurationException("KAIT-E228", "written by a newer version")
        }
        val asked = AtomicInteger()
        fun parent(over: RunLeases) = createAgent<Unit> {
            model = FakeModel { request ->
                if (request.messages.any { it is Message.ToolOutput }) {
                    ModelResponse(Message.Assistant("Done."))
                } else {
                    ModelResponse(Message.Assistant("", listOf(ToolCall("p1", "desk", buildJsonObject { put("message", "Find a hotel") }))))
                }
            }
            executionStore = over
            val desk = createAgent<Unit> {
                model = FakeModel { _ ->
                    if (asked.incrementAndGet() == 1) throw ProviderException(503, "busy")
                    ModelResponse(Message.Assistant("The Grand."))
                }
                executionStore = over
                maxRetries = 0
            }
            childAgent("desk", desk, "Finds hotels") { _, _ -> ToolDecision.Allow }
        }
        assertTrue(runCatching { parent(leases).start("Go", Unit, "trip", owner = owner) }.exceptionOrNull() is ProviderException)

        assertTrue(parent(older).resume("trip", Unit, owner) is Turn.Completed)
        readable.set(true)

        val proposed = events(store.runRecord("trip")).single { text(it, "kind") == "tool.proposed" }
        assertEquals(listOf("0", "0", "false"), listOf("step", "index", "ownStep").map { text(proposed, it) })
        val ends = events(store.runRecord("trip")).filter { text(it, "from") == "Executing" }
        assertEquals(listOf<String?>("Completed"), ends.map { text(it, "outcome") })
    }

    /** The events of the run's model calls, each with the number of its attempt. */
    private fun modelEvents(record: JsonObject): List<String> = events(record)
        .filter { event -> listOf("model.", "attempt.", "retry.").any { text(event, "kind")!!.startsWith(it) } && text(event, "target") != "tool" }
        .map { listOfNotNull(text(it, "kind"), text(it, "attempt"), text(it, "code")).joinToString(" ") }

    /** That each of the [attempts] recorded has an id of its own, that its end and its retry carry with its number. */
    private fun assertAttemptsHaveIds(record: JsonObject, attempts: Int) {
        val events = events(record).filter { event -> listOf("attempt.", "retry.").any { text(event, "kind")!!.startsWith(it) } }
        val started = events.filter { text(it, "kind") == "attempt.started" }.associate { text(it, "attemptId") to text(it, "attempt") }
        assertEquals(attempts, started.size, "$events")
        assertFalse(null in started, "$events")
        for (event in events) assertEquals(started[text(event, "attemptId")], text(event, "attempt"), "$event")
    }

    @Test
    fun `provider attempts that run side by side in one model call are recorded as they happened`() = runBlocking {
        val store = runtimeStore()
        val asked = AtomicInteger()
        val both = CompletableDeferred<Unit>()
        val hedging = createAgent<Unit> {
            model = FakeModel { _ ->
                if (asked.incrementAndGet() == 2) both.complete(Unit)
                both.await()
                ModelResponse(Message.Assistant("Done."))
            }
            executionStore = store
            middleware {
                wrapModelCall { request, handler -> coroutineScope { List(2) { async { handler(request) } }.map { it.await() }.first() } }
            }
        }

        assertTrue(hedging.start("Go", Unit, "hedged", owner = owner) is Turn.Completed)

        val events = modelEvents(store.runRecord("hedged"))
        assertEquals(listOf("model.started", "attempt.started 1", "attempt.started 2"), events.take(3))
        assertEquals(listOf("attempt.completed 1", "attempt.completed 2"), events.drop(3).dropLast(1).sorted())
        assertEquals("model.completed", events.last())
        assertAttemptsHaveIds(store.runRecord("hedged"), attempts = 2)
    }

    @Test
    fun `a hedged attempt that lost is recorded as cancelled, whichever of the two it was`() = runBlocking {
        val store = runtimeStore()
        for (winner in listOf(1, 2)) {
            val asked = AtomicInteger()
            val both = CompletableDeferred<Unit>()
            val hedging = createAgent<Unit> {
                model = FakeModel { _ ->
                    val mine = asked.incrementAndGet()
                    if (mine == 2) both.complete(Unit)
                    both.await()
                    if (mine != winner) awaitCancellation()
                    ModelResponse(Message.Assistant("Done."))
                }
                executionStore = store
                middleware {
                    wrapModelCall { request, handler ->
                        coroutineScope {
                            val calls = List(2) { async { handler(request) } }
                            select { calls.forEach { call -> call.onAwait { it } } }.also { calls.forEach { it.cancelAndJoin() } }
                        }
                    }
                }
            }

            assertTrue(hedging.start("Go", Unit, "won-by-$winner", owner = owner) is Turn.Completed)

            val events = modelEvents(store.runRecord("won-by-$winner"))
            assertEquals(listOf("model.started", "attempt.started 1", "attempt.started 2"), events.take(3), "$events")
            assertEquals(1, events.count { it.startsWith("attempt.completed") }, "$events")
            assertEquals(1, events.count { it.startsWith("attempt.failed") && it.endsWith("CANCELLED") }, "$events")
            assertEquals("model.completed", events.last())
            assertEquals(6, events.size, "$events")
        }
    }

    @Test
    fun `a hedged attempt cancelled while it is recorded keeps no other event of its call from the record`() = runBlocking {
        for (cutAt in listOf("attempt.started", "attempt.completed")) {
            val store = runtimeStore()
            val appending = CompletableDeferred<Unit>()
            val stalling = object : RunRecords by store {
                override suspend fun appendRunEvent(runId: String, eventId: String, event: JsonObject) {
                    if (text(event, "kind") == cutAt && text(event["data"]!!.jsonObject, "attempt") == "2" && appending.complete(Unit)) awaitCancellation()
                    store.appendRunEvent(runId, eventId, event)
                }
            }
            val asked = AtomicInteger()
            val both = CompletableDeferred<Unit>()
            val hedging = createAgent<Unit> {
                model = FakeModel { _ ->
                    if (asked.incrementAndGet() == 2) both.complete(Unit)
                    // An attempt whose start is not recorded yet has not asked the model.
                    if (cutAt == "attempt.started") appending.await() else both.await()
                    ModelResponse(Message.Assistant("Done."))
                }
                executionStore = stalling
                middleware {
                    wrapModelCall { request, handler ->
                        coroutineScope {
                            val calls = List(2) { async { handler(request) } }
                            appending.await()
                            select { calls.forEach { call -> call.onAwait { it } } }.also { calls.forEach { it.cancelAndJoin() } }
                        }
                    }
                }
            }

            assertTrue(hedging.start("Go", Unit, "cut", owner = owner) is Turn.Completed)

            val events = modelEvents(store.runRecord("cut"))
            val second = if (cutAt == "attempt.started") emptyList() else listOf("attempt.started 2", "attempt.completed 2")
            assertEquals("model.started", events.first(), "cut at $cutAt")
            assertEquals("model.completed", events.last(), "cut at $cutAt")
            for (end in events.filter { it.startsWith("attempt.completed") }) {
                assertTrue(events.indexOf(end.replace("completed", "started")) in 0 until events.indexOf(end), "$end comes before its start: $events")
            }
            assertEquals(
                (listOf("model.started", "attempt.started 1", "attempt.completed 1", "model.completed") + second).sorted(), events.sorted(),
                "cut at $cutAt",
            )
        }
    }

    @Test
    fun `a retry beside another attempt names the attempt that failed`() = runBlocking {
        val store = runtimeStore()
        val asked = AtomicInteger()
        val firstAsked = CompletableDeferred<Unit>()
        val retried = CompletableDeferred<Unit>()
        val hedging = createAgent<Unit> {
            model = FakeModel { _ ->
                when (asked.incrementAndGet()) {
                    1 -> { firstAsked.complete(Unit); retried.await() }
                    2 -> throw ProviderException(503, "busy")
                    else -> retried.complete(Unit)
                }
                ModelResponse(Message.Assistant("Done."))
            }
            executionStore = store
            maxRetries = 0
            middleware {
                wrapModelCall { request, handler ->
                    coroutineScope {
                        val first = async { handler(request) }
                        firstAsked.await()
                        handler(request).also { first.await() }
                    }
                }
                use(retryMiddleware(maxRetries = 1, initialBackoff = 1.milliseconds))
            }
        }

        assertTrue(hedging.start("Go", Unit, "retried", owner = owner) is Turn.Completed)

        val events = modelEvents(store.runRecord("retried"))
        val failed = events.single { it.startsWith("attempt.failed") }.split(" ")[1]
        val retry = events.single { it.startsWith("retry.scheduled") }
        assertEquals(failed, retry.split(" ")[1], "$events")
        assertEquals(events.indexOfFirst { it.startsWith("attempt.failed") } + 1, events.indexOf(retry), "$events")
        assertEquals(listOf("1", "2", "3"), events.filter { it.startsWith("attempt.started") }.map { it.split(" ")[1] })
        assertEquals(2, events.count { it.startsWith("attempt.completed") }, "$events")
    }

    @Test
    fun `an attempt that outlives its model call leaves the record readable`() = runBlocking {
        val store = runtimeStore()
        for (startsLate in listOf(false, true)) {
            val asked = AtomicInteger()
            val under = CompletableDeferred<Unit>()
            val answered = CompletableDeferred<Unit>()
            val outside = CoroutineScope(Dispatchers.Default)
            var left: Job? = null
            val agent = createAgent<Unit> {
                model = FakeModel { request ->
                    if (request.messages.any { it is Message.ToolOutput }) return@FakeModel ModelResponse(Message.Assistant("Done."))
                    if (asked.incrementAndGet() == (if (startsLate) 2 else 1)) {
                        under.complete(Unit)
                        answered.await()
                    }
                    ModelResponse(Message.Assistant("", listOf(ToolCall("c1", "wait", buildJsonObject { }))))
                }
                executionStore = store
                maxRetries = 0
                middleware {
                    wrapModelCall { request, handler ->
                        if (left != null) return@wrapModelCall handler(request)
                        left = outside.launch {
                            if (startsLate) answered.await()
                            runCatching { handler(request) }
                        }
                        if (!startsLate) under.await()
                        handler(request)
                    }
                }
                tools {
                    readTool("wait", "Waits for the attempt that was left behind") {
                        answered.complete(Unit)
                        left!!.join()
                        "waited"
                    }
                }
            }

            assertTrue(agent.start("Go", Unit, "left-$startsLate", owner = owner) is Turn.Completed)

            val events = modelEvents(store.runRecord("left-$startsLate"))
            assertEquals(2, events.count { it == "model.completed" }, "$events")
            assertEquals(3, events.count { it.startsWith("attempt.completed") }, "$events")
            assertTrue(events.lastIndexOf("attempt.completed ${if (startsLate) 2 else 1}") > events.indexOf("model.completed"), "$events")
            assertAttemptsHaveIds(store.runRecord("left-$startsLate"), attempts = 4)
        }
    }

    @Test
    fun `a retry of a model call that no attempt failed is not recorded as the retry of one`() = runBlocking {
        val store = runtimeStore()
        val calls = AtomicInteger()
        val busy = createAgent<Unit> {
            model = FakeModel.ofSteps(FakeStep.reply("Hello."))
            executionStore = store
            maxRetries = 0
            middleware {
                use(retryMiddleware(maxRetries = 1, initialBackoff = 1.milliseconds))
                wrapModelCall { request, handler ->
                    if (calls.incrementAndGet() == 1) throw ProviderException(503, "busy")
                    handler(request)
                }
            }
        }

        assertTrue(busy.start("Hi", Unit, "no-attempt", owner = owner) is Turn.Completed)

        assertEquals(
            listOf("model.started", "attempt.started 1", "attempt.completed 1", "model.completed"),
            modelEvents(store.runRecord("no-attempt")),
        )
    }

    /** Why each call that the record of [runId] shows refused was, by the state it was refused in; any other end has no reason. */
    private suspend fun reasons(store: RunRecords, runId: String): List<String> {
        val moves = events(store.runRecord(runId)).filter { text(it, "kind") == "tool.moved" }
        for (move in moves) if (text(move, "outcome") != "Rejected") assertEquals(null, move["reason"], "$move")
        return moves.filter { text(it, "outcome") == "Rejected" }.map { "${text(it, "from")} ${text(it, "reason")}" }
    }

    @Test
    fun `a call refused before its handler says in one word why`() = runBlocking {
        val store = runtimeStore()
        fun refusing(vararg steps: FakeStep) = createAgent<Unit> {
            model = FakeModel.ofSteps(*steps, FakeStep.reply("Done."))
            executionStore = store
            restrictTools("season") { request, _ -> if (request.name == "close_hotel") ToolDecision.Deny("closed") else ToolDecision.Allow }
            middleware { use(toolCallLimitMiddleware("find_hotel", 1)) }
            tools {
                readTool<RecordedLookup>("find_hotel", "Finds a hotel.") { "Grand" }
                readTool<RecordedLookup>("close_hotel", "Closes a hotel.") { "closed" }
                writeTool<RecordedBooking>(
                    "book_hotel", "Books the hotel.", allow = { _, _ -> ToolDecision.Deny("blocked") },
                    idempotencyKey = { booking, _ -> "book:${booking.hotel}" },
                ) { _, _, _ -> "booked" }
            }
        }
        val close = FakeStep.toolCall("close_hotel", buildJsonObject { put("city", "Oslo") })
        val refused = listOf(
            "Proposed arguments" to listOf(FakeStep.ToolCallStep(name = "find_hotel", argumentsError = "malformed")),
            "Proposed arguments" to listOf(FakeStep.toolCall("book_hotel", buildJsonObject { put("room", 7) })),
            "Proposed unknownTool" to listOf(FakeStep.toolCall("cancel_hotel", buildJsonObject { put("city", "Oslo") })),
            "Proposed allow" to listOf(book()),
            "Proposed restriction" to listOf(close),
            "Authorized limit" to listOf(lookup(), lookup("Bergen")),
        )
        refused.forEachIndexed { index, (reason, steps) ->
            // A call over its limit fails the turn as well.
            runCatching { refusing(*steps.toTypedArray()).start("Go", Unit, "refused-$index", owner = owner) }
            assertEquals(listOf(reason), reasons(store, "refused-$index"))
        }

        refusing().runScope(store, "scope", Unit) {
            durableStep<String>("plan", 1, boundTo = "plan") { "plan" }
            model.complete(ModelPortRequest(listOf(Message.User("Plan it."))).withTools(tools.tools.filter { it.name == "close_hotel" }))
            tools.call(ToolCall("c1", "find_hotel", buildJsonObject { put("city", "Oslo") }), step = 0, index = 0)
        }
        assertEquals(listOf("Proposed notOffered"), reasons(store, "scope"))

        val asking = agent(store, FakeModel.ofSteps(book(), FakeStep.reply("Not booked.")))
        val paused = asking.start("Book", Unit, "denied", owner = owner) as Turn.AwaitingApproval
        val denial = ApprovalDecision.reject(paused.approvals.single().approvalId, by = "manager-ann", message = "no")
        asking.resume("denied", Unit, owner, denial)
        assertEquals(listOf("AwaitingApproval approval"), reasons(store, "denied"))
    }

    @Test
    fun `an approval that expired before its turn went on ends its call in its step, and the record says so once`() = runBlocking {
        val store = runtimeStore()
        for (approved in listOf(false, true)) {
            val runId = "expired-$approved"
            val expiring = agent(store, FakeModel.ofSteps(book(), FakeStep.reply("Not booked.")), expiresIn = 1.seconds)
            val approval = (expiring.start("Book", Unit, runId, owner = owner) as Turn.AwaitingApproval).approvals.single()
            if (approved) store.decideApproval(runId, approval.approvalId, approved = true, decidedBy = "manager-ann")
            while (store.now().isBefore(approval.expiresAt)) delay(20)

            assertTrue(expiring.resume(runId, Unit, owner) is Turn.Completed)

            assertEquals(0, bookings.get())
            assertTrue(store.loadRun(runId)!!.steps.single() is StepRecord.Failed, runId)
            val record = store.runRecord(runId)
            val told = kinds(record).filter { it.startsWith("approval.") || it.startsWith("step.") }
            assertEquals(
                listOfNotNull("approval.requested", "approval.approved".takeIf { approved }, "step.failed", "approval.expired"),
                told,
            )
            assertEquals(listOf("AwaitingApproval approval"), reasons(store, runId))
            assertEquals("done", next(record))
        }
    }

    @Test
    fun `a call shows its place in the reply, whether it has a step of its own, and the start of that step names it`() = runBlocking {
        val store = runtimeStore()
        val hotel = buildJsonObject { put("hotel", "Grand") }
        val city = buildJsonObject { put("city", "Oslo") }
        fun model() = FakeModel { request ->
            if (request.messages.any { it is Message.ToolOutput }) return@FakeModel ModelResponse(Message.Assistant("Done."))
            ModelResponse(Message.Assistant("", listOf(ToolCall("c1", "find_hotel", city), ToolCall("c2", "book_hotel", hotel))))
        }
        fun places(record: JsonObject) = events(record).filter { text(it, "kind") == "tool.proposed" }
            .map { proposed -> listOf("step", "index", "ownStep").map { text(proposed, it) } }

        fun startNamesTheWrite(record: JsonObject) {
            val write = events(record).last { text(it, "kind") == "tool.proposed" && text(it, "ownStep") == "true" }
            val start = events(record).single { text(it, "kind") == "step.started" && text(it, "op") == text(write, "op") }
            assertEquals(text(write, "call"), text(start, "call"))
        }

        agent(store, model(), approve = false).start("Book", Unit, "plain", owner = owner)
        approvedTurn(agent(store, model()), "approved")
        for (runId in listOf("plain", "approved")) {
            val record = store.runRecord(runId)
            assertEquals(setOf(listOf("0", "0", "false"), listOf("0", "1", "true")), places(record).toSet(), runId)
            startNamesTheWrite(record)
            assertEquals(listOf("2", "0"), events(record).filter { text(it, "kind") == "model.completed" }.map { text(it, "toolCalls") })
        }

        val scope = agent(store, FakeModel.ofSteps(), approve = false)
        suspend fun pay(): ApprovalCall = scope.runScope(store, "scope", Unit) {
            durableStep<String>("trip", 1, boundTo = "trip") { tools.call(ToolCall("c1", "find_hotel", city), 4, 2).text }
            callAfterApproval("pay", 1, "book_hotel", hotel, "sam", "acme", "rates@1", Instant.now().plusSeconds(1800))
        }
        val waiting = pay() as ApprovalCall.Waiting
        store.decideApproval("scope", waiting.approval.approvalId, true, "manager-ann")
        assertTrue(pay() is ApprovalCall.Done)
        val record = store.runRecord("scope")
        assertEquals(setOf(listOf("4", "2", "false"), listOf(null, null, "true")), places(record).toSet())
        startNamesTheWrite(record)
        val named = events(record).count { text(it, "kind") == "step.started" && it["call"] != null }
        assertEquals(1, named, "a step that is no call names none")
    }

    @Test
    fun `a failure a step's block threw says whether a store call threw it`() = runBlocking {
        val store = runtimeStore()
        val failing = object : RunRecords by store {
            override suspend fun appendRunEvent(runId: String, eventId: String, event: JsonObject) {
                if (text(event, "kind") == "tool.proposed") throw IllegalStateException("the record store is down")
                store.appendRunEvent(runId, eventId, event)
            }
        }
        val calling = agent(failing, FakeModel.ofSteps(), approve = false)
        val blocks: Map<Boolean, suspend dev.ryvn.kait.KaitRunScope<Unit>.() -> String> = mapOf(
            true to { tools.call(ToolCall("c1", "find_hotel", buildJsonObject { put("city", "Oslo") }), 0, 0).text },
            false to { throw ToolException("pay", "declined") },
        )
        for ((byStore, block) in blocks) {
            val failed = runCatching {
                calling.runScope(failing, "store-$byStore", Unit) { durableStep<String>("pay", 1, boundTo = "pay") { block() } }
            }
            assertTrue(failed.isFailure)
            val raised = events(store.runRecord("store-$byStore")).single { text(it, "kind") == "error.raised" }
            assertEquals(byStore.toString(), text(raised, "store"))
        }
    }

    /** An agent of one build of an application: [tool] is the read tool that tells the builds apart. */
    private fun build(store: RunRecords, tool: String, model: ChatModel): Agent<Unit> = agent(store, model, names = tool to "book_hotel")

    private fun configurations(record: JsonObject): List<String?> =
        events(record).filter { text(it, "kind") == "config.used" }.map { text(it, "config") }

    @Test
    fun `a turn names its configuration before its first model call, and a resume by a second build shows two documents`() = runBlocking {
        val store = runtimeStore()
        val first = build(store, "find_hotel", FakeModel.ofSteps(book()))
        val paused = first.start("Book", Unit, "changed", owner = owner) as Turn.AwaitingApproval
        assertEquals(listOf("run.created", "config.used"), kinds(store.runRecord("changed")).take(2))
        assertEquals(listOf<JsonObject?>(first.manifest()), store.runConfigurations("changed"))

        val reopened = reopenedStore()
        val second = build(reopened, "look_up_hotel", FakeModel.ofSteps(FakeStep.reply("Booked.")))
        second.resume("changed", Unit, owner, ApprovalDecision.approve(paused.approvals.single().approvalId, by = "manager-ann"))

        assertEquals(listOf<JsonObject?>(first.manifest(), second.manifest()), reopened.runConfigurations("changed"))
        val record = reopened.runRecord("changed")
        assertEquals(2, configurations(record).toSet().size)
        val names = kinds(record)
        assertTrue(names.lastIndexOf("config.used") > names.indexOf("approval.approved"), "$names")
        assertTrue(names.lastIndexOf("config.used") < names.indexOf("approval.used"), "named before the write it runs: $names")
    }

    @Test
    fun `every resume names its configuration, and one that did not change is one document`() = runBlocking {
        val store = runtimeStore()
        approvedTurn(agent(store, FakeModel.ofSteps(book(), FakeStep.reply("Booked."))), "same")

        assertEquals(2, configurations(store.runRecord("same")).size)
        assertEquals(1, store.runConfigurations("same").size)
    }

    @Test
    fun `a crash before the configuration is stored, or right after it, leaves no model call and a turn to resume`() = runBlocking {
        for (stored in listOf(false, true)) {
            val store = runtimeStore()
            val asked = AtomicInteger()
            val model = FakeModel { _ ->
                asked.incrementAndGet()
                ModelResponse(Message.Assistant("Hello."))
            }
            val dying = FaultyStore(store)
            if (stored) dying.stopAfter(StorePoint.RunEvent) else dying.stopAt(StorePoint.RunEvent)
            val first = build(dying as RunRecords, "find_hotel", model)

            val stopped = runCatching { first.start("Hi", Unit, "crash", owner = owner) }.exceptionOrNull()

            assertTrue(stopped is ProcessStopped, "$stopped")
            dying.assertEveryFaultFired()
            assertEquals(0, asked.get(), "the model was asked under a configuration nobody can name")
            val cut = store.runRecord("crash")
            assertEquals(listOfNotNull("run.created", "config.used".takeIf { stored }, "lease.released"), kinds(cut))
            assertEquals("resume", next(cut))
            assertEquals(if (stored) 1 else 0, store.runConfigurations("crash").size, "a run that did nothing used nothing")

            val second = build(reopenedStore(), "look_up_hotel", model)
            assertTrue(second.resume("crash", Unit, owner) is Turn.Completed)

            assertEquals(1, asked.get())
            assertEquals(listOfNotNull(first.manifest().takeIf { stored }, second.manifest()), store.runConfigurations("crash"))
        }
    }

    @Test
    fun `a start whose configuration cannot be stored fails before the model is asked, and a lost answer names it once`() = runBlocking {
        val store = runtimeStore()
        val asked = AtomicInteger()
        val model = FakeModel { _ ->
            asked.incrementAndGet()
            ModelResponse(Message.Assistant("Hello."))
        }
        val failing = FaultyStore(store).apply { failEvery(StorePoint.RunEvent) }

        val failure = runCatching { agent(failing as RunRecords, model).start("Hi", Unit, "down", owner = owner) }.exceptionOrNull()

        assertEquals("KAIT-E143", (failure as? KaitException)?.code, "$failure")
        assertEquals(0, asked.get())
        assertEquals(listOf("run.created", "lease.released"), kinds(store.runRecord("down")))

        val losing = FaultyStore(store).apply { loseAnswer(StorePoint.RunEvent) }
        assertTrue(agent(losing as RunRecords, model).resume("down", Unit, owner) is Turn.Completed)
        losing.assertEveryFaultFired()
        assertEquals(1, configurations(store.runRecord("down")).size)
    }

    @Test
    fun `a resume that only has to end the turn names its configuration too`() = runBlocking {
        val store = runtimeStore()
        val dying = FaultyStore(store).apply { stopAt(StorePoint.RunFinish) }
        val first = build(dying as RunRecords, "find_hotel", FakeModel.ofSteps(FakeStep.reply("Hello.")))
        assertTrue(runCatching { first.start("Hi", Unit, "ending", owner = owner) }.exceptionOrNull() is ProcessStopped)

        val second = build(reopenedStore(), "look_up_hotel", FakeModel.ofSteps(FakeStep.reply("Hello again.")))
        assertTrue(second.resume("ending", Unit, owner) is Turn.Completed)

        assertEquals(listOf<JsonObject?>(first.manifest(), second.manifest()), store.runConfigurations("ending"))
        assertEquals("run.finished", kinds(store.runRecord("ending")).last())
    }

    @Test
    fun `a run scope names its configuration before the first thing it does, and one that only reads a result names none`() = runBlocking {
        val store = runtimeStore()
        fun scoped(tool: String) = createAgent<Unit> {
            model = FakeModel.ofSteps()
            tools {
                readTool<RecordedLookup>(tool, "Finds a hotel.") { "Grand" }
                writeTool<RecordedBooking>(
                    "book_hotel", "Books the hotel.",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { booking, _ -> "book:${booking.hotel}" },
                ) { booking, _, _ -> "booked ${booking.hotel}" }
            }
        }
        suspend fun plan(agent: Agent<Unit>) =
            agent.runScope(store, "trip", Unit) { durableStep<String>("plan", 1, boundTo = "plan") { "plan" } }

        plan(scoped("find_hotel"))
        plan(scoped("look_up_hotel"))

        val used = store.runConfigurations("trip").single()!!
        assertEquals("find_hotel", text(used["tools"]!!.jsonArray.first().jsonObject, "name"))
        val stores = used["stores"]!!.jsonObject
        assertEquals("true", text(stores, "records"), "the store of the scope, not of the agent, which has none: $stores")

        val inBlock = mutableListOf<String>()
        scoped("look_up_hotel").runScope(store, "trip", Unit) {
            readStep<String>("rates", 1, boundTo = "rates") { "9".also { inBlock += kinds(store.runRecord("trip")).last() } }
        }
        assertEquals(listOf("config.used"), inBlock)
        assertEquals(2, store.runConfigurations("trip").size)

        scoped("seek_hotel").runScope(store, "asks", Unit) {
            callAfterApproval(
                "pay", 1, "book_hotel", buildJsonObject { put("hotel", "Grand") }, "sam", "acme", "rates@1",
                Instant.now().plusSeconds(1800),
            )
        }
        val asking = kinds(store.runRecord("asks"))
        assertTrue(asking.indexOf("config.used") in 1 until asking.indexOf("approval.requested"), "$asking")
    }

    @Test
    fun `a child run names the configuration of the child agent`() = runBlocking {
        val store = runtimeStore()
        val asked = AtomicInteger()
        val desk = createAgent<Unit> {
            model = FakeModel { _ ->
                if (asked.incrementAndGet() == 1) throw ProviderException(503, "busy")
                ModelResponse(Message.Assistant("The Grand."))
            }
            executionStore = store
            maxRetries = 0
            tools { readTool<RecordedLookup>("find_hotel", "Finds a hotel.") { "Grand" } }
        }
        val parent = createAgent<Unit> {
            model = FakeModel.ofSteps(FakeStep.toolCall("desk", buildJsonObject { put("message", "Find a hotel") }), FakeStep.reply("Done."))
            executionStore = store
            childAgent("desk", desk, "Finds hotels") { _, _ -> ToolDecision.Allow }
        }
        assertTrue(runCatching { parent.start("Go", Unit, "trip", owner = owner) }.exceptionOrNull() is ProviderException)
        val child = store.listResumableRuns(10).map { it.runId }.single { it != "trip" }

        assertTrue(parent.resume("trip", Unit, owner) is Turn.Completed)

        assertEquals(listOf<JsonObject?>(parent.manifest()), store.runConfigurations("trip"))
        assertEquals(listOf<JsonObject?>(desk.manifest()), store.runConfigurations(child))
        assertEquals(2, configurations(store.runRecord(child)).size)
    }

    /** For each model call of [record], the tools it shows; null for one that shows none, because they are the configuration's. */
    private fun offers(record: JsonObject): List<List<String>?> = events(record).filter { text(it, "kind") == "model.started" }
        .map { started -> started["offered"]?.jsonArray?.map { it.jsonPrimitive.content } }

    private fun narrowing(
        store: RunRecords,
        model: ChatModel,
        change: suspend (ModelRequest, suspend (ModelRequest) -> ModelResponse) -> ModelResponse,
    ) = createAgent<Unit> {
        this.model = model
        executionStore = store
        maxRetries = 0
        middleware { wrapModelCall { request, handler -> change(request, handler) } }
        tools {
            readTool<RecordedLookup>("find_hotel", "Finds a hotel.") { "Grand" }
            readTool<RecordedLookup>("rate_hotel", "Rates a hotel.") { "9" }
        }
    }

    @Test
    fun `a model call shows the tools it was offered after all middleware, when they are not the configuration's`() = runBlocking {
        val store = runtimeStore()
        val model = FakeModel.ofSteps(lookup(), lookup("Bergen"), lookup("Rome"), FakeStep.reply("Found."), FakeStep.reply("Planned."))
        val agent = narrowing(store, model) { request, handler ->
            val tools = request.tools
            handler(
                when (request.step) {
                    0 -> request.withTools(tools.filter { it.name == "find_hotel" })
                    1 -> request.withTools(tools.reversed())
                    2 -> request.withTools(tools + ToolSpec("ask Ann/now", "Asks.", buildJsonObject { put("type", "object") }))
                    else -> request
                },
            )
        }

        assertTrue(agent.start("Find a hotel", Unit, "offered", owner = owner) is Turn.Completed)

        assertEquals(
            listOf(listOf("find_hotel"), listOf("rate_hotel", "find_hotel"), listOf("find_hotel", "rate_hotel", "ask_Ann_now"), null),
            offers(store.runRecord("offered")),
        )

        agent.runScope(store, "scope", Unit) {
            durableStep<String>("plan", 1, boundTo = "plan") { "plan" }
            this.model.complete(ModelPortRequest(listOf(Message.User("Plan it."))))
        }
        assertEquals(listOf(emptyList<String>()), offers(store.runRecord("scope")), "a call without tools")
    }

    @Test
    fun `a model call that a middleware answered itself shows what it was asked with`() = runBlocking {
        val store = runtimeStore()
        val asked = AtomicInteger()
        val model = FakeModel { _ ->
            asked.incrementAndGet()
            ModelResponse(Message.Assistant("Hello."))
        }
        val cached = createAgent<Unit> {
            this.model = model
            executionStore = store
            maxRetries = 0
            middleware {
                wrapModelCall { request, handler -> handler(request.withTools(emptyList())) }
                wrapModelCall { _, _ -> ModelResponse(Message.Assistant("Known.")) }
            }
            tools { readTool<RecordedLookup>("find_hotel", "Finds a hotel.") { "Grand" } }
        }

        assertTrue(cached.start("Hi", Unit, "cached", owner = owner) is Turn.Completed)

        assertEquals(0, asked.get())
        assertEquals(listOf("model.started", "model.completed"), modelEvents(store.runRecord("cached")))
        assertEquals(listOf(emptyList<String>()), offers(store.runRecord("cached")))

        val refusing = narrowing(store, model) { _, _ -> throw ToolException("cache", "down") }
        assertTrue(runCatching { refusing.start("Hi", Unit, "refused", owner = owner) }.isFailure)
        assertEquals(listOf("model.started", "model.failed"), modelEvents(store.runRecord("refused")).map { it.substringBefore(" ") })
        assertEquals(listOf<List<String>?>(null), offers(store.runRecord("refused")))
    }

    @Test
    fun `a model call whose start cannot be recorded asks no provider, however often a middleware asks again`() = runBlocking {
        val store = runtimeStore()
        val failing = object : RunRecords by store {
            override suspend fun appendRunEvent(runId: String, eventId: String, event: JsonObject) {
                if (text(event, "kind") == "model.started") throw IOException("the record store is down")
                store.appendRunEvent(runId, eventId, event)
            }
        }
        val asked = AtomicInteger()
        val model = FakeModel { _ ->
            asked.incrementAndGet()
            ModelResponse(Message.Assistant("Hello."))
        }
        val stubborn = narrowing(failing, model) { request, handler ->
            runCatching { handler(request) }.getOrElse { runCatching { handler(request) }.getOrElse { ModelResponse(Message.Assistant("Never mind.")) } }
        }

        assertTrue(runCatching { stubborn.start("Hi", Unit, "down", owner = owner) }.isFailure)

        assertEquals(0, asked.get())
        assertEquals(emptyList<String>(), modelEvents(store.runRecord("down")))
    }

    @Test
    fun `a hedged attempt cancelled while it records the start of its call leaves that to the other`() = runBlocking {
        val store = runtimeStore()
        val stalled = CompletableDeferred<Unit>()
        val stalling = object : RunRecords by store {
            override suspend fun appendRunEvent(runId: String, eventId: String, event: JsonObject) {
                if (text(event, "kind") == "model.started" && stalled.complete(Unit)) awaitCancellation()
                store.appendRunEvent(runId, eventId, event)
            }
        }
        val hedging = narrowing(stalling, FakeModel.ofSteps(FakeStep.reply("Hello."))) { request, handler ->
            coroutineScope {
                val first = async { handler(request) }
                stalled.await()
                val second = async { handler(request) }
                first.cancelAndJoin()
                second.await()
            }
        }

        assertTrue(hedging.start("Hi", Unit, "hedged", owner = owner) is Turn.Completed)

        assertEquals(
            listOf("model.started", "attempt.started 1", "attempt.completed 1", "model.completed"),
            modelEvents(store.runRecord("hedged")),
        )
    }
}
