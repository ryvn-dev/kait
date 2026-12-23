@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.budgetMiddleware
import dev.ryvn.kait.core.childAgent
import dev.ryvn.kait.core.childRunId
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.toolCallLimitMiddleware
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.SocketTimeoutException
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * A run cancelled while its code blocks a thread without suspending, as a JDBC or a blocking HTTP call does: what was
 * running ends and keeps its outcome, and nothing after it starts.
 */
open class BlockingCancelTest {
    @Serializable
    private class NoInput

    /** The agents' `toolCallTimeout`, and the write tools' own timeout; neither is ever reached. */
    protected open val callLimit: Duration? get() = null
    protected open val ownLimit: Duration? get() = null

    private val entered = CompletableDeferred<Unit>()
    private val release = CountDownLatch(1)
    private val checked = CopyOnWriteArrayList<String>()
    private val ran = CopyOnWriteArrayList<String>()
    private val returned = CopyOnWriteArrayList<String>()
    private val ends = CopyOnWriteArrayList<RunEnd>()
    private val owner = TurnOwner(principal = "ana", tenant = "acme")
    private val store = InMemoryExecutionStore()

    /** Blocks the thread until the run was cancelled around it, and then goes on as if nothing had happened. */
    private fun block() {
        entered.complete(Unit)
        check(release.await(30, TimeUnit.SECONDS)) { "nobody released the blocked thread" }
    }

    /** Cancels [run] while it is in [block], lets the blocked code return, and gives what the run threw. */
    private fun cancelled(run: suspend () -> Unit): Throwable? = runBlocking {
        var thrown: Throwable? = null
        val job = launch(Dispatchers.Default) {
            try {
                run()
            } catch (e: Throwable) {
                thrown = e
                throw e
            }
        }
        withTimeout(30.seconds) { entered.await() }
        job.cancel(CancellationException("the caller left"))
        release.countDown()
        job.join()
        thrown
    }

    private inner class Observer : AgentMiddleware<Unit> {
        override suspend fun wrapToolCall(
            request: ToolCallRequest,
            context: Unit,
            handler: suspend (ToolCallRequest) -> ToolResult,
        ): ToolResult = handler(request).also { returned += "${request.name} ${it.outcome}" }

        override suspend fun afterAgent(state: AgentState, end: RunEnd, context: Unit): AgentState = state.also { ends += end }
    }

    private val twoWrites = FakeStep.toolCalls(FakeStep.toolCall("first"), FakeStep.toolCall("second"))

    private fun model(vararg steps: FakeStep = arrayOf(twoWrites, FakeStep.reply("done"))): FakeModel = FakeModel.byRound(*steps)

    private fun ToolsBuilder<Unit>.write(
        name: String,
        allow: suspend () -> ToolDecision = { ToolDecision.Allow },
        handler: suspend () -> String = { "$name done" },
    ) = writeTool<NoInput>(
        name, "Writes", allow = { _, _ -> checked += name; allow() }, idempotencyKey = { _, _ -> "$name-7" }, timeout = ownLimit,
    ) { _, _, _ ->
        ran += name
        handler()
    }

    private fun ToolsBuilder<Unit>.approvedWrite(
        name: String,
        allow: suspend () -> ToolDecision = { ToolDecision.Allow },
        handler: suspend () -> String,
    ) = writeTool<NoInput>(
        name, "Writes", allow = { _, _ -> allow() }, idempotencyKey = { _, _ -> "$name-7" },
        approval = requireApproval(
            principal = { _, _ -> "ana" }, tenant = { _, _ -> "acme" }, domainVersion = { _, _ -> "v1" },
            approvers = { _, by -> by == "boss" }, expiresIn = 30.minutes,
        ),
        timeout = ownLimit,
    ) { _, _, _ ->
        ran += name
        handler()
    }

    /** An agent whose tool `first` blocks and whose tool `second` does not. */
    private fun agent(
        chatModel: ChatModel,
        stored: Boolean = false,
        approved: Boolean = false,
        configure: AgentBuilder<Unit>.() -> Unit = {},
    ): Agent<Unit> = createAgent<Unit> {
        model = chatModel
        maxRetries = 0
        toolCallTimeout = callLimit
        if (stored) executionStore = store
        middleware { use(Observer()) }
        tools {
            if (approved) approvedWrite("first") { block(); "first done" } else write("first") { block(); "first done" }
            write("second")
        }
        configure()
    }

