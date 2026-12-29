package dev.ryvn.kait.records

import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.Turn
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * What a [RunRecords] store shows of a turn while it waits for a person, and after another process went on with it. Each
 * store's test gives the stores of its [RunRecordsRuntimeContract].
 */
@OptIn(ExperimentalKaitApi::class)
abstract class RunRecordsPauseContract(stores: RuntimeStores) : RunRecordsRuntimeSetup(), RuntimeStores by stores {
    @Test
    fun `a turn that waits for a person closes its segment and keeps its record open for the segment of the resume`() = runBlocking {
        val store = runtimeStore()
        val paused = agent(store, FakeModel.ofSteps(book())).start("Book the Grand", Unit, "pause", owner = owner) as Turn.AwaitingApproval

        val waiting = store.runRecord("pause")
        assertEquals("paused", text(summary(waiting), "status"))
        assertEquals("decide", text(summary(waiting), "next"))
        assertEquals(listOf("run.returned", "lease.released"), kinds(waiting).takeLast(2))
        assertEquals(1, kinds(waiting).count { it == "run.paused" })
        assertEquals(0, kinds(waiting).count { it == "run.finished" })
        assertEquals(0, bookings.get())

        val reopened = reopenedStore()
        val approval = ApprovalDecision.approve(paused.approvals.single().approvalId, by = "manager-ann")
        val turn = agent(reopened, FakeModel.ofSteps(FakeStep.reply("Booked."))).resume("pause", Unit, owner, approval)

        assertTrue(turn is Turn.Completed)
        assertEquals(1, bookings.get())
        val done = reopened.runRecord("pause")
        assertEquals(waiting["recordId"], done["recordId"])
        assertEquals(events(waiting), events(done).take(events(waiting).size))
        val later = kinds(done).drop(events(waiting).size)
        assertEquals(1, later.count { it == "run.resumed" }, later.toString())
        assertEquals("run.finished", later.last())
        assertEquals("finished", text(summary(done), "status"))
        assertEquals("done", text(summary(done), "next"))
    }
}
