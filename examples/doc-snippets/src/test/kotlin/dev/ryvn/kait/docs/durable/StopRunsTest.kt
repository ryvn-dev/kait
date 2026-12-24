@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.durable

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.runStop
import dev.ryvn.kait.docs.readme.approval.approveWithNote
import dev.ryvn.kait.start
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours

/** The lines that durable-steps.md and approval-in-the-loop.md show for a stop and for a note, run against a turn. */
class StopRunsTest {
    @Serializable
    data class Parcel(val order: String)

    private val store = InMemoryExecutionStore()
    private val owner = TurnOwner("ann", "acme")
    private val shipped = mutableListOf<String>()
    private var during: suspend (String) -> Unit = {}

    private fun agent(asks: Boolean = false) = createAgent {
        model = FakeModel.byRound(
            FakeStep.toolCalls(FakeStep.toolCall("ship", """{"order":"o-1"}"""), FakeStep.toolCall("ship", """{"order":"o-2"}""")),
            FakeStep.reply("shipped"),
        )
        executionStore = store
        tools {
            writeTool<Parcel>(
                "ship",
                "Ship an order",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { parcel, _ -> "ship:${parcel.order}" },
                approval = if (!asks) null else requireApproval(
                    principal = { _, _ -> "ann" },
                    tenant = { _, _ -> "acme" },
                    domainVersion = { _, _ -> "1" },
                    approvers = { _, by -> by.startsWith("manager-") },
                    expiresIn = 1.hours,
                ),
            ) { parcel, _, _ ->
                during(parcel.order)
                shipped += parcel.order
                "shipped ${parcel.order}"
            }
        }
    }

    private suspend fun printed(block: suspend () -> Unit): List<String> {
        val bytes = ByteArrayOutputStream()
        val out = System.out
        System.setOut(PrintStream(bytes, true, Charsets.UTF_8))
        try {
            block()
        } finally {
            System.setOut(out)
        }
        return bytes.toString(Charsets.UTF_8).lines().filter { it.isNotBlank() }
    }

    @Test
    fun `the page's stop says what ran, what may have landed and what never ran`() = runTest {
        val lines = mutableListOf<String>()
        during = { order -> if (order == "o-1") lines += printed { stopForGood(store, "r1") } }

        assertIs<Turn.Stopped>(agent().start("Ship both", runId = "r1", owner = owner))

        assertEquals(listOf("o-1"), shipped)
        assertEquals(
            listOf("asked; the call that is running ends first", "ask the other system: ship ship:o-1", "never ran: ship"),
            lines,
        )
        assertEquals(listOf("done: ship", "never ran: ship"), printed { stopForGood(store, "r1") })
        assertEquals(RunStatus.Finished, store.loadRun("r1")!!.run.status)
    }

    @Test
    fun `the page's resumable stop rests, and the page's resume goes on from there`() = runTest {
        during = { order -> if (order == "o-1") askToRest(store, "r1") }

        assertIs<Turn.Stopped>(agent().start("Ship both", runId = "r1", owner = owner))
        assertTrue(store.runStop("r1")!!.stopped)
        during = {}

        assertIs<Turn.Completed>(goOn(agent(), "r1", owner))
        assertEquals(listOf("o-1", "o-2"), shipped)
    }

    @Test
    fun `the page's note is kept with the approval`() = runTest {
        val turn = assertIs<Turn.AwaitingApproval>(agent(asks = true).start("Ship both", runId = "r1", owner = owner))

        val lines = printed { approveWithNote(agent(asks = true), store, "r1", owner, turn.approvals.first().approvalId) }

        assertEquals(listOf("ticket 4711"), lines)
    }
}