    private fun assertStopped(thrown: Throwable?, asked: FakeModel, ran: List<String> = listOf("first"), requests: Int = 1) {
        assertEquals(ran, this.ran.toList(), "handlers that ran")
        assertEquals(requests, asked.requests.size, "model requests")
        assertEquals("the caller left", assertIs<CancellationException>(thrown).message)
        assertEquals(listOf<RunEnd>(RunEnd.Cancelled), ends.toList())
    }

    private fun recorded(runId: String): List<String> = runBlocking { store.runRecord(runId) }
        .getValue("events").jsonArray.map { it.jsonObject }
        .filter { it.getValue("kind").jsonPrimitive.content == "tool.moved" }
        .mapNotNull { (it["outcome"] as? JsonPrimitive)?.contentOrNull }

    /** The first write of turn [runId] ended and is on record, the second never started. */
    private fun assertFirstRecorded(runId: String) = runBlocking {
        val run = store.loadRun(runId)!!
        assertIs<StepRecord.Completed>(run.stepRecord(StepKey("tool-call:0:0", 0)))
        assertNull(run.stepRecord(StepKey("tool-call:0:1", 0)))
        assertEquals(listOf(ToolCallOutcome.Completed.name), recorded(runId))
    }

    /** Resumes turn [runId] and checks that it runs the second write only, and asks the model once more. */
    private fun assertResumes(runId: String, asked: FakeModel, resumable: Agent<Unit>) = runBlocking {
        assertIs<Turn.Completed>(resumable.resume(runId, Unit, owner))
        assertEquals(listOf("first", "second"), ran.toList())
        assertEquals(2, asked.requests.size)
    }

    @Test
    fun `invoke starts no second write and asks the model nothing more`() {
        val asked = model()

        assertStopped(cancelled { agent(asked).invoke("go", Unit) }, asked)

        assertEquals(listOf("first"), checked.toList())
        assertEquals(listOf("first Completed"), returned.toList())
    }

    @Test
    fun `invoke asks the model nothing more after its only write`() {
        val asked = model(FakeStep.toolCall("first"), FakeStep.reply("done"))

        assertStopped(cancelled { agent(asked).invoke("go", Unit) }, asked)
    }

    @Test
    fun `invoke starts no write after reads that ran side by side`() {
        val asked = model(
            FakeStep.toolCalls(FakeStep.toolCall("look"), FakeStep.toolCall("look"), FakeStep.toolCall("second")),
            FakeStep.reply("done"),
        )
        val agent = agent(asked) { tools { readTool<NoInput>("look", "Reads") { _ -> block(); "seen" } } }

        assertStopped(cancelled { agent.invoke("go", Unit) }, asked, ran = emptyList())
    }

    @Test
    fun `stream starts no second write and tells how the first ended`() {
        val asked = model()
        val events = CopyOnWriteArrayList<String>()

        val thrown = cancelled {
            agent(asked).stream("go", Unit).collect { event ->
                if (event is AgentEvent.ToolStarted) events += "start ${event.name}"
                if (event is AgentEvent.ToolFinished) events += "end ${event.name} ${event.outcome}"
            }
        }

        assertStopped(thrown, asked)
        assertEquals("start first", events.first())
        assertTrue(events.none { "second" in it }, events.toString())
        assertEquals(listOf("first Completed"), returned.toList())
    }

    @Test
    fun `start starts no second write, records the first and resumes with the second`() {
        val asked = model()
        val agent = agent(asked, stored = true)

        assertStopped(cancelled { agent.start("go", Unit, "r1", owner = owner) }, asked)

        assertFirstRecorded("r1")
        assertResumes("r1", asked, agent)
    }

    @Test
    fun `a write whose handler did not return when its run was cancelled is recorded as unknown`() {
        val asked = model(FakeStep.toolCall("cut"), FakeStep.reply("done"))
        val agent = agent(asked, stored = true) {
            tools { write("cut") { entered.complete(Unit); awaitCancellation() } }
        }

        assertStopped(cancelled { agent.start("go", Unit, "r1", owner = owner) }, asked, ran = listOf("cut"))

        assertEquals(listOf(ToolCallOutcome.Unknown.name), recorded("r1"))
        assertIs<StepRecord.Started>(runBlocking { store.loadRun("r1")!! }.stepRecord(StepKey("tool-call:0:0", 0)))
    }

