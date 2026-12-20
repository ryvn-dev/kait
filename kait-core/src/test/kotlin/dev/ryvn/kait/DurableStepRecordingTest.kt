@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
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
        return store.startStep(runId, book, buildJsonObject { put("step", book.id); put("version", book.version) }, created)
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
                durableStep<String>("pay", 1) { throw unknown }
            }
        }
        assertSame(unknown, thrown)
        assertTrue(store.loadRun("run-u")!!.stepRecord(StepKey("pay", 1)) is StepRecord.Started)

        var runs = 0
        val resumed = assertFailsWith<ExecutionConflictException> {
            agent().runScope(store, "run-u") {
                durableStep<String>("pay", 1) { runs++; "second" }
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
    fun `a write with an unknown outcome inside a nested invoke leaves the durable step started`() = runTest {
        val store = InMemoryExecutionStore()
        val payments = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("pay", buildJsonObject { put("id", "o-1") }),
                FakeStep.reply("paid"),
            )
            throwOnToolError = true
            tools {
                writeTool<PayInput>("pay", "Pay an order", allow = { _, _ -> ToolDecision.Allow }) { _, _, _ ->
                    throw IOException("connection reset after the charge was sent")
                }
            }
        }
        val thrown = assertFailsWith<UnknownToolOutcomeException> {
            agent().runScope(store, "run-n") {
                durableStep<String>("pay", 1) { payments.invoke("pay order o-1").text }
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
            durableStep<Booking>("book", 1) { runs++; Booking("again") }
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
                    durableStep<Booking>("book", 1) { runs++; Booking("again") }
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
            agent().runScope(store, "run-c") { durableStep<Booking>("book", 1) { Booking("again") } }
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
                    durableStep<Booking>("book", 1) { runs++; Booking("again") }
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
                durableStep<String>("pay", 1) {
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
}
