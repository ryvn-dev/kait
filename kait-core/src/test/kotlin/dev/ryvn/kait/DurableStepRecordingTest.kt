@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.boundToHash
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.durableStepIntent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@Serializable
private data class Booking(val reference: String)

@Serializable
private data class PayInput(val id: String)

private class PaymentDeclined(order: String) : IllegalStateException("payment for $order declined")

class DurableStepRecordingTest {
    private fun agent() = createAgent { model = FakeModel.scripted("x") }

    private val book = StepKey("book", 1)

    private suspend fun startedStep(store: InMemoryExecutionStore, runId: String): Long {
        val created = store.saveRun(runId, RunStatus.Running, JsonObject(emptyMap()), RunSnapshot.NO_VERSION)
        return store.startStep(runId, book, durableStepIntent(book.id, book.version, boundToHash(JsonPrimitive(book.id))), created)
    }

    private fun envelope(result: JsonElement): JsonObject = buildJsonObject {
        put("v", 1)
        put("result", result)
    }

    @Test
    fun `an unknown write outcome thrown in a durable step leaves the step started`() = runTest {
        val store = InMemoryExecutionStore()
        val unknown = UnknownToolOutcomeException("pay", "run-u:pay")
        val thrown = assertFailsWith<UnknownToolOutcomeException> {
            agent().runScope(store, "run-u") {
                durableStep<String>("pay", 1, boundTo = "pay") { throw unknown }
            }
        }
        assertSame(unknown, thrown)
        assertTrue(store.loadRun("run-u")!!.stepRecord(StepKey("pay", 1)) is StepRecord.Started)

        var runs = 0
        val resumed = assertFailsWith<ExecutionConflictException> {
            agent().runScope(store, "run-u") {
                durableStep<String>("pay", 1, boundTo = "pay") { runs++; "second" }
            }
        }
        assertEquals(0, runs)
        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, resumed.reason)
        assertEquals(RunOutcome.UnknownOutcome, resumed.outcome)
        val message = resumed.message!!
        assertTrue("Do not retry it under a new step id or version" in message, message)
        assertFalse("to try again" in message, message)
    }

    @Test
    fun `an unknown write outcome a nested invoke throws under throwOnToolError leaves the durable step started`() = runTest {
        val store = InMemoryExecutionStore()
        val payments = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("pay", buildJsonObject { put("id", "o-1") }),
                FakeStep.reply("paid"),
            )
            throwOnToolError = true
            tools {
                writeTool<PayInput>("pay", "Pay an order", allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite) { _, _, _ ->
                    throw IOException("connection reset after the charge was sent")
                }
            }
        }
        val thrown = assertFailsWith<UnknownToolOutcomeException> {
            agent().runScope(store, "run-n") {
                durableStep<String>("pay", 1, boundTo = "pay") { payments.invoke("pay order o-1").text }
            }
        }
        assertEquals("KAIT-E123", thrown.code)
        assertTrue(store.loadRun("run-n")!!.stepRecord(StepKey("pay", 1)) is StepRecord.Started)
    }

    @Test
    fun `a result recorded by hand in the envelope resumes the step without running it`() = runTest {
        val store = InMemoryExecutionStore()
        val version = startedStep(store, "run-r")
        store.completeStep("run-r", book, envelope(buildJsonObject { put("reference", "H-42") }), version)
        var runs = 0
        val booking = agent().runScope(store, "run-r") {
            durableStep<Booking>("book", 1, boundTo = "book") { runs++; Booking("again") }
        }
        assertEquals(Booking("H-42"), booking)
        assertEquals(0, runs)
    }

    @Test
    fun `a recorded result durableStep cannot decode fails with KAIT-E132 and never runs the block`() = runTest {
        val unreadable = listOf(
            JsonPrimitive("H-42"),
            buildJsonObject { put("reference", "H-42") },
            buildJsonObject { put("v", 2); put("result", buildJsonObject { put("reference", "H-42") }) },
            envelope(buildJsonObject { put("ref", "H-42") }),
            envelope(JsonPrimitive("H-42")),
        )
        unreadable.forEachIndexed { index, payload ->
            val store = InMemoryExecutionStore()
            val runId = "run-$index"
            val version = startedStep(store, runId)
            store.completeStep(runId, book, payload, version)
            var runs = 0
            val failure = assertFailsWith<KaitConfigurationException>(payload.toString()) {
                agent().runScope(store, runId) {
                    durableStep<Booking>("book", 1, boundTo = "book") { runs++; Booking("again") }
                }
            }
            assertEquals("KAIT-E132", failure.code, payload.toString())
            assertEquals(RunOutcome.ConfigurationError, failure.outcome)
            assertEquals(0, runs, payload.toString())
            val message = failure.message!!
            assertTrue("""{"v":1,"result":""" in message, message)
            assertTrue("'book' version 1 of run '$runId'" in message, message)
            assertTrue(store.loadRun(runId)!!.stepRecord(book) is StepRecord.Completed)
        }
    }

    @Test
    fun `a decode failure keeps the serializer error as the cause`() = runTest {
        val store = InMemoryExecutionStore()
        val version = startedStep(store, "run-c")
        store.completeStep("run-c", book, envelope(JsonPrimitive("H-42")), version)
        val failure = assertFailsWith<KaitConfigurationException> {
            agent().runScope(store, "run-c") { durableStep<Booking>("book", 1, boundTo = "book") { Booking("again") } }
        }
        assertEquals("KAIT-E132", failure.code)
        assertNotNull(failure.cause)
    }

    @Test
    fun `a failure recorded by hand in any shape is rethrown as the recorded failure`() = runTest {
        val shapes = mapOf(
            JsonPrimitive("card declined") to "card declined",
            buildJsonObject { put("v", 1); put("type", "Declined"); put("message", "card declined") } to "card declined",
            buildJsonObject { put("reason", "card declined") } to """{"reason":"card declined"}""",
        )
        shapes.entries.forEachIndexed { index, (payload, recorded) ->
            val store = InMemoryExecutionStore()
            val runId = "run-f$index"
            val version = startedStep(store, runId)
            store.failStep(runId, book, payload, version)
            var runs = 0
            val failure = assertFailsWith<DurableStepFailedException>(payload.toString()) {
                agent().runScope(store, runId) {
                    durableStep<Booking>("book", 1, boundTo = "book") { runs++; Booking("again") }
                }
            }
            assertEquals("KAIT-E127", failure.code)
            assertEquals(recorded, failure.recordedMessage)
            assertEquals(0, runs)
        }
    }

    @Test
    fun `a store failure while recording a block failure keeps the block failure and suppresses the store failure`() = runTest {
        val store = InMemoryExecutionStore()
        val declined = PaymentDeclined("o-7")
        val thrown = assertFailsWith<PaymentDeclined> {
            agent().runScope(store, "run-s") {
                durableStep<String>("pay", 1, boundTo = "pay") {
                    val current = store.loadRun("run-s")!!.run
                    store.saveRun("run-s", RunStatus.Running, current.state, current.version)
                    throw declined
                }
            }
        }
        assertSame(declined, thrown)
        val suppressed = thrown.suppressed.single()
        assertTrue(suppressed is ExecutionConflictException, suppressed.toString())
        assertEquals(ExecutionConflictReason.StaleVersion, suppressed.reason)
        assertTrue(store.loadRun("run-s")!!.stepRecord(StepKey("pay", 1)) is StepRecord.Started)
    }

    @Test
    fun `a block that throws is recorded failed and the failure says its effect is unknown`() = runTest {
        val store = InMemoryExecutionStore()
        var runs = 0
        assertFailsWith<IOException> {
            agent().runScope(store, "run-t") {
                durableStep<String>("charge", 1, boundTo = "charge") { runs++; throw IOException("read timed out after the charge was sent") }
            }
        }
        assertIs<StepRecord.Failed>(store.loadRun("run-t")!!.stepRecord(StepKey("charge", 1)))
        val failure = assertFailsWith<DurableStepFailedException> {
            agent().runScope(store, "run-t") { durableStep<String>("charge", 1, boundTo = "charge") { runs++; "charged" } }
        }
        assertEquals(1, runs)
        val message = failure.message!!
        assertTrue("java.io.IOException" in message, message)
        assertFalse("read timed out after the charge was sent" in message, message)
        assertTrue("does not know whether its effect happened" in message, message)
        assertTrue("check the other system" in message, message)
        assertFalse("new step id" in message, message)
        assertFalse("version to try again" in message, message)
        val conflict = assertFailsWith<ExecutionConflictException> {
            store.completeStep("run-t", StepKey("charge", 1), envelope(JsonPrimitive("charged")), store.loadRun("run-t")!!.run.version)
        }
        assertEquals(ExecutionConflictReason.StepFailed, conflict.reason)
        assertFalse("new step id" in conflict.message!!, conflict.message)
        assertTrue("check the other system" in conflict.message!!, conflict.message)
    }

    @Test
    fun `a result its serializer cannot encode fails with KAIT-E132 and leaves the step started`() = runTest {
        val store = InMemoryExecutionStore()
        var effects = 0
        val failure = assertFailsWith<KaitConfigurationException> {
            agent().runScope(store, "run-e") { durableStep<Double>("price", 1, boundTo = "price") { effects++; Double.NaN } }
        }
        assertEquals("KAIT-E132", failure.code)
        assertIs<SerializationException>(failure.cause)
        val message = failure.message!!
        assertTrue("'price' version 1 of run 'run-e'" in message, message)
        assertTrue("cannot encode" in message, message)
        assertFalse("new step id" in message, message)
        assertIs<StepRecord.Started>(store.loadRun("run-e")!!.stepRecord(StepKey("price", 1)))
        val resumed = assertFailsWith<ExecutionConflictException> {
            agent().runScope(store, "run-e") { durableStep<Double>("price", 1, boundTo = "price") { effects++; 1.0 } }
        }
        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, resumed.reason)
        assertEquals(1, effects)
    }

    @Test
    fun `an unknown tool result returned from a durable step leaves it started`() = runTest {
        val store = InMemoryExecutionStore()
        var charges = 0
        val agent = createAgent {
            model = FakeModel.scripted("x")
            tools {
                writeTool<PayInput>("pay", "Pay an order", allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite) { _, _, _ ->
                    charges++
                    throw IOException("connection reset after the charge was sent")
                }
            }
        }
        val pay = ToolCall("c1", "pay", buildJsonObject { put("id", "o-1") })
        var outcome: ToolCallOutcome? = null
        val first = assertFailsWith<UnknownToolOutcomeException> {
            agent.runScope(store, "run-k") {
                durableStep<String>("pay", 1, boundTo = "pay") {
                    tools.call(pay, step = 0, index = 0).outcome.also { outcome = it }.name
                }
            }
        }
        assertEquals(ToolCallOutcome.Unknown, outcome)
        assertEquals("run-k:pay@1:0:0", first.intentId)
        assertIs<StepRecord.Started>(store.loadRun("run-k")!!.stepRecord(StepKey("pay", 1)))
        val resumed = assertFailsWith<ExecutionConflictException> {
            agent.runScope(store, "run-k") {
                durableStep<String>("pay", 1, boundTo = "pay") { tools.call(pay, step = 0, index = 0).outcome.name }
            }
        }
        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, resumed.reason)
        assertEquals(1, charges)
    }
}