    @Test
    fun `callAfterApproval keeps the outcome of a blocking write and starts nothing after it`() {
        val asked = model()
        val agent = agent(asked)
        val expiresAt = Instant.now().plusSeconds(600)
        suspend fun approvedCall(next: suspend KaitRunScope<Unit>.() -> Unit = {}): ApprovalCall = agent.runScope(store, "r1", Unit) {
            callAfterApproval("reserve", 1, "first", buildJsonObject { }, "ana", "acme", "v1", expiresAt).also { next() }
        }
        val waiting = runBlocking { assertIs<ApprovalCall.Waiting>(approvedCall()).approval }
        runBlocking { store.decideApproval("r1", waiting.approvalId, approved = true, decidedBy = "boss") }
        ends.clear()

        val thrown = cancelled {
            approvedCall { tools.call(ToolCall("c2", "second", buildJsonObject { }), 0, 1) }
        }

        assertStopped(thrown, asked, requests = 0)
        assertIs<StepRecord.Completed>(runBlocking { store.loadRun("r1")!! }.stepRecord(StepKey("reserve", 1)))
    }

    @Test
    fun `streamTurn starts no second write, records the first and resumes with the second`() {
        val asked = model()
        val agent = agent(asked, stored = true)

        assertStopped(cancelled { agent.streamTurn("go", Unit, "r1", owner = owner).collect() }, asked)

        assertFirstRecorded("r1")
        assertResumes("r1", asked, agent)
    }

    @Test
    fun `resume after an approval starts no second write, records the first and resumes with the second`() {
        val asked = model()
        val agent = agent(asked, stored = true, approved = true)
        val waiting = runBlocking { assertIs<Turn.AwaitingApproval>(agent.start("go", Unit, "r1", owner = owner)) }
        val approved = ApprovalDecision.approve(waiting.approvals.single().approvalId, by = "boss")

        assertStopped(cancelled { agent.resume("r1", Unit, owner, approved) }, asked)

        assertFirstRecorded("r1")
        assertResumes("r1", asked, agent)
    }

    @Test
    fun `a child agent starts no second write and neither model is asked again`() {
        val childAsked = model()
        val asked = model(FakeStep.toolCall("stock", buildJsonObject { put("message", JsonPrimitive("go")) }), FakeStep.reply("done"))
        val child = agent(childAsked, stored = true)
        val parent = createAgent<Unit> {
            model = asked
            maxRetries = 0
            executionStore = store
            childAgent("stock", child, "Reserves items") { _, _ -> ToolDecision.Allow }
        }

        assertStopped(cancelled { parent.start("go", Unit, "r1", owner = owner) }, childAsked)

        assertEquals(1, asked.requests.size)
        assertFirstRecorded(childRunId("r1", 0, 0))
        runBlocking { assertIs<Turn.Completed>(parent.resume("r1", Unit, owner)) }
        assertEquals(listOf("first", "second"), ran.toList())
        assertEquals(listOf(2, 2), listOf(asked.requests.size, childAsked.requests.size))
    }

    @Test
    fun `a run scope's ports start no second write and send no model request`() {
        val asked = model()
        val agent = agent(asked)
        suspend fun twice(next: suspend KaitRunScope<Unit>.() -> Unit) = agent.runScope(Unit) {
            tools.call(ToolCall("c1", "first", buildJsonObject { }), 0, 0)
            next()
        }

        assertStopped(cancelled { twice { tools.call(ToolCall("c2", "second", buildJsonObject { }), 0, 1) } }, asked, requests = 0)
    }

    @Test
    fun `a run scope whose beforeAgent hook blocked runs no other hook and not its block`() {
        val asked = model()
        val agent = agent(asked) {
            middleware {
                beforeAgent { state -> state.also { block() } }
                beforeAgent { state -> state.also { ran += "next hook" } }
            }
        }

        assertStopped(cancelled { agent.runScope(Unit) { ran += "block" } }, asked, ran = emptyList(), requests = 0)
    }

