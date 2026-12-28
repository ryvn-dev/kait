@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class RunToolCallTest {
    private val written = RunToolCall("run-1", StepKey("tool-call:0:0", 0), "pay", writes = true, ToolCallOutcome.Completed, handlerCalled = true)
        .withToolCallId("c1").withIdempotencyKey("pay:1")
    private val searched = RunToolCall("run-1", StepKey("tool-call:0:1", 0), "search", writes = false, ToolCallOutcome.Failed, handlerCalled = true)

    private val notChecked = WriteOutcome.Unknown("pay:1", UnknownWhy.NoCheck, since = null, leaseUntil = null)

    private fun result(vararg calls: RunToolCall, recorded: Boolean = true): AgentResult =
        AgentResult("done", emptyList(), Usage(), FinishReason.Stop).withToolCalls(calls.toList()).withAllToolCallsRecorded(recorded)

    @Test
    fun `RunToolCall keeps value semantics and each with function changes one field`() {
        val base = written.withOutcome(ToolCallOutcome.Unknown).withChildRunId("run-1/0/0")
        assertValueContract(
            base,
            same = RunToolCall("run-1", StepKey("tool-call:0:0", 0), "pay", true, ToolCallOutcome.Unknown, true)
                .withToolCallId("c1").withIdempotencyKey("pay:1").withChildRunId("run-1/0/0"),
            variants = mapOf(
                "runId" to base.withRunId("run-2"),
                "step" to base.withStep(StepKey("tool-call:0:0", 1)),
                "toolName" to base.withToolName("refund"),
                "writes" to base.withWrites(false),
                "outcome" to base.withOutcome(ToolCallOutcome.Completed),
                "handlerCalled" to base.withHandlerCalled(false),
                "toolCallId" to base.withToolCallId(null),
                "idempotencyKey" to base.withIdempotencyKey("pay:2"),
                "childRunId" to base.withChildRunId(null),
                "content" to base.withContent(ToolContent("paid")),
                "fullLength" to base.withFullLength(30_000),
                "fullText" to base.withFullText("paid in full"),
                "unknown" to base.withUnknown(notChecked),
            ),
        )
    }

    @Test
    fun `a call says why its outcome is unknown only while it is`() {
        val open = written.withOutcome(ToolCallOutcome.Unknown).withUnknown(notChecked)

        assertEquals(notChecked, open.unknown)
        assertEquals(null, open.withOutcome(ToolCallOutcome.Completed).unknown)
        assertEquals(null, written.withUnknown(notChecked).unknown)
    }

    @Test
    fun `a result nobody recorded calls for lists none, and says so`() {
        val result = AgentResult("done", emptyList(), Usage(), FinishReason.Stop)

        assertEquals(emptyList(), result.toolCalls)
        assertFalse(result.allToolCallsRecorded)
        assertFalse(result.allWritesCompleted)
    }

    @Test
    fun `all writes completed when the last call of every tool and key did, in its handler`() {
        val failed = written.withOutcome(ToolCallOutcome.Failed)
        val other = written.withIdempotencyKey("pay:2")

        assertTrue(result(written).allWritesCompleted)
        assertTrue(result(searched, written, other).allWritesCompleted, "a read says nothing of the writes")
        assertTrue(result(failed, written).allWritesCompleted, "the same key again")
        assertFalse(result(written, failed).allWritesCompleted, "the last one decides")
        assertFalse(result(failed, other).allWritesCompleted, "another key is another write")
        assertFalse(result(failed.withToolName("refund"), written).allWritesCompleted, "another tool is another write")
    }

    @Test
    fun `no answer is given where one write did not complete or nobody knows`() {
        assertFalse(result().allWritesCompleted, "no call")
        assertFalse(result(searched).allWritesCompleted, "no write")
        for (outcome in ToolCallOutcome.entries - ToolCallOutcome.Completed) {
            assertFalse(result(written, written.withIdempotencyKey("pay:2").withOutcome(outcome)).allWritesCompleted, outcome.name)
        }
        assertFalse(result(written.withHandlerCalled(false)).allWritesCompleted, "a middleware answered it")
        assertFalse(result(written, written.withIdempotencyKey(null)).allWritesCompleted, "a write without a key")
        assertFalse(result(written.withChildRunId("run-1/0/0")).allWritesCompleted, "a child's writes are in its own run")
        assertFalse(result(written, recorded = false).allWritesCompleted, "older calls are not recorded")
    }

    @Test
    fun `an exception carries the calls of the run that ended with it, and those of the outermost run`() {
        val failure = ProviderException(500, "down")
        assertEquals(emptyList(), failure.toolCalls)
        assertFalse(failure.allToolCallsRecorded)

        assertSame(failure, Failing.with(failure, listOf(searched), recorded = false))
        assertEquals(listOf(searched), failure.toolCalls)
        assertFalse(failure.allToolCallsRecorded)

        Failing.with(failure, listOf(written), recorded = true)
        assertEquals(listOf(written), failure.toolCalls)
        assertTrue(failure.allToolCallsRecorded)

        val other = IllegalStateException("no list on this one")
        assertSame(other, Failing.with(other, listOf(written), recorded = true))
    }

    @Test
    fun `an exception with calls is still serialized, without them`() {
        val failure = Failing.with(ProviderException(500, "down"), listOf(written), recorded = true)
        val bytes = ByteArrayOutputStream().also { ObjectOutputStream(it).writeObject(failure) }.toByteArray()

        val read = ObjectInputStream(ByteArrayInputStream(bytes)).readObject() as ProviderException

        assertEquals(failure.message, read.message)
        assertEquals(emptyList(), read.toolCalls)
        assertFalse(read.allToolCallsRecorded)
    }

    /** A runtime as far as [failedRun] goes. */
    private object Failing : Agent<Unit>() {
        fun <E : Throwable> with(error: E, toolCalls: List<RunToolCall>, recorded: Boolean): E = failedRun(error, toolCalls, recorded)

        override val calls: AgentCalls<Unit> get() = throw UnsupportedOperationException()
        override suspend fun invoke(message: String, context: Unit, conversationId: String?) = throw UnsupportedOperationException()
        override fun stream(message: String, context: Unit, conversationId: String?) = throw UnsupportedOperationException()
    }
}
