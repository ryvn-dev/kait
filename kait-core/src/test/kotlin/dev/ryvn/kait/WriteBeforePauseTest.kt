@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.test.CountingSystem
import dev.ryvn.kait.test.CrashTest
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.test.StorePoint
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.hours

/** A turn makes one write that needs no person and one that does; its process stops anywhere on the way. */
class WriteBeforePauseTest {
    @Serializable
    private class Room(val room: String)

    private val alice = TurnOwner("alice", tenant = "acme")

    private val book = FakeStep.toolCall("book_room", """{"room":"101"}""")
    private val invoice = FakeStep.toolCall("send_invoice", """{"room":"101"}""")

    private fun agent(store: ExecutionStore, system: CountingSystem, writes: List<FakeStep> = listOf(book, invoice)): SimpleAgent = createAgent {
        model = FakeModel.byRound(*writes.toTypedArray(), FakeStep.reply("Booked and invoiced."))
        executionStore = store
        tools {
            writeTool<Room>(
                "book_room",
                "Book a room",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { input, _ -> "book-${input.room}" },
            ) { input, _, key -> system.act(key, "booked ${input.room}") }
            writeTool<Room>(
                "send_invoice",
                "Send the invoice for a room",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { input, _ -> "invoice-${input.room}" },
                approval = requireApproval(
                    principal = { _, _ -> "alice" },
                    tenant = { _, _ -> "acme" },
                    domainVersion = { _, _ -> "1" },
                    approvers = { _, decidedBy -> decidedBy == "manager-bob" },
                    expiresIn = 24.hours,
                ),
            ) { input, _, key -> system.act(key, "invoiced ${input.room}") }
        }
    }

    /** Approves what the turn waits for, if it waits, and lets it go on. */
    private suspend fun SimpleAgent.approved(turn: Turn): Turn = when (turn) {
        is Turn.AwaitingApproval ->
            resume("r1", owner = alice, *turn.approvals.map { ApprovalDecision.approve(it.approvalId, by = "manager-bob") }.toTypedArray())
        else -> turn
    }

    /** What an application does with an open run when it comes back: goes on, and asks about a write it does not know. */
    private suspend fun CrashTest.Process.comeBack(agent: SimpleAgent = agent(store, system)): Turn {
        while (true) {
            try {
                val open = store.loadRun("r1") != null
                return agent.approved(if (open) agent.resume("r1", owner = alice) else agent.start("Book room 101", runId = "r1", owner = alice))
            } catch (e: ExecutionConflictException) {
                val step = e.step.takeIf { e.reason == ExecutionConflictReason.StepOutcomeUnknown } ?: throw e
                val answer = system.find(if (step.id == "tool-call:0:0") "book-101" else "invoice-101")
                if (answer != null) store.reconcileCompleted("r1", step, answer) else store.reconcileFailed("r1", step, "It was not done.")
            }
        }
    }

    @Test
    fun `a write made before the turn paused runs once, wherever its process stops`() = runBlocking {
        var pausedRounds = 0
        val points = CrashTest.atEveryPoint(
            createStore = { clock -> InMemoryExecutionStore(clock = clock) },
            run = { agent(store, system).let { it.approved(it.start("Book room 101", runId = "r1", owner = alice)) } },
            restart = { comeBack() },
        ) { crash ->
            val stored = crash.storedAfterRestart!!
            assertEquals(RunStatus.Finished, stored.run.status)
            crash.system.assertEffects("book-101", effectsToldBy(stored, "tool-call:0:0"))
            crash.system.assertEffects("invoice-101", effectsToldBy(stored, "tool-call:1:0"))

            if (crash.storedBeforeRestart?.run?.status == RunStatus.Waiting) {
                pausedRounds++
                crash.system.assertEffects("book-101", 1)
            }
            if (crash.storedBeforeRestart?.run?.status == RunStatus.Finished) {
                val again = assertIs<ExecutionConflictException>(crash.returnedAfterRestart.exceptionOrNull())
                assertEquals(ExecutionConflictReason.RunFinished, again.reason)
            } else {
                assertEquals("Booked and invoiced.", assertIs<Turn.Completed>(crash.returnedAfterRestart.getOrThrow()).result.text)
            }
        }

        assertTrue(pausedRounds > 0, "no round stopped while the turn waited for the person")
        assertTrue(points.any { it.change == StorePoint.ApprovalRequest } && points.any { it.change == StorePoint.ApprovalDecision })
    }

    @Test
    fun `of two writes of one reply the one that needs no person runs once too, wherever its process stops`() = runBlocking {
        val together = listOf(FakeStep.toolCalls(book, invoice))
        var pausedRounds = 0
        var stoppedBetween = 0
        CrashTest.atEveryPoint(
            createStore = { clock -> InMemoryExecutionStore(clock = clock) },
            run = { agent(store, system, together).let { it.approved(it.start("Book room 101", runId = "r1", owner = alice)) } },
            restart = { comeBack(agent(store, system, together)) },
        ) { crash ->
            val stored = crash.storedAfterRestart!!
            assertEquals(RunStatus.Finished, stored.run.status)
            crash.system.assertEffects("book-101", effectsToldBy(stored, "tool-call:0:0"))
            crash.system.assertEffects("invoice-101", effectsToldBy(stored, "tool-call:0:1"))

            val before = crash.storedBeforeRestart
            if (before?.run?.status == RunStatus.Waiting) {
                pausedRounds++
                assertEquals(emptyList(), before.steps, "a write started while its reply waited for a person")
            }
            if (before?.steps?.singleOrNull() is StepRecord.Completed) stoppedBetween++
        }

        assertTrue(pausedRounds > 0, "no round stopped while the turn waited for the person")
        assertTrue(stoppedBetween > 0, "no round stopped after the first write and before the second")
    }

    /** One effect for a write the run holds as completed, and none for one it holds as failed. */
    private fun effectsToldBy(run: StoredRun, stepId: String): Int =
        when (val step = run.steps.single { it.step.id == stepId }) {
            is StepRecord.Completed -> 1
            is StepRecord.Failed -> 0
            else -> fail("the finished run left $stepId as $step")
        }
}
