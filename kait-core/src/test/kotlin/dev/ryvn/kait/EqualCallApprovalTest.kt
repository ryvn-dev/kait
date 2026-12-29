@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Two calls of one reply with the same tool and the same arguments are two approvals, and a decision on one says nothing of the other. */
class EqualCallApprovalTest {
    private val store = InMemoryExecutionStore(clock = TestClock(at("10:00")))
    private val desk = TurnDesk()
    private val alice = Customer("alice")

    private fun texts(messages: List<Message>): List<String> = messages.filterIsInstance<Message.ToolOutput>().map { it.text }

    /** Starts turn [runId], whose reply asks twice for one booking under [ids], and returns the two approvals it waits for. */
    private suspend fun askedTwice(script: TurnScript, runId: String, ids: List<String>): List<PendingApproval> {
        val paused = assertIs<Turn.AwaitingApproval>(
            desk.agent(script.model(), store).start("Book it twice", context = alice, runId = runId, owner = aliceOwner), runId,
        )
        assertEquals(ids, paused.approvals.map { it.toolCallId }, runId)
        assertEquals(List(2) { bookingArguments("hotel-1", 200) }, paused.approvals.map { it.arguments }, runId)
        assertEquals(2, paused.approvals.map { it.approvalId }.toSet().size, runId)
        return paused.approvals
    }

    private fun approve(pending: PendingApproval) = ApprovalDecision.approve(pending.approvalId, by = "manager-bob")

    private fun reject(pending: PendingApproval) = ApprovalDecision.reject(pending.approvalId, by = "manager-bob", message = "One is enough")

    /** Checks that call [approved] of the finished turn [runId] booked, once, and that the other one alone was rejected. */
    private suspend fun assertOneBooked(done: Turn.Completed, runId: String, asked: List<PendingApproval>, approved: Int, script: TurnScript) {
        assertEquals(listOf("book hotel-1"), desk.ops, runId)
        val outputs = done.result.messages.filterIsInstance<Message.ToolOutput>()
        assertEquals(asked.map { it.toolCallId }, outputs.map { it.toolCallId }, runId)
        val booked = outputs[approved]
        val refused = outputs[1 - approved]
        assertEquals("booked hotel-1 for 200", booked.text, runId)
        assertFalse(booked.isError, runId)
        assertTrue(refused.isError && "One is enough" in refused.text, "$runId: ${refused.text}")
        assertEquals(texts(done.result.messages), texts(script.requests.last().messages), "$runId: the model read other results")
        val run = store.loadRun(runId)!!
        assertIs<StepRecord.Completed>(run.stepRecord(asked[approved].binding.step), runId)
        assertIs<StepRecord.Failed>(run.stepRecord(asked[1 - approved].binding.step), runId)
    }

    @Test
    fun `of two equal calls the approved one runs once and only the other reads the rejection`() = runBlocking {
        for (ids in listOf(listOf("c1", "c2"), listOf("c1", "c1"))) for (approved in 0..1) {
            val runId = "${ids.joinToString("-")}-$approved"
            desk.ops.clear()
            val script = TurnScript(calls(book(ids[0]), book(ids[1])))
            val asked = askedTwice(script, runId, ids)

            val decisions = asked.mapIndexed { index, pending -> if (index == approved) approve(pending) else reject(pending) }
            val done = assertIs<Turn.Completed>(
                desk.agent(script.model(), store).resume(runId, alice, aliceOwner, *decisions.toTypedArray()), runId,
            )

            assertOneBooked(done, runId, asked, approved, script)
        }
    }

    @Test
    fun `a decision on one of two equal calls leaves the other waiting and runs nothing yet`() = runBlocking {
        for (ids in listOf(listOf("c1", "c2"), listOf("c1", "c1"))) for (approved in 0..1) for (approvedFirst in listOf(true, false)) {
            val runId = "${ids.joinToString("-")}-$approved-$approvedFirst"
            desk.ops.clear()
            val script = TurnScript(calls(book(ids[0]), book(ids[1])))
            val asked = askedTwice(script, runId, ids)
            val decided = if (approvedFirst) asked[approved] else asked[1 - approved]
            val open = asked.single { it !== decided }
            val verdict = { pending: PendingApproval -> if (pending === asked[approved]) approve(pending) else reject(pending) }

            val half = assertIs<Turn.AwaitingApproval>(
                desk.agent(script.model(), store).resume(runId, alice, aliceOwner, verdict(decided)), runId,
            )
            assertEquals(listOf(open.approvalId), half.approvals.map { it.approvalId }, runId)
            assertEquals(emptyList(), desk.ops, runId)
            assertEquals(1, script.requests.size, runId)
            val done = assertIs<Turn.Completed>(desk.agent(script.model(), store).resume(runId, alice, aliceOwner, verdict(open)), runId)

            assertOneBooked(done, runId, asked, approved, script)
        }
    }
}
