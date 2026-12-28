@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.finishRun
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.runStop
import dev.ryvn.kait.core.stopRun
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a run does once someone asked it to stop, and what `stopRun` and `runStop` say of it. */
class StopRunTest {
    private val desk = ErrandDesk()
    private val clock = TestClock(Instant.parse("2027-03-01T09:00:00Z"))
    private val changing = ChangingStore(InMemoryExecutionStore(clock = clock))
    private val kept = changing.inner
    private val pay = StepKey("pay", 1)

    private suspend fun status(runId: String = "r1") = kept.loadRun(runId)?.run?.status

    private suspend fun next(runId: String = "r1") =
        kept.runRecord(runId).getValue("summary").jsonObject.getValue("next").jsonPrimitive.content

    private suspend fun refusal(block: suspend () -> Unit) =
        assertFailsWith<ExecutionConflictException> { block() }.reason

    /** The keys of the calls the model asked for whose handlers did not run. */
    private fun left(): List<StepKey> = desk.asked.distinct().filter { it.second !in desk.ran }.map { it.first }

    /** Asks for a stop before change [at] of a whole turn; null when the turn has fewer changes. */
    private suspend fun stoppedBefore(at: Int, resumable: Boolean): Turn? {
        var ran = -1
        var requests = -1
        var started = emptySet<StepKey>()
        changing.before = { number, _ ->
            if (number == at) {
                kept.stopRun("r1", by = "ada", reason = "wrong customer", resumable = resumable)
                ran = desk.ran.size
                requests = desk.requests.size
                started = kept.loadRun("r1")!!.outcomeUnknown.map { it.step }.toSet()
            }
        }
        val turn = desk.agent(changing.store).start("go", Unit, "r1", owner = deskOwner)
        if (ran < 0) return null
        val begun = desk.ran.drop(ran)
        assertNothingNewBegan(begun.size, desk.requests.size - requests, changing.changes[at - 1], at)
        assertEquals(emptyList(), begun.filter { it in ErrandDesk.WRITES && desk.stepOf(it) !in started }, "started after change $at")
        return turn
    }

    private fun eachChange(check: suspend StopRunTest.(at: Int) -> Boolean) = runTest {
        var at = 2
        while (StopRunTest().check(at)) at++
        assertTrue(at > 15, "only ${at - 2} changes were stopped at")
    }

    @Test
    fun `a stop asked before any stored change of a turn starts nothing more, finishes it and lists what it did`() = eachChange { at ->
        val turn = stoppedBefore(at, resumable = false) ?: return@eachChange false

        assertEquals(RunStatus.Finished, status())
        val stop = assertNotNull(kept.runStop("r1"))
        assertTrue(stop.stopped)
        assertEquals(desk.wrote(), itemsOf(stop.completedWrites))
        assertEquals(emptyList(), stop.unknownWrites)
        if (turn is Turn.Completed) {
            assertEquals(ErrandDesk.ALL, desk.ran)
            assertFalse(stop.request.seen, "a turn that had its answer did not stop")
        } else {
            assertTrue(assertIs<Turn.Stopped>(turn).request.seen)
            assertEquals(left(), stop.notStarted.map { it.step }, "before change $at")
            assertEquals(stop.request, turn.request)
            assertNotNull(stop.seenAtStep)
        }
        assertTrue(stop.notStarted.none { it.handlerCalled || it.outcome != ToolCallOutcome.Rejected })
        true
    }

    @Test
    fun `a resumable stop asked before any stored change rests the turn, and a resume runs the rest once`() = eachChange { at ->
        val turn = stoppedBefore(at, resumable = true) ?: return@eachChange false
        changing.before = { _, _ -> }
        if (turn is Turn.Completed) return@eachChange true

        assertEquals("ada" to "wrong customer", assertIs<Turn.Stopped>(turn).request.let { it.by to it.reason })
        assertEquals(RunStatus.Waiting, status())
        assertEquals("resume", next())
        val stop = assertNotNull(kept.runStop("r1"))
        assertTrue(stop.stopped && stop.request.seen && stop.request.resumable)
        assertEquals(desk.wrote(), itemsOf(stop.completedWrites))
        assertEquals(left(), stop.notStarted.map { it.step }, "before change $at")

        val resumed = assertIs<Turn.Completed>(desk.agent(changing.store).resume("r1", Unit, deskOwner))

        assertEquals("done", resumed.result.text)
        assertEquals(ErrandDesk.ALL, desk.ran)
        assertEquals(emptyList(), kept.runStop("r1")!!.notStarted)
        true
    }