    @Test
    fun `a run scope whose last beforeAgent hook blocked does not run its block`() {
        val asked = model()
        val agent = agent(asked) { middleware { beforeAgent { state -> state.also { block() } } } }

        assertStopped(cancelled { agent.runScope(Unit) { ran += "block" } }, asked, ran = emptyList(), requests = 0)
    }

    @Test
    fun `a run scope's model port runs no other hook after one that blocked`() {
        for (blocksBefore in listOf(true, false)) BlockingCancelTest().portHooksStop(blocksBefore)
    }

    private fun portHooksStop(blocksBefore: Boolean) {
        val asked = model(FakeStep.reply("done"))
        val agent = agent(asked) {
            middleware {
                beforeModel { state -> state.also { if (blocksBefore) block() } }
                beforeModel { state -> state.also { if (blocksBefore) ran += "next hook" } }
                afterModel { state -> state.also { if (!blocksBefore) ran += "next hook" } }
                afterModel { state -> state.also { if (!blocksBefore) block() } }
            }
        }
        val thrown = cancelled { agent.runScope(Unit) { model.complete(ModelPortRequest(listOf(Message.User("go")))) } }

        assertStopped(thrown, asked, ran = emptyList(), requests = if (blocksBefore) 0 else 1)
    }

    @Test
    fun `a run scope's model port sends no request after a blocking write`() {
        val asked = model()

        val thrown = cancelled {
            agent(asked).runScope(Unit) {
                tools.call(ToolCall("c1", "first", buildJsonObject { }), 0, 0)
                model.complete(ModelPortRequest(listOf(Message.User("go"))))
            }
        }

        assertStopped(thrown, asked, requests = 0)
    }

    @Test
    fun `an unmanaged port starts no second write`() {
        val port = ToolsBuilder<Unit>().apply {
            write("first") { block(); "first done" }
            write("second")
        }.build().asUnmanagedPort(Unit, "r1")

        val thrown = cancelled {
            port.call(ToolCall("c1", "first", buildJsonObject { }), 0, 0)
            port.call(ToolCall("c2", "second", buildJsonObject { }), 0, 1)
        }

        assertEquals(listOf("first"), ran.toList())
        assertIs<CancellationException>(thrown)
    }

    @Test
    fun `an unmanaged model port sends no request after code that blocked`() {
        for (streamed in listOf(false, true)) BlockingCancelTest().unmanagedModelStops(streamed)
    }

    private fun unmanagedModelStops(streamed: Boolean) {
        val asked = model(FakeStep.reply("done"))
        val port = asked.asUnmanagedPort()
        val request = ModelPortRequest(listOf(Message.User("go")))

        assertIs<CancellationException>(cancelled { block(); if (streamed) port.stream(request).collect() else port.complete(request) })

        assertEquals(0, asked.requests.size)
    }

    @Test
    fun `a read step whose block blocked and failed is not tried again`() {
        val retry = ToolRetryPolicy.Transient(maxAttempts = 3, initialBackoff = 1.milliseconds)

        val thrown = cancelled {
            agent(model()).runScope(store, "r1", Unit) {
                readStep<String>("draft", 1, boundTo = "topic", retry = retry) {
                    ran += "draft"
                    block()
                    throw SocketTimeoutException("down")
                }
            }
        }

        assertEquals("the caller left", assertIs<CancellationException>(thrown).message)
        assertEquals(listOf("draft"), ran.toList())
        assertNull(runBlocking { store.loadRun("r1")!! }.stepRecord(StepKey("draft", 1)))
    }

    @Test
    fun `no read step starts its block after one that blocked`() {
        val thrown = cancelled {
            agent(model()).runScope(store, "r1", Unit) {
                readStep<String>("draft", 1, boundTo = "topic") { ran += "draft"; block(); "draft" }
                readStep<String>("review", 1, boundTo = "topic") { ran += "review"; "review" }
            }
        }

        assertEquals("the caller left", assertIs<CancellationException>(thrown).message)
        assertEquals(listOf("draft"), ran.toList())
    }

