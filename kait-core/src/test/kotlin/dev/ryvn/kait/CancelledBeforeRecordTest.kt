@file:OptIn(ExperimentalKaitApi::class, ExperimentalCoroutinesApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** A cancellation that arrives after a write's handler ended and before that end is recorded takes nothing from what is known. */
class CancelledBeforeRecordTest {
    @Serializable
    private data class Payment(val order: String)

    /** What a store of the application throws: no type the runtime knows. */
    private class DriverFailure : RuntimeException("the database was restarted")

    /** [kept], in which the call or event named [slow] takes [takes], when the run's limit expires, or [fails]. */
    private class SlowStore(
        private val kept: InMemoryExecutionStore,
        private val slow: String,
        private val takes: Duration = 1.seconds,
        private val fails: Boolean = false,
    ) : ExecutionStore by kept, RunLeases, RunRecords {
        /** Completed once the call or event named [slow] is under way. */
        val storing = CompletableDeferred<Unit>()

        private suspend fun slowly(name: String) {
            if (name != slow) return
            storing.complete(Unit)
            if (fails) throw DriverFailure()
            delay(takes)
        }

        override suspend fun completeStep(runId: String, step: StepKey, result: JsonElement, expectedVersion: Long): Long {
            slowly("the step's end")
            return kept.completeStep(runId, step, result, expectedVersion)
        }

        override suspend fun failStep(runId: String, step: StepKey, error: JsonElement, expectedVersion: Long): Long {
            slowly("the step's end")
            return kept.failStep(runId, step, error, expectedVersion)
        }

        override suspend fun appendRunEvent(runId: String, eventId: String, event: JsonObject) {
            fun data(key: String) = event.getValue("data").jsonObject[key]?.jsonPrimitive?.contentOrNull
            when (event.getValue("kind").jsonPrimitive.content) {
                "attempt.completed" -> if (data("target") == "tool") slowly("the attempt's end")
                "tool.moved" -> if (data("from") == "Executing") slowly("the call's end")
            }
            kept.appendRunEvent(runId, eventId, event)
        }

        override suspend fun <T> withRunLease(runId: String, block: suspend () -> T): T = kept.withRunLease(runId, block)

        override suspend fun checkRunLease(runId: String) = kept.checkRunLease(runId)

        override suspend fun runRecord(runId: String): JsonObject = kept.runRecord(runId)
    }

    private val step = StepKey("tool-call:0:0", 0)
    private val owner = TurnOwner(principal = "ana", tenant = "acme")
    private val memory = InMemoryExecutionStore()
    private val payments = AtomicInteger()
    private val read = CopyOnWriteArrayList<String>()

    private fun agent(
        store: ExecutionStore,
        approval: Boolean = false,
        limit: Duration? = null,
        refused: Boolean = false,
        afterHandler: Duration = Duration.ZERO,
    ): Agent<Unit> = createAgent<Unit> {
        model = FakeModel { request ->
            val output = request.messages.filterIsInstance<Message.ToolOutput>().lastOrNull()
            if (output == null) {
                ModelResponse(Message.Assistant("", listOf(ToolCall("c1", "pay", buildJsonObject { put("order", "order-7") }))))
            } else {
                read += output.text
                ModelResponse(Message.Assistant("done"))
            }
        }
        maxRetries = 0
        timeout = limit
        executionStore = store
        middleware { wrapToolCall { request, handler -> handler(request).also { delay(afterHandler) } } }
        tools {
            val pay: suspend (Payment, Unit, String) -> String = { payment, _, _ ->
                payments.incrementAndGet()
                if (refused) throw ToolException("pay", "the card was refused")
                "paid ${payment.order}"
            }
            if (approval) {
                writeTool<Payment>(
                    "pay", "Pays an order.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { _, _ -> "pay-7" },
                    approval = requireApproval(
                        principal = { _, _ -> "ana" }, tenant = { _, _ -> "acme" }, domainVersion = { _, _ -> "order@1" },
                        approvers = { _, by -> by == "boss" }, expiresIn = 30.minutes,
                    ),
                    handler = pay,
                )
            } else {
                writeTool<Payment>(
                    "pay", "Pays an order.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { _, _ -> "pay-7" }, handler = pay,
                )
            }
        }
    }

    private suspend fun recorded(runId: String): List<String> =
        memory.runRecord(runId).getValue("events").jsonArray.map { it.jsonObject }
            .filter { it.getValue("kind").jsonPrimitive.content == "tool.moved" }
            .mapNotNull { (it["outcome"] as? JsonPrimitive)?.contentOrNull }

    /** The events of turn [runId] on [cut]: from its start, or from the approval of its write, asked by an agent without a limit. */
    private suspend fun stream(cut: Agent<Unit>, runId: String, approval: Boolean): Flow<TurnEvent> {
        if (!approval) return cut.streamTurn("go", Unit, runId, owner = owner)
        val waiting = assertIs<Turn.AwaitingApproval>(agent(memory, approval = true).start("go", Unit, runId, owner = owner))
        return cut.streamResume(runId, Unit, owner, ApprovalDecision.approve(waiting.approvals.single().approvalId, by = "boss"))
    }

    /** Runs turn [runId] into its limit, checks that everyone was told how the write ended, and resumes it. */
    private suspend fun cutOff(runId: String, approval: Boolean, refused: Boolean, cut: Agent<Unit>) {
        val name = "$runId, approval: $approval"
        val finished = mutableListOf<ToolCallOutcome>()
        val thrown = runCatching {
            stream(cut, runId, approval).collect { event ->
                ((event as? TurnEvent.Progress)?.event as? AgentEvent.ToolFinished)?.let { finished += it.outcome }
            }
        }.exceptionOrNull()
        val outcome = if (refused) ToolCallOutcome.Failed else ToolCallOutcome.Completed

        assertIs<KaitTimeoutException>(thrown, "$name: $thrown")
        assertTrue("unknown" !in thrown.message!!, "$name: ${thrown.message}")
        val record = memory.loadRun(runId)!!.stepRecord(step)
        if (refused) assertIs<StepRecord.Failed>(record, name) else assertIs<StepRecord.Completed>(record, name)
        assertEquals(listOf(outcome.name), recorded(runId), name)
        assertEquals(listOf(outcome), finished, name)

        assertIs<Turn.Completed>(agent(memory, approval).resume(runId, Unit, owner), name)
        val text = read.last()
        assertTrue(if (refused) "the card was refused" in text else "paid order-7" in text, "$name: $text")
    }

    @Test
    fun `a limit that expires while a write's end is recorded leaves the end recorded`() = runTest {
        var turns = 0
        for (slow in listOf("the attempt's end", "the call's end", "the step's end")) {
            for (approval in listOf(false, true)) {
                cutOff("$slow $approval", approval, refused = false, agent(SlowStore(memory, slow), approval, limit = 500.milliseconds))
                assertEquals(++turns, payments.get(), slow)
            }
        }
    }

    @Test
    fun `a limit that expires while a write's definite failure is recorded leaves the failure recorded`() = runTest {
        for (slow in listOf("the call's end", "the step's end")) {
            for (approval in listOf(false, true)) {
                val cut = agent(SlowStore(memory, slow), approval, limit = 500.milliseconds, refused = true)
                cutOff("$slow $approval", approval, refused = true, cut)
            }
        }
    }

    @Test
    fun `a limit that expires in a middleware after a write's handler returned leaves its end recorded`() = runTest {
        for (approval in listOf(false, true)) {
            cutOff("after $approval", approval, refused = false, agent(memory, approval, limit = 500.milliseconds, afterHandler = 1.seconds))
        }
    }

    @Test
    fun `a write whose end cannot be recorded is named by the run's timeout`() = runTest {
        for (approval in listOf(false, true)) {
            val runId = "lost $approval"
            val cut = agent(SlowStore(memory, "the step's end", takes = 1.hours), approval, limit = 500.milliseconds)
            val thrown = assertFailsWith<KaitTimeoutException> { stream(cut, runId, approval).collect() }

            assertTrue("the end of tool 'pay' was being recorded" in thrown.message!!, thrown.message)
            assertTrue("tool 'pay' with idempotency key 'pay-7', in step '${step.id}'" in thrown.message!!, thrown.message)
            assertEquals(step, memory.loadRun(runId)!!.outcomeUnknown.single().step, runId)
        }
    }

    /** What turn [runId] on [cut] throws, once everyone was told that its write, whose end is not recorded, is unknown. */
    private suspend fun lost(runId: String, approval: Boolean, cut: Agent<Unit>): Throwable {
        val finished = mutableListOf<ToolCallOutcome>()
        val thrown = runCatching {
            stream(cut, runId, approval).collect { event ->
                ((event as? TurnEvent.Progress)?.event as? AgentEvent.ToolFinished)?.let { finished += it.outcome }
            }
        }.exceptionOrNull()

        assertEquals(listOf(ToolCallOutcome.Unknown), finished, runId)
        assertEquals(step, memory.loadRun(runId)!!.outcomeUnknown.single().step, runId)
        val record = memory.runRecord(runId).getValue("summary").jsonObject
        assertEquals(1, record.getValue("uncertain").jsonArray.size, "$runId: $record")
        val ran = payments.get()
        assertFailsWith<ExecutionConflictException>(runId) { agent(memory, approval).resume(runId, Unit, owner) }
        assertEquals(ran, payments.get(), runId)
        memory.reconcileCompleted(runId, step, "paid order-7")
        return assertIs<Throwable>(thrown, runId)
    }

    /** Every write of these tests: named by what the store does not take, asked about or not, and returning or refused. */
    private suspend fun eachWrite(vararg slow: String, check: suspend (name: String, slow: String, approval: Boolean, refused: Boolean) -> Unit) {
        for (event in slow) for (approval in listOf(false, true)) for (refused in listOf(false, true)) {
            // A failed attempt is recorded on a failure path, which never takes the failure's place.
            if (event == "the attempt's end" && refused) continue
            check("$event, approval: $approval, refused: $refused", event, approval, refused)
        }
    }

    @Test
    fun `a write whose step the store does not close before the limit is unknown to everyone`() = runTest {
        eachWrite("the step's end") { runId, slow, approval, refused ->
            val cut = agent(SlowStore(memory, slow, takes = 1.hours), approval, limit = 500.milliseconds, refused = refused)

            val thrown = assertIs<KaitTimeoutException>(lost(runId, approval, cut), runId)

            assertTrue("the end of tool 'pay' was being recorded" in thrown.message!!, "$runId: ${thrown.message}")
            assertTrue("tool 'pay' with idempotency key 'pay-7', in step '${step.id}'" in thrown.message!!, "$runId: ${thrown.message}")
        }
    }

    @Test
    fun `a write whose step the store fails to close is unknown to everyone`() = runTest {
        eachWrite("the step's end") { runId, slow, approval, refused ->
            assertIs<DriverFailure>(lost(runId, approval, agent(SlowStore(memory, slow, fails = true), approval, refused = refused)), runId)
        }
    }

    @Test
    fun `a write whose step is closed keeps its end when the run's record does not take it, and the run stops`() = runTest {
        for (fails in listOf(false, true)) eachWrite("the attempt's end", "the call's end") { name, slow, approval, refused ->
            val runId = "$name, fails: $fails"
            val store = SlowStore(memory, slow, takes = 1.hours, fails = fails)
            val finished = mutableListOf<ToolCallOutcome>()
            val thrown = runCatching {
                stream(agent(store, approval, limit = 500.milliseconds, refused = refused), runId, approval).collect { event ->
                    ((event as? TurnEvent.Progress)?.event as? AgentEvent.ToolFinished)?.let { finished += it.outcome }
                }
            }.exceptionOrNull()

            if (fails) assertIs<DriverFailure>(thrown, runId) else assertTrue("unknown" !in assertIs<KaitTimeoutException>(thrown, runId).message!!, "$runId: $thrown")
            assertEquals(listOf(if (refused) ToolCallOutcome.Failed else ToolCallOutcome.Completed), finished, runId)
            assertEquals(emptyList(), recorded(runId), runId)
            assertEquals(emptyList(), memory.runRecord(runId).getValue("summary").jsonObject.getValue("uncertain").jsonArray.toList(), runId)
            val ran = payments.get()
            assertIs<Turn.Completed>(agent(memory, approval).resume(runId, Unit, owner), runId)
            assertEquals(ran, payments.get(), runId)
            assertTrue((if (refused) "the card was refused" else "paid order-7") in read.last(), "$runId: ${read.last()}")
        }
    }

    @Test
    fun `a collector that fails on the write's last event leaves its end recorded`() = runTest {
        for (approval in listOf(false, true)) {
            val runId = "collector $approval"
            assertFailsWith<IllegalStateException> {
                stream(agent(SlowStore(memory, "the step's end"), approval), runId, approval).collect { event ->
                    check((event as? TurnEvent.Progress)?.event !is AgentEvent.ToolFinished) { "the page is gone" }
                }
            }

            assertIs<StepRecord.Completed>(memory.loadRun(runId)!!.stepRecord(step), runId)
        }
    }

    @Test
    fun `a caller that cancels while a write's end is being stored gets its cancellation after that end was stored`() = runTest {
        eachWrite("the attempt's end", "the call's end", "the step's end") { runId, slow, approval, refused ->
            val store = SlowStore(memory, slow)
            val cut = agent(store, approval, refused = refused)
            var thrown: Throwable? = null
            var storedByThen: StepRecord? = null
            val caller = launch {
                try {
                    stream(cut, runId, approval).collect()
                } catch (e: Throwable) {
                    thrown = e
                    storedByThen = withContext(NonCancellable) { memory.loadRun(runId)!!.stepRecord(step) }
                    throw e
                }
            }
            store.storing.await()
            if (slow == "the step's end") assertIs<StepRecord.Started>(memory.loadRun(runId)!!.stepRecord(step), runId)
            if (slow == "the call's end") assertEquals(emptyList(), recorded(runId), runId)

            caller.cancel(CancellationException("the user left"))
            caller.join()

            assertEquals("the user left", assertIs<CancellationException>(thrown, "$runId: $thrown").message, runId)
            if (refused) assertIs<StepRecord.Failed>(storedByThen, runId) else assertIs<StepRecord.Completed>(storedByThen, runId)
            assertEquals(listOf(if (refused) "Failed" else "Completed"), recorded(runId), runId)
            val ran = payments.get()
            assertIs<Turn.Completed>(agent(memory, approval).resume(runId, Unit, owner), runId)
            assertEquals(ran, payments.get(), "$runId: the payment was made again")
            assertTrue((if (refused) "the card was refused" else "paid order-7") in read.last(), "$runId: ${read.last()}")
        }
        assertEquals(10, payments.get())
    }

    @Test
    fun `a limit that expires while a durable step's end is recorded leaves the end recorded`() = runTest {
        val booked = AtomicInteger()
        suspend fun book(store: ExecutionStore) = agent(memory).runScope(store, "trip", Unit) {
            durableStep<String>("book", 1, boundTo = "order-7") { booked.incrementAndGet(); "booked" }
        }

        assertFailsWith<TimeoutCancellationException> { withTimeout(500.milliseconds) { book(SlowStore(memory, "the step's end")) } }

        assertIs<StepRecord.Completed>(memory.loadRun("trip")!!.stepRecord(StepKey("book", 1)))
        assertEquals("booked", book(memory))
        assertEquals(1, booked.get())
    }
}
