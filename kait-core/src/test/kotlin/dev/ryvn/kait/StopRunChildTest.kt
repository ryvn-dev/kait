@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.childRunId
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.runStop
import dev.ryvn.kait.core.stopRun
import kotlinx.coroutines.test.runTest
import java.io.IOException
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A stop asked of a turn that hands work to a child agent, of the child alone, and while the child begins. */
class StopRunChildTest {
    private val alice = Customer("alice")
    private val child = childRunId("r1", 0, 0)
    private val reserve = StepKey("tool-call:0:0", 0)
    private val shop = Shop()
    private val clock = TestClock(Instant.parse("2027-03-01T09:00:00Z"))
    private val changing = ChangingStore(InMemoryExecutionStore(clock = clock))
    private val kept = changing.inner

    private fun parent(over: ExecutionStore = changing.store, approval: Boolean = false) = shop.parent(over, shop.child(over, approval))

    private suspend fun status(runId: String) = kept.loadRun(runId)?.run?.status

    private suspend fun refusal(block: suspend () -> Unit) = assertFailsWith<ExecutionConflictException> { block() }.reason

    /** Runs a turn that is asked to stop by [ask] before stored change [at]; null when it has fewer changes. */
    private suspend fun stoppedBefore(at: Int, ask: suspend () -> Unit): Turn? {
        var before: Pair<Int, Int>? = null
        fun done() = shop.reserved.size to shop.parentRequests.get() + shop.childRequests.get()
        changing.before = { number, _ ->
            if (number == at) {
                ask()
                before = done()
            }
        }
        val turn = parent().start("Reserve", alice, "r1", owner = aliceOwner)
        val (reserved, requests) = before ?: return null
        assertNothingNewBegan(done().first - reserved, done().second - requests, changing.changes[at - 1], at)
        changing.before = { _, _ -> }
        return turn
    }

    private fun eachChange(atLeast: Int = 14, check: suspend StopRunChildTest.(at: Int) -> Boolean) = runTest {
        var at = 2
        while (StopRunChildTest().check(at)) at++
        assertTrue(at - 2 >= atLeast, "only ${at - 2} changes were stopped at")
    }

    @Test
    fun `a stop asked of the parent before any stored change ends both runs, and lists the child's write`() = eachChange { at ->
        val turn = stoppedBefore(at) { kept.stopRun("r1", by = "ada") } ?: return@eachChange false

        assertEquals(RunStatus.Finished, status("r1"))
        assertTrue(status(child) in setOf(null, RunStatus.Finished), "the child is open after the stop before change $at")
        val stop = assertNotNull(kept.runStop("r1"))
        assertTrue(stop.stopped)
        assertEquals(shop.reserved.size, stop.completedWrites.count { it.runId == child })
        assertEquals(emptyList(), stop.unknownWrites)
        if (turn !is Turn.Completed) assertIs<Turn.Stopped>(turn)
        true
    }

    @Test
    fun `a resumable stop asked of the parent before any stored change rests both, and a resume reserves once`() = eachChange { at ->
        val turn = stoppedBefore(at) { kept.stopRun("r1", by = "ada", resumable = true) } ?: return@eachChange false
        if (turn is Turn.Completed) return@eachChange true

        assertTrue(assertIs<Turn.Stopped>(turn).request.resumable)
        assertEquals(RunStatus.Waiting, status("r1"))
        assertFalse(status(child) == RunStatus.Running, "the child is at work after the stop before change $at")
        assertTrue(kept.runStop("r1")!!.stopped)

        val resumed = assertIs<Turn.Completed>(parent().resume("r1", alice, aliceOwner))

        assertEquals("parent got: reserved the lamp", resumed.result.text)
        assertEquals(listOf("lamp"), shop.reserved)
        true
    }

    @Test
    fun `a child that begins while its parent alone has the request finds it there`() = eachChange(atLeast = 10) { at ->
        // As one who asked just before the parent created its child: the request is on the parent and nowhere below.
        var created = false
        val turn = stoppedBefore(at) {
            created = kept.loadRun(child) != null
            kept.requestStop("r1", by = "ada", resumable = true)
        }
        if (created) return@eachChange false

        assertIs<Turn.Stopped>(turn)
        assertEquals(RunStatus.Waiting, status("r1"))
        assertEquals(0, shop.childRequests.get(), "the child asked its model after the stop before change $at")
        true
    }