    @Test
    fun `a read step does not start its block after code of the scope that blocked`() {
        val thrown = cancelled {
            agent(model()).runScope(store, "r1", Unit) {
                block()
                readStep<String>("draft", 1, boundTo = "topic") { ran += "draft"; "draft" }
            }
        }

        assertEquals("the caller left", assertIs<CancellationException>(thrown).message)
        assertEquals(emptyList(), ran.toList())
    }

    @Test
    fun `a run timeout that expires during a blocking write starts no second write`() {
        val asked = model()
        val agent = createAgent<Unit> {
            model = asked
            maxRetries = 0
            timeout = 200.milliseconds
            tools {
                write("first") {
                    val job = currentCoroutineContext().job
                    while (job.isActive) Thread.sleep(1)
                    "first done"
                }
                write("second")
            }
        }

        val thrown = runBlocking(Dispatchers.Default) { runCatching { agent.invoke("go", Unit) }.exceptionOrNull() }

        assertEquals(listOf("first"), ran.toList())
        assertEquals(1, asked.requests.size)
        assertIs<KaitTimeoutException>(thrown)
    }

    @Test
    fun `a write whose allow check blocked does not start`() {
        val asked = model(FakeStep.toolCall("checked"), FakeStep.reply("done"))
        val agent = agent(asked) { tools { write("checked", allow = { block(); ToolDecision.Allow }) } }

        assertStopped(cancelled { agent.invoke("go", Unit) }, asked, ran = emptyList())
    }

    @Test
    fun `a write whose middleware blocked before its handler does not start`() {
        val asked = model(FakeStep.toolCall("second"), FakeStep.reply("done"))
        val agent = agent(asked) { middleware { wrapToolCall { request, handler -> block(); handler(request) } } }

        assertStopped(cancelled { agent.invoke("go", Unit) }, asked, ran = emptyList())
    }

    @Test
    fun `a tool is not run again once its retry was admitted by a check that blocked`() {
        val asked = model(FakeStep.toolCall("flaky"), FakeStep.reply("done"))
        var checks = 0
        val agent = agent(asked) {
            tools {
                readTool<NoInput>(
                    "flaky", "Reads",
                    allow = { _, _ -> if (++checks == 2) block(); ToolDecision.Allow },
                    retry = ToolRetryPolicy.Transient(maxAttempts = 3, initialBackoff = 1.milliseconds),
                ) { _, _ -> ran += "flaky"; throw SocketTimeoutException("down") }
            }
        }

        assertStopped(cancelled { agent.invoke("go", Unit) }, asked, ran = listOf("flaky"))
    }

    @Test
    fun `a model is not asked again when the provider asks for no wait`() {
        val asked = FakeModel { block(); throw RateLimitException(retryAfter = Duration.ZERO) }

        assertStopped(cancelled { agent(asked) { maxRetries = 3 }.invoke("go", Unit) }, asked, ran = emptyList())
    }

    @Test
    fun `the calls of a reply that came after the cancel do not start`() {
        val asked = FakeModel { block(); calls(ToolCall("c1", "second", buildJsonObject { })) }

        assertStopped(cancelled { agent(asked).invoke("go", Unit) }, asked, ran = emptyList())
    }

    @Test
    fun `a beforeAgent hook that blocked is followed by no other hook and no model request`() {
        val asked = model()
        val agent = agent(asked) {
            middleware {
                beforeAgent { state -> state.also { block() } }
                beforeAgent { state -> state.also { ran += "next hook" } }
            }
        }

        assertStopped(cancelled { agent.invoke("go", Unit) }, asked, ran = emptyList(), requests = 0)
    }

    @Test
    fun `a beforeModel hook that blocked is followed by no other hook and no model request`() {
        val asked = model()
        val agent = agent(asked) {
            middleware {
                beforeModel { state -> state.also { block() } }
                beforeModel { state -> state.also { ran += "next hook" } }
            }
        }

        assertStopped(cancelled { agent.invoke("go", Unit) }, asked, ran = emptyList(), requests = 0)
    }

    @Test
    fun `an afterModel hook that blocked is followed by no other hook and no tool call`() {
        val asked = model()
        val agent = agent(asked) {
            middleware {
                afterModel { state -> state.also { ran += "next hook" } }
                afterModel { state -> state.also { block() } }
            }
        }

        assertStopped(cancelled { agent.invoke("go", Unit) }, asked, ran = emptyList())
    }

