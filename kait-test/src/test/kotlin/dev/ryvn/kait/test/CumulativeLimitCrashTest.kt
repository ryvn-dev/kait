@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test

import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/** A limit on what a turn refunds in total, with the process stopped before, after and in place of every change it stores. */
class CumulativeLimitCrashTest {
    private val owner = TurnOwner(principal = "shop", tenant = "acme")

    /** Two replies: refunds of 60 and 30, then of 20 and 5, with a limit of 100. */
    private fun CrashTest.Process.agent(): SimpleAgent = createAgent {
        model = FakeModel.byRound(
            FakeStep.toolCalls(refund(60), refund(30)),
            FakeStep.toolCalls(refund(20), refund(5)),
            FakeStep.reply("Refunded."),
        )
        executionStore = store
        tools {
            writeTool<Refund>(
                "refund", "Refunds a part of an order",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { refund, _ -> "refund-${refund.amount}" },
                approval = requireApproval(
                    principal = { _, _ -> "shop" }, tenant = { _, _ -> "acme" }, domainVersion = { _, _ -> "1" },
                    approvers = { _, by -> by == "ann" }, expiresIn = 1.hours,
                    because = { refund, earlier -> "${(earlier + refund).sumOf { it.amount }} in total" },
                    onlyWhen = { refund, _, earlier -> (earlier + refund).sumOf { it.amount } > 100 },
                ),
            ) { _, _, key -> system.act(key, "refunded") }
        }
    }

    private fun refund(amount: Int) = FakeStep.toolCall("refund", """{"order":"o1","amount":$amount}""")

    private suspend fun CrashTest.Process.recover(vararg decisions: ApprovalDecision): Turn {
        while (true) {
            try {
                return if (store.loadRun("r1") == null) {
                    agent().start("Refund the order", runId = "r1", owner = owner)
                } else {
                    agent().resume("r1", owner, *decisions)
                }
            } catch (e: ExecutionConflictException) {
                val step = e.step.takeIf { e.reason == ExecutionConflictReason.StepOutcomeUnknown } ?: throw e
                val amount = listOf(listOf(60, 30), listOf(20, 5)).flatten()[step.id.split(':').let { it[1].toInt() * 2 + it[2].toInt() }]
                val answer = system.find("refund-$amount")
                if (answer != null) store.reconcileCompleted("r1", step, answer) else store.reconcileFailed("r1", step, "not refunded")
            }
        }
    }

    @Test
    fun `no crash lets a turn refund more than the limit without a person`() = runTest {
        var waited = 0
        CrashTest.atEveryPoint(
            createStore = { clock -> InMemoryExecutionStore(clock = clock) },
            run = { agent().start("Refund the order", runId = "r1", owner = owner) },
            restart = { recover() },
            downtime = 10.minutes,
        ) { crash ->
            crash.system.assertNoDuplicateEffects()
            val refunded = crash.system.effects.sumOf { it.substringAfter('-').toInt() }
            assertTrue(refunded <= 100, "$refunded was refunded without a person")
            when (val turn = crash.returnedAfterRestart.getOrThrow()) {
                is Turn.AwaitingApproval -> {
                    waited++
                    // 60, 30 and 5 fit; where a crash left the first or the second refund not done, less was given.
                    assertEquals(listOf("refund-60", "refund-30"), crash.system.effects)
                    assertEquals(listOf("110 in total", "115 in total"), turn.approvals.map { it.because })
                }
                is Turn.Completed -> assertTrue(refunded < 90, "$refunded was refunded, and no person was asked about the rest")
                is Turn.Stopped -> fail("nobody asked the turn to stop")
            }
        }
        assertTrue(waited > 0)
    }

    @Test
    fun `an approved refund over the limit happens once wherever the process stops`() = runTest {
        suspend fun CrashTest.Process.approved(): Turn {
            val turn = recover()
            if (turn !is Turn.AwaitingApproval) return turn
            return recover(*turn.approvals.map { ApprovalDecision.approve(it.approvalId, by = "ann") }.toTypedArray())
        }
        CrashTest.atEveryPoint(
            createStore = { clock -> InMemoryExecutionStore(clock = clock) },
            run = { approved() },
            restart = { approved() },
            downtime = 10.minutes,
        ) { crash ->
            crash.system.assertNoDuplicateEffects()
            val finished = (crash.returnedAfterRestart.exceptionOrNull() as? ExecutionConflictException)?.reason == ExecutionConflictReason.RunFinished
            if (!finished) assertIs<Turn.Completed>(crash.returnedAfterRestart.getOrThrow())
            assertTrue(crash.system.effects.isNotEmpty())
        }
    }
}
