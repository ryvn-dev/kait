@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.readme.approval

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.minutes

class AbandonTurnTest {
    @Test
    fun `an abandoned turn keeps only its owner, and a later resume gets RunFinished and books nothing`() = runBlocking {
        val bookings = mutableListOf<String>()
        val store = InMemoryExecutionStore()
        val agent = createAgent<Staff> {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("book_hotel", buildJsonObject { put("hotel", "Grand"); put("nights", 2) }),
                FakeStep.reply("Booked the Grand."),
            )
            executionStore = store
            tools {
                writeTool<HotelBooking>(
                    "book_hotel",
                    "Books the hotel.",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { booking, staff -> "book:${staff.user}:${booking.hotel}:${booking.nights}" },
                    approval = requireApproval(
                        principal = { _, staff -> staff.user },
                        tenant = { _, _ -> "acme" },
                        domainVersion = { _, _ -> "rate-card@7" },
                        approvers = { _, decidedBy -> decidedBy.startsWith("manager-") },
                        expiresIn = 30.minutes,
                    ),
                ) { booking, _, key ->
                    bookings += key
                    "booked ${booking.hotel}"
                }
            }
        }
        val owner = TurnOwner("sam", "acme")
        assertIs<Turn.AwaitingApproval>(agent.start("Book the Grand", context = Staff("sam"), runId = "order-7", owner = owner))

        abandonTurn(store, "order-7")
        abandonTurn(store, "order-7")

        val run = store.loadRun("order-7")!!.run
        assertEquals(RunStatus.Finished, run.status)
        assertFalse("Grand" in run.state.toString(), run.state.toString())
        val error = assertFailsWith<ExecutionConflictException> { agent.resume("order-7", Staff("sam"), owner) }
        assertEquals(ExecutionConflictReason.RunFinished, error.reason)
        assertEquals(emptyList(), bookings)
    }
}