    @Test
    fun `no system prompt is built for a step after a blocking write`() {
        val asked = model(FakeStep.toolCall("first"), FakeStep.reply("done"))
        val prompts = CopyOnWriteArrayList<Int>()
        val agent = createAgent<Unit> {
            model = asked
            maxRetries = 0
            systemPrompt { _, state -> "Be brief.".also { prompts += state.step } }
            tools { write("first") { block(); "first done" } }
        }

        assertIs<CancellationException>(cancelled { agent.invoke("go", Unit) })

        assertEquals(listOf(0), prompts.toList())
        assertEquals(1, asked.requests.size)
    }

    @Test
    fun `an answer an afterModel hook sends back after the cancel is not asked for again`() {
        val asked = FakeModel.scripted("bad", "good")
        val agent = agent(asked) {
            maxReasks = 1
            middleware {
                afterModel { state ->
                    if (state.messages.filterIsInstance<Message.Assistant>().last().text == "bad") {
                        block()
                        reask("say good")
                    }
                    state
                }
            }
        }

        assertStopped(cancelled { agent.invoke("go", Unit) }, asked, ran = emptyList())
    }

    @Test
    fun `an answer that came after the cancel is not saved`() {
        val asked = FakeModel { block(); ModelResponse(Message.Assistant("late")) }
        val memory = InMemoryCheckpointer()
        val agent = createAgent<Unit> {
            model = asked
            maxRetries = 0
            checkpointer = memory
        }

        assertIs<CancellationException>(cancelled { agent.invoke("go", Unit, conversationId = "c1") })

        assertEquals(emptyList(), runBlocking { memory.load("c1") })
    }

    @Test
    fun `an answer whose last hook blocked through the cancel is not saved`() {
        val asked = model(FakeStep.reply("done"))
        val memory = InMemoryCheckpointer()
        val agent = createAgent<Unit> {
            model = asked
            checkpointer = memory
            middleware { afterModel { state -> state.also { block() } } }
        }

        assertIs<CancellationException>(cancelled { agent.invoke("go", Unit, conversationId = "c1") })

        assertEquals(emptyList(), runBlocking { memory.load("c1") })
    }

    @Test
    fun `hooks are told that a run whose answer came after the cancel was cancelled`() {
        val asked = FakeModel { block(); ModelResponse(Message.Assistant("late")) }

        assertStopped(cancelled { agent(asked).invoke("go", Unit) }, asked, ran = emptyList())
    }

    /** How the rule of each tool of [ruled] answers, and what its approver is told; both note the tool in [rules]. */
    private val rules = CopyOnWriteArrayList<String>()
    private var asks: suspend (String) -> Boolean = { false }
    private var tells: (String) -> String = { "$it needs a person" }

    /** An agent of a turn with writes `first`, `second` and `third`, each with a rule; [counting] rules see the earlier calls. */
    private fun ruled(chatModel: ChatModel, counting: Boolean = false, allow: suspend (String) -> ToolDecision = { ToolDecision.Allow }): Agent<Unit> =
        createAgent<Unit> {
            model = chatModel
            maxRetries = 0
            toolCallTimeout = callLimit
            executionStore = store
            middleware { use(Observer()) }
            tools {
                for (name in listOf("first", "second", "third")) {
                    writeTool<NoInput>(
                        name, "Writes", allow = { _, _ -> checked += name; allow(name) }, idempotencyKey = { _, _ -> "$name-7" },
                        approval = if (counting) {
                            requireApproval(
                                principal = { _, _ -> "ana" }, tenant = { _, _ -> "acme" }, domainVersion = { _, _ -> "v1" },
                                approvers = { _, by -> by == "boss" }, expiresIn = 30.minutes,
                                because = { _, _ -> rules += "because $name"; tells(name) },
                                onlyWhen = { _, _, _ -> rules += name; asks(name) },
                            )
                        } else {
                            requireApproval(
                                principal = { _, _ -> "ana" }, tenant = { _, _ -> "acme" }, domainVersion = { _, _ -> "v1" },
                                approvers = { _, by -> by == "boss" }, expiresIn = 30.minutes,
                                onlyWhen = { _, _ -> rules += name; asks(name) },
                            )
                        },
                        timeout = ownLimit,
                    ) { _, _, _ ->
                        ran += name
                        "$name done"
                    }
                }
            }
        }