    @Test
    fun `a stop while a write's handler runs lets it end, records that, and starts nothing after it`() = runTest {
        for (resumable in listOf(false, true)) {
            val desk = ErrandDesk()
            val store = InMemoryExecutionStore()
            var asked: Any? = null
            desk.during = { item ->
                if (item == "b") {
                    val stop = store.stopRun("r1", by = "ada", resumable = resumable)
                    assertFalse(stop.stopped)
                    assertNull(stop.seenAtStep)
                    assertFalse(stop.request.seen)
                    assertEquals(listOf("b"), itemsOf(stop.unknownWrites))
                    asked = stop.request.id
                }
            }

            val turn = assertIs<Turn.Stopped>(desk.agent(store).start("go", Unit, "r1", owner = deskOwner))

            assertEquals(asked, turn.request.id)
            assertEquals(listOf("a", "b"), desk.ran)
            assertIs<StepRecord.Completed>(store.loadRun("r1")!!.stepRecord(StepKey("tool-call:0:1", 0)))
            val stop = store.runStop("r1")!!
            assertTrue(stop.stopped)
            assertEquals(0, stop.seenAtStep)
            assertEquals(listOf("b"), itemsOf(stop.completedWrites))
            assertEquals(emptyList(), stop.unknownWrites)
            assertEquals(listOf(StepKey("tool-call:0:2", 0)), stop.notStarted.map { it.step })
        }
    }

    @Test
    fun `a stop while a read's handler runs keeps its result, and the resumed turn does not read again`() = runTest {
        desk.during = { item -> if (item == "a") kept.stopRun("r1", by = "ada", resumable = true) }

        assertIs<Turn.Stopped>(desk.agent(kept).start("go", Unit, "r1", owner = deskOwner))
        desk.during = {}
        assertIs<Turn.Completed>(desk.agent(kept).resume("r1", Unit, deskOwner))

        assertEquals(ErrandDesk.ALL, desk.ran)
    }

    @Test
    fun `a stop while the model answers or fails is come to before the next attempt or call`() = runTest {
        for (fails in listOf(false, true)) {
            val store = InMemoryExecutionStore()
            val attempts = AtomicInteger()
            val agent = createAgent {
                model = FakeModel { _ ->
                    attempts.incrementAndGet()
                    store.stopRun("r1", by = "ada", resumable = true)
                    if (fails) throw ProviderException(503, "busy")
                    ModelResponse(Message.Assistant("", listOf(ToolCall("c1", "look", kotlinx.serialization.json.JsonObject(emptyMap())))))
                }
                executionStore = store
                maxRetries = 3
                tools { readTool<Unit>("look", "Look") { _ -> error("a call started after the stop") } }
            }

            assertIs<Turn.Stopped>(agent.start("go", Unit, "r1", owner = deskOwner))

            assertEquals(1, attempts.get())
            assertEquals(RunStatus.Waiting, store.loadRun("r1")!!.run.status)
        }
    }

    @Test
    fun `a stop to finish over a write whose outcome is unknown leaves the turn open, and finishes it once that is reconciled`() = runTest {
        desk.during = { item ->
            if (item == "c") {
                kept.stopRun("r1", by = "ada")
                throw IOException("reset")
            }
        }
        val open = StepKey("tool-call:0:2", 0)

        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, refusal { desk.agent(kept).start("go", Unit, "r1", owner = deskOwner) })