    @Test
    fun `a stop while the child's handler runs lets it end, and a later resume of a finished turn is refused`() = runTest {
        shop.onReserve = {
            val stop = kept.stopRun("r1", by = "ada")
            assertFalse(stop.stopped)
            assertEquals(listOf(child to reserve), stop.unknownWrites.filter { it.runId == child }.map { it.runId to it.step })
        }

        assertIs<Turn.Stopped>(parent().start("Reserve", alice, "r1", owner = aliceOwner))

        assertEquals(listOf("lamp"), shop.reserved)
        val stop = kept.runStop("r1")!!
        assertTrue(stop.stopped)
        assertEquals(listOf(child to reserve), stop.completedWrites.filter { it.runId == child }.map { it.runId to it.step })
        assertEquals(ExecutionConflictReason.RunFinished, refusal { parent().resume("r1", alice, aliceOwner) })
    }

    @Test
    fun `a child's write without a known outcome keeps both runs open until it is reconciled`() = runTest {
        shop.onReserve = {
            kept.stopRun("r1", by = "ada")
            throw IOException("reset")
        }

        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, refusal { parent().start("Reserve", alice, "r1", owner = aliceOwner) })

        assertEquals(RunStatus.Running to RunStatus.Running, status("r1") to status(child))
        val stop = kept.runStop("r1")!!
        assertTrue(stop.stopped)
        assertEquals(listOf(child to reserve), stop.unknownWrites.filter { it.runId == child }.map { it.runId to it.step })
        clock.set(clock.instant() + Duration.ofHours(1))
        kept.withRunLease(child) { kept.reconcileCompleted(child, reserve, "the lamp") }
        val asked = shop.parentRequests.get() + shop.childRequests.get()
        assertIs<Turn.Stopped>(parent().resume("r1", alice, aliceOwner))

        assertEquals(asked, shop.parentRequests.get() + shop.childRequests.get())
        assertEquals(RunStatus.Finished to RunStatus.Finished, status("r1") to status(child))
    }

    @Test
    fun `a resumable stop asked of the child alone rests its parent with it`() = runTest {
        shop.onReserve = { kept.stopRun(child, by = "ada", resumable = true) }

        val turn = assertIs<Turn.Stopped>(parent().start("Reserve", alice, "r1", owner = aliceOwner))

        assertEquals("ada", turn.request.by)
        assertEquals(RunStatus.Waiting to RunStatus.Waiting, status("r1") to status(child))
        assertNull(kept.runStop("r1"))
        shop.onReserve = {}
        assertEquals("parent got: reserved the lamp", assertIs<Turn.Completed>(parent().resume("r1", alice, aliceOwner)).result.text)
        assertEquals(listOf("lamp"), shop.reserved)
    }

    @Test
    fun `a stop to finish asked of the child alone ends the child, and the parent's model is told that its task has not`() = runTest {
        shop.onReserve = { kept.stopRun(child, by = "ada", reason = "wrong customer") }

        val done = assertIs<Turn.Completed>(parent().start("Reserve", alice, "r1", owner = aliceOwner))

        assertEquals(RunStatus.Finished to RunStatus.Finished, status("r1") to status(child))
        assertEquals(1, shop.childRequests.get())
        assertTrue("took effect: 'reserve'" in done.result.text, done.result.text)
        assertFalse("wrong customer" in done.result.text)
    }

    @Test
    fun `a yes to a child's write given before a stop to finish never runs`() = runTest {
        val asked = assertIs<Turn.AwaitingApproval>(parent(approval = true).start("Reserve", alice, "r1", owner = aliceOwner)).approvals.single()
        parent(approval = true).decide("r1", aliceOwner, ApprovalDecision.approve(asked.approvalId, by = "manager-1"))

        val stop = kept.stopRun("r1", by = "ada")

        assertTrue(stop.stopped && stop.request.seen)
        assertEquals(RunStatus.Finished to RunStatus.Finished, status("r1") to status(child))
        assertTrue(kept.runStop(child)!!.request.seen)
        assertTrue(child to reserve in stop.notStarted.map { it.runId to it.step })
        assertEquals(ExecutionConflictReason.RunFinished, refusal { parent(approval = true).resume("r1", alice, aliceOwner) })
        assertEquals(emptyList(), shop.reserved)
    }

    @Test
    fun `a turn that waits with its child rests for a resumable stop and goes on with the answer`() = runTest {
        val asked = assertIs<Turn.AwaitingApproval>(parent(approval = true).start("Reserve", alice, "r1", owner = aliceOwner)).approvals.single()

        assertTrue(kept.stopRun("r1", by = "ada", resumable = true).let { it.stopped && it.request.seen })
        val done = parent(approval = true).resume("r1", alice, aliceOwner, ApprovalDecision.approve(asked.approvalId, by = "manager-1"))

        assertEquals("parent got: reserved the lamp", assertIs<Turn.Completed>(done).result.text)
        assertEquals(listOf("lamp"), shop.reserved)
    }
}