    /** A turn cancelled while the rule of its write [at] is in [rule] asks no other rule, runs nothing and can go on. */
    private fun assertRuleStops(at: String = "first", rule: suspend () -> Boolean) {
        val asked = model()
        val reached = if (at == "first") listOf("first") else listOf("first", "second")
        asks = { name -> if (name == at) rule() else false }

        assertStopped(cancelled { ruled(asked).start("go", Unit, "r1", owner = owner) }, asked, ran = emptyList())

        assertEquals(reached, rules.toList(), "rules that were asked")
        assertEquals(reached, checked.toList(), "allow checks that ran")
        val kept = runBlocking { store.loadRun("r1")!! }
        assertEquals(RunStatus.Running, kept.run.status)
        assertEquals(emptyList(), kept.approvals)
        assertEquals(emptyList(), kept.steps)
        asks = { false }
        assertIs<Turn.Completed>(runBlocking { ruled(asked).resume("r1", Unit, owner) })
        assertEquals(listOf("first", "second"), ran.toList())
    }

    @Test
    fun `a turn cancelled while a rule waits asks no other rule and starts no write`() =
        assertRuleStops { entered.complete(Unit); awaitCancellation() }

    @Test
    fun `a turn cancelled while a rule blocks asks no other rule and starts no write`() = assertRuleStops { block(); false }

    @Test
    fun `a turn cancelled while a rule blocks requests no approval though it asks for a person`() = assertRuleStops { block(); true }

    @Test
    fun `a turn cancelled while its last rule blocks requests no approval and starts no write`() {
        assertRuleStops(at = "second") { block(); true }
    }

    @Test
    fun `a rule that turns the cancellation into an exception of its own is followed by no other`() = assertRuleStops {
        entered.complete(Unit)
        try {
            awaitCancellation()
        } catch (e: CancellationException) {
            throw IllegalStateException("the limit service did not answer", e)
        }
    }

    @Test
    fun `an allow check that blocked and denied is followed by no rule`() {
        val asked = model()
        val agent = ruled(asked) { name -> if (name == "first") ToolDecision.Deny("closed").also { block() } else ToolDecision.Allow }

        assertStopped(cancelled { agent.start("go", Unit, "r1", owner = owner) }, asked, ran = emptyList())

        assertEquals(emptyList(), rules.toList())
        assertEquals(listOf("first"), checked.toList())
    }

    @Test
    fun `an allow check that blocked and denied a call for a person is followed by no other`() {
        val asked = model(FakeStep.toolCalls(FakeStep.toolCall("shut"), FakeStep.toolCall("open")), FakeStep.reply("done"))
        val agent = agent(asked, stored = true) {
            tools {
                approvedWrite("shut", allow = { checked += "shut"; block(); ToolDecision.Deny("closed") }) { "shut done" }
                approvedWrite("open", allow = { checked += "open"; ToolDecision.Allow }) { "open done" }
            }
        }

        assertStopped(cancelled { agent.start("go", Unit, "r1", owner = owner) }, asked, ran = emptyList())

        assertEquals(listOf("shut"), checked.toList())
        assertEquals(emptyList(), runBlocking { store.loadRun("r1")!! }.approvals)
    }

    @Test
    fun `a resume cancelled while it asks a counting rule again asks no other and starts no write`() {
        val asked = model(FakeStep.toolCalls(FakeStep.toolCall("first"), FakeStep.toolCall("second"), FakeStep.toolCall("third")), FakeStep.reply("done"))
        asks = { it == "first" }
        val waiting = runBlocking { assertIs<Turn.AwaitingApproval>(ruled(asked, counting = true).start("go", Unit, "r1", owner = owner)) }
        val approved = ApprovalDecision.approve(waiting.approvals.single().approvalId, by = "boss")
        assertEquals(listOf("first", "second", "third", "because first"), rules.toList())
        rules.clear()
        asks = { false.also { block() } }

        assertStopped(cancelled { ruled(asked, counting = true).resume("r1", Unit, owner, approved) }, asked, ran = emptyList())

        assertEquals(listOf("second"), rules.toList())
        asks = { false }
        assertIs<Turn.Completed>(runBlocking { ruled(asked, counting = true).resume("r1", Unit, owner) })
        assertEquals(listOf("first", "second", "third"), ran.toList())
    }