        assertEquals(RunStatus.Running, status())
        assertEquals("wait", next())
        clock.set(clock.instant() + Duration.ofHours(1))
        assertEquals("reconcile", next())
        val stop = kept.runStop("r1")!!
        assertTrue(stop.stopped && stop.request.seen)
        assertEquals(listOf("b"), itemsOf(stop.completedWrites))
        assertEquals(listOf("c"), itemsOf(stop.unknownWrites))
        assertEquals(open, stop.unknownWrites.single().step)
        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, refusal { desk.agent(kept).resume("r1", Unit, deskOwner) })

        kept.reconcileCompleted("r1", open, "wrote c")
        val asked = desk.requests.size
        assertIs<Turn.Stopped>(desk.agent(kept).resume("r1", Unit, deskOwner))

        assertEquals(asked, desk.requests.size)
        assertEquals(RunStatus.Finished, status())
        assertEquals(listOf("b", "c"), itemsOf(kept.runStop("r1")!!.completedWrites))
    }

    @Test
    fun `a run whose process is gone is not stopped until a resume comes to the request, which starts nothing`() = runTest {
        for (resumable in listOf(false, true)) {
            val desk = ErrandDesk()
            val store = InMemoryExecutionStore()
            val changing = ChangingStore(store)
            var gone = false
            changing.before = { _, change ->
                gone = gone || change == "startStep"
                if (gone) throw OutOfMemoryError("the process is gone")
            }
            assertFailsWith<OutOfMemoryError> { desk.agent(changing.store).start("go", Unit, "r1", owner = deskOwner) }

            assertFalse(store.stopRun("r1", by = "ada", resumable = resumable).stopped)
            val asked = desk.requests.size
            assertIs<Turn.Stopped>(desk.agent(store).resume("r1", Unit, deskOwner))

            assertEquals(asked, desk.requests.size)
            assertEquals(emptyList(), desk.wrote())
            assertTrue(store.runStop("r1")!!.stopped)
            assertEquals(if (resumable) RunStatus.Waiting else RunStatus.Finished, store.loadRun("r1")!!.run.status)
        }
    }

    @Test
    fun `asking twice keeps the first request, a request to finish replaces it, and a resumed turn can be stopped again`() = runTest {
        desk.during = { item ->
            if (item == "b") {
                val first = kept.stopRun("r1", by = "ada", resumable = true).request
                assertEquals(first, kept.stopRun("r1", by = "bob", reason = "me too", resumable = true).request)
            }
        }
        val first = assertIs<Turn.Stopped>(desk.agent(kept).start("go", Unit, "r1", owner = deskOwner)).request
        desk.during = { item -> if (item == "c") kept.stopRun("r1", by = "bob", resumable = true) }

        val second = assertIs<Turn.Stopped>(desk.agent(kept).resume("r1", Unit, deskOwner)).request

        assertEquals("bob", second.by)
        assertNotEquals(first.id, second.id)
        assertEquals(listOf("a", "b", "c"), desk.ran)
        desk.during = { item ->
            if (item == "d") {
                kept.stopRun("r1", by = "ada", resumable = true)
                kept.stopRun("r1", by = "eve")
            }
        }
        val last = assertIs<Turn.Stopped>(desk.agent(kept).resume("r1", Unit, deskOwner)).request

        assertEquals("eve", last.by)
        assertFalse(last.resumable)
        assertEquals(RunStatus.Finished, status())
        assertEquals(listOf("a", "b", "c", "d"), desk.ran)
        assertEquals(last, kept.stopRun("r1", by = "late").request)
        assertEquals(4, kindsOf(kept.eventsOf("r1")).count { it == "run.stopRequested" })
    }

    @Test
    fun `a resting turn that is asked to finish is finished at once, and its rest never runs`() = runTest {
        desk.during = { item -> if (item == "b") kept.stopRun("r1", by = "ada", resumable = true) }
        assertIs<Turn.Stopped>(desk.agent(kept).start("go", Unit, "r1", owner = deskOwner))

        val stop = kept.stopRun("r1", by = "eve")

        assertTrue(stop.stopped && stop.request.seen)
        assertEquals(RunStatus.Finished, status())
        assertEquals(listOf(StepKey("tool-call:0:2", 0)), stop.notStarted.map { it.step })
        assertEquals(ExecutionConflictReason.RunFinished, refusal { desk.agent(kept).resume("r1", Unit, deskOwner) })
        assertEquals(listOf("a", "b"), desk.ran)
    }

    @Test
    fun `a yes given before a stop to finish never runs`() = runTest {
        val agent = desk.agent(kept, needsPerson = setOf("c"))
        val asked = assertIs<Turn.AwaitingApproval>(agent.start("go", Unit, "r1", owner = deskOwner)).approvals.single()
        agent.decide("r1", deskOwner, ApprovalDecision.approve(asked.approvalId, by = "manager"))

        val stop = kept.stopRun("r1", by = "ada")

        assertTrue(stop.stopped && stop.request.seen)
        assertEquals(RunStatus.Finished, status())
        assertEquals(ExecutionConflictReason.RunFinished, refusal { agent.resume("r1", Unit, deskOwner) })
        assertFalse("c" in desk.ran)
        assertEquals(setOf("b", "c") - desk.wrote().toSet(), desk.asked.filter { a -> a.first in stop.notStarted.map { it.step } }.map { it.second }.toSet())
    }

    @Test
    fun `a turn that waits for a person has a resumable stop behind it at once, and goes on with the answer`() = runTest {
        val agent = desk.agent(kept, needsPerson = setOf("c"))
        val asked = assertIs<Turn.AwaitingApproval>(agent.start("go", Unit, "r1", owner = deskOwner)).approvals.single()

        val stop = kept.stopRun("r1", by = "ada", resumable = true)

        assertTrue(stop.stopped && stop.request.seen)
        assertEquals(0, stop.seenAtStep)
        assertEquals(asked.approvalId, assertIs<Turn.AwaitingApproval>(agent.resume("r1", Unit, deskOwner)).approvals.single().approvalId)
        assertIs<Turn.Completed>(agent.resume("r1", Unit, deskOwner, ApprovalDecision.approve(asked.approvalId, by = "manager")))
        assertEquals(ErrandDesk.ALL.toSet(), desk.ran.toSet())
        assertEquals(ErrandDesk.ALL.size, desk.ran.size)
    }

    @Test
    fun `a stop asked before any stored change of a turn that pauses for a person ends it instead of leaving it to wait`() = eachChange { at ->
        changing.before = { number, _ -> if (number == at) kept.stopRun("r1", by = "ada") }

        val turn = desk.agent(changing.store, needsPerson = setOf("c")).start("go", Unit, "r1", owner = deskOwner)

        if (changing.changes.size < at) return@eachChange false
        if (turn is Turn.AwaitingApproval) {
            // The turn waits already and gives its lease up only after this change, so the stop could not finish it yet.
            assertEquals("run.returned", changing.changes[at - 1])
            assertEquals(RunStatus.Waiting, status())
            assertTrue(kept.stopRun("r1", by = "ada").stopped)
        } else {
            assertTrue(assertIs<Turn.Stopped>(turn).request.seen)
        }
        assertEquals(RunStatus.Finished, status())
        assertFalse("c" in desk.ran)
        true
    }

    @Test
    fun `a stop that meets a turn that just came to wait outlasts its lease and finishes it`() = runBlocking {
        val asked = CompletableDeferred<Unit>()
        val stopping = async(Dispatchers.Default) { asked.await(); kept.stopRun("r1", by = "ada") }
        changing.before = { _, change -> if (change == "run.returned") { asked.complete(Unit); Thread.sleep(50) } }

        assertIs<Turn.AwaitingApproval>(desk.agent(changing.store, needsPerson = setOf("c")).start("go", Unit, "r1", owner = deskOwner))

        assertTrue(stopping.await().stopped)
        assertEquals(RunStatus.Finished, status())
    }

    @Test
    fun `middleware that answers a refused call or model attempt itself does not take the turn past the stop`() = runTest {
        for (atModel in listOf(false, true)) {
            val desk = ErrandDesk()
            val store = InMemoryExecutionStore()
            val answered = AtomicInteger()
            desk.during = { item -> if (item == if (atModel) "c" else "b") store.stopRun("r1", by = "ada", resumable = true) }
            val agent = desk.agent(store) {
                middleware {
                    wrapToolCall { call, handler ->
                        try {
                            handler(call)
                        } catch (e: ExecutionConflictException) {
                            answered.incrementAndGet()
                            ToolResult(call.call.id, "made up")
                        }
                    }
                    wrapModelCall { request, handler ->
                        try {
                            handler(request)
                        } catch (e: ExecutionConflictException) {
                            answered.incrementAndGet()
                            ModelResponse(Message.Assistant("made up"))
                        }
                    }
                }
            }

            assertIs<Turn.Stopped>(agent.start("go", Unit, "r1", owner = deskOwner))

            assertEquals(if (atModel) listOf("a", "b", "c") else listOf("a", "b"), desk.ran)
            assertEquals(1, desk.requests.size)
            desk.during = {}
            assertEquals("done", assertIs<Turn.Completed>(agent.resume("r1", Unit, deskOwner)).result.text)
        }
    }

    @Test
    fun `who asked and why are in the request and in no event and no model request`() = runTest {
        desk.during = { item -> if (item == "b") kept.stopRun("r1", by = "ada-lovelace", reason = "wrong customer", resumable = true) }
        assertIs<Turn.Stopped>(desk.agent(kept).start("go", Unit, "r1", owner = deskOwner))
        assertIs<Turn.Completed>(desk.agent(kept).resume("r1", Unit, deskOwner))

        val events = kept.eventsOf("r1")

        assertEquals("resumable", events.single { kindsOf(listOf(it)) == listOf("run.stopRequested") }.getValue("ending").jsonPrimitive.content)
        for (secret in listOf("ada-lovelace", "wrong customer")) {
            assertFalse(secret in events.toString())
            assertFalse(secret in desk.requests.toString())
        }
        assertEquals("ada-lovelace" to "wrong customer", kept.runStop("r1")!!.request.let { it.by to it.reason })
    }

    @Test
    fun `a run nobody asked to stop has no answer, a finished one and an unknown one are refused, and a store without requests says so`() = runTest {
        assertIs<Turn.Completed>(desk.agent(kept).start("go", Unit, "r1", owner = deskOwner))

        assertNull(kept.runStop("r1"))
        assertNull(kept.runStop("r2"))
        assertEquals(ExecutionConflictReason.RunFinished, refusal { kept.stopRun("r1", by = "ada") })
        assertEquals(ExecutionConflictReason.RunNotFound, refusal { kept.stopRun("r2", by = "ada") })
        assertFailsWith<IllegalArgumentException> { kept.stopRun("r1", by = " ") }
        val wrapped = object : ExecutionStore by kept {}
        for (call in listOf<suspend () -> Unit>({ wrapped.stopRun("r1", by = "ada") }, { wrapped.runStop("r1") })) {
            val refused = assertFailsWith<KaitConfigurationException> { call() }
            assertEquals("KAIT-E252", refused.code)
            assertContains(refused.message!!, "RunStops by inner")
        }
    }

    @Test
    fun `an agent over a wrapper that hides requests starts no write after one and leaves the turn open`() = runTest {
        desk.during = { item -> if (item == "a") kept.stopRun("r1", by = "ada") }
        val hiding = object : RunLeases by kept {}

        assertEquals(ExecutionConflictReason.StopRequested, refusal { desk.agent(hiding).start("go", Unit, "r1", owner = deskOwner) })

        assertEquals(listOf("a"), desk.ran)
        assertEquals(RunStatus.Running, status())
        assertIs<Turn.Stopped>(desk.agent(kept).resume("r1", Unit, deskOwner))
        assertEquals(RunStatus.Finished, status())
    }

    @Test
    fun `a run scope that was asked to stop starts no later step, and its application decides what follows`() = runTest {
        val agent = createAgent { model = FakeModel.scripted("unused") }
        val ran = CopyOnWriteArrayList<String>()
        val refused = agent.runScope(kept, "s1") {
            durableStep<String>("pay", 1, boundTo = "order-7") {
                kept.stopRun("s1", by = "ada")
                "paid".also { ran += it }
            }
            val write = refusal { durableStep<String>("ship", 1, boundTo = "order-7") { "shipped".also { ran += it } } }
            val read = refusal { readStep<String>("track", 1, boundTo = "order-7") { "tracked".also { ran += it } } }
            assertEquals("paid", durableStep<String>("pay", 1, boundTo = "order-7") { error("ran twice") })
            listOf(write, read)
        }

        assertEquals(List(2) { ExecutionConflictReason.StopRequested }, refused)
        assertEquals(listOf("paid"), ran)
        assertEquals(RunStatus.Running, status("s1"))
        kept.finishRun("s1")
        val stop = kept.runStop("s1")!!
        assertTrue(stop.stopped)
        assertNull(stop.seenAtStep)
        assertIs<StepRecord.Completed>(kept.loadRun("s1")!!.stepRecord(pay))
    }

    @Test
    fun `a run scope that came to a resumable stop rests, and the next scope of the run goes on`() = runTest {
        val agent = createAgent { model = FakeModel.scripted("unused") }
        val ran = CopyOnWriteArrayList<String>()
        suspend fun order(stopping: Boolean) = agent.runScope(kept, "s1") {
            durableStep<String>("pay", 1, boundTo = "order-7") {
                if (stopping) kept.stopRun("s1", by = "ada", resumable = true)
                "paid".also { ran += it }
            }
            durableStep<String>("ship", 1, boundTo = "order-7") { "shipped".also { ran += it } }
        }

        assertEquals(ExecutionConflictReason.StopRequested, refusal { order(stopping = true) })
        assertEquals(RunStatus.Waiting, status("s1"))
        assertTrue(kept.runStop("s1")!!.let { it.stopped && it.request.seen })

        assertEquals("shipped", order(stopping = false))
        assertEquals(listOf("paid", "shipped"), ran)
    }
}
