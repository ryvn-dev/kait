@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.guide.testing

import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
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
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.hours

@Serializable
data class Booking(val room: String)

class Guest(val name: String)

fun bookingAgent(model: ChatModel, store: ExecutionStore) = createAgent<Guest>(model) {
    executionStore = store
    tools {
        writeTool<Booking>(
            "book",
            "Books a room.",
            allow = { _, _ -> ToolDecision.Allow },
            idempotencyKey = { booking, guest -> "book:${guest.name}:${booking.room}" },
            approval = requireApproval(
                principal = { _, guest -> guest.name },
                tenant = { _, _ -> "harbour" },
                domainVersion = { _, _ -> "1" },
                approvers = { _, decidedBy -> decidedBy == "desk" },
                expiresIn = 1.hours,
            ),
        ) { booking, guest, _ -> "room ${booking.room} is booked for ${guest.name}" }
    }
}

class StoredRunTest {
    private val store = InMemoryExecutionStore()
    private val ada = Guest("ada")
    private val owner = TurnOwner(principal = "ada", tenant = "harbour")
    private val callsTheTool = FakeStep.toolCall("book", """{"room":"12"}""")
    private val answers = FakeStep.reply("Room 12 is yours.")

    private suspend fun startAndResume(first: FakeModel, resumed: FakeModel): Turn {
        val turn = bookingAgent(first, store).start("Book room 12.", context = ada, runId = "stay-7", owner = owner)
        val asked = assertIs<Turn.AwaitingApproval>(turn).approvals.single()
        return bookingAgent(resumed, store).resume("stay-7", ada, owner, ApprovalDecision.approve(asked.approvalId, by = "desk"))
    }

    @Test
    fun `byRound - both models hold the whole script`() = runBlocking {
        val resumed = FakeModel.byRound(callsTheTool, answers)

        val turn = startAndResume(FakeModel.byRound(callsTheTool, answers), resumed)

        assertEquals("Room 12 is yours.", assertIs<Turn.Completed>(turn).result.text)
        val read = resumed.requests.last().messages.filterIsInstance<Message.ToolOutput>().single()
        assertEquals("room 12 is booked for ada", read.text)
        assertEquals(false, read.isError)
    }

    @Test
    fun `ofSteps - the new model holds only the replies that are left`() = runBlocking {
        val turn = startAndResume(FakeModel.ofSteps(callsTheTool), FakeModel.ofSteps(answers))

        assertEquals("Room 12 is yours.", assertIs<Turn.Completed>(turn).result.text)
    }
}