    @Test
    fun `a turn cancelled while the reason of one approval is told tells no other`() {
        val asked = model()
        asks = { true }
        tells = { "$it needs a person".also { block() } }

        assertStopped(cancelled { ruled(asked, counting = true).start("go", Unit, "r1", owner = owner) }, asked, ran = emptyList())

        assertEquals(listOf("first", "second", "because first"), rules.toList())
    }

    /** A turn whose first write is recorded as its caller leaves reaches a limit of [limit] at its fourth counted call. */
    private fun assertCountedOnce(limit: () -> AgentMiddleware<Unit>, approved: Boolean = false, again: String, left: List<String>) {
        val asked = model(twoWrites, FakeStep.toolCall(again), FakeStep.toolCall(again), FakeStep.reply("done"))
        fun limited() = agent(asked, stored = true, approved = approved) { middleware { use(limit()) } }
        val decisions = if (!approved) emptyList() else runBlocking {
            val waiting = assertIs<Turn.AwaitingApproval>(limited().start("go", Unit, "r1", owner = owner))
            listOf(ApprovalDecision.approve(waiting.approvals.single().approvalId, by = "boss"))
        }

        val thrown = cancelled {
            if (approved) limited().resume("r1", Unit, owner, *decisions.toTypedArray()) else limited().start("go", Unit, "r1", owner = owner)
        }

        assertStopped(thrown, asked)
        assertFirstRecorded("r1")
        assertFailsWith<LimitExceededException> { runBlocking { limited().resume("r1", Unit, owner) } }
        assertEquals(left, ran.toList())
    }

    @Test
    fun `a write recorded as completed after the cancel counts once against a limit on all calls`() =
        assertCountedOnce({ toolCallLimitMiddleware(3) }, again = "first", left = listOf("first", "second", "first"))

    @Test
    fun `a write recorded as completed after the cancel counts once against its own tool's limit`() =
        assertCountedOnce({ toolCallLimitMiddleware("first", 2) }, again = "first", left = listOf("first", "second", "first"))

    @Test
    fun `an approved write recorded as completed after the cancel counts once against a limit`() =
        assertCountedOnce({ toolCallLimitMiddleware(3) }, approved = true, again = "second", left = listOf("first", "second", "second"))

    /** A turn whose answer came after its caller left counts that answer's tokens when it is resumed. */
    private fun assertLateAnswerCounted(configure: AgentBuilder<Unit>.() -> Unit) {
        val asked = FakeModel { block(); ModelResponse(Message.Assistant("late"), Usage(50, 7)) }
        val agent = agent(asked, stored = true, configure = configure)

        assertStopped(cancelled { agent.start("go", Unit, "r1", owner = owner) }, asked, ran = emptyList())

        val result = assertIs<Turn.Completed>(runBlocking { agent.resume("r1", Unit, owner) }).result
        assertEquals(100 to 14, result.usage.inputTokens to result.usage.outputTokens)
        assertEquals(2, result.providerAttempts)
    }

    @Test
    fun `a resumed turn counts what an answer that came after the cancel used`() = assertLateAnswerCounted {}

    @Test
    fun `a resumed turn counts what an answer that came after the cancel used against its budget`() =
        assertLateAnswerCounted { middleware { use(budgetMiddleware(maxTokens = 10_000)) } }

    @Serializable
    private class Typed(val answer: String)

    @Test
    fun `a typed answer that came after the cancel is not repaired`() {
        val asked = FakeModel { block(); ModelResponse(Message.Assistant("not json")) }

        assertStopped(cancelled { agent(asked).invokeStructured<Typed>("go", context = Unit) }, asked, ran = emptyList())
    }
}

/** The same under a `toolCallTimeout`: a bound that was not reached changes nothing of what a cancelled run does. */
class BlockingCancelToolCallTimeoutTest : BlockingCancelTest() {
    override val callLimit: Duration get() = 1.minutes
}

/** The same with a timeout of each write tool's own. */
class BlockingCancelToolTimeoutTest : BlockingCancelTest() {
    override val ownLimit: Duration get() = 1.minutes
}
