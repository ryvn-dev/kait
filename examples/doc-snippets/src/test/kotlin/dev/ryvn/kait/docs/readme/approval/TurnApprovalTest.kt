@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.readme.approval

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ConversationVersionConflictException
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.decide
import dev.ryvn.kait.pendingApprovals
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
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.minutes

class TurnApprovalTest {
    private val owner = TurnOwner(principal = "sam", tenant = "acme")
    private val booked = mutableListOf<String>()

    /** An agent with a conversation, whose first reply books the Grand and whose later ones are [replies]. */
    private fun bookingAgent(vararg replies: String): Agent<Staff> = createAgent<Staff> {
        val booking = FakeStep.toolCall("book_hotel", buildJsonObject { put("hotel", "Grand"); put("nights", 2) })
        model = FakeModel(listOf(booking) + replies.map { FakeStep.reply(it) })
        executionStore = InMemoryExecutionStore()
        checkpointer = InMemoryCheckpointer()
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
                booked += key
                "booked ${booking.hotel}"
            }
        }
    }

    @Test
    fun `the page's check holds a new message back until the waiting turn is decided and finished`() = runBlocking {
        val agent = bookingAgent("Booked the Grand.", "Breakfast is at 7.")
        val sam = Staff("sam")
        val paused = assertIs<Turn.AwaitingApproval>(agent.start("Book the Grand", sam, "order-1", "chat-1", owner))

        val held = nextMessage(agent, sam, owner, "chat-1", waitingRun = "order-1", runId = "order-2", message = "When is breakfast?")
        agent.decide("order-1", owner, ApprovalDecision.approve(paused.approvals.single().approvalId, by = "manager-ann"))
        val answered = nextMessage(agent, sam, owner, "chat-1", waitingRun = "order-1", runId = "order-2", message = "When is breakfast?")

        assertNull(held)
        assertEquals("Breakfast is at 7.", assertIs<Turn.Completed>(answered).result.text)
        assertEquals(listOf("book:sam:Grand:2"), booked)
    }

    @Test
    fun `without the check the waiting turn cannot resume and its approval stays pending, as the page says`() = runBlocking {
        val agent = bookingAgent("Breakfast is at 7.")
        val sam = Staff("sam")
        val paused = assertIs<Turn.AwaitingApproval>(agent.start("Book the Grand", sam, "order-1", "chat-1", owner))
        val approval = paused.approvals.single().approvalId

        agent.invoke("When is breakfast?", sam, "chat-1")

        repeat(2) {
            assertFailsWith<ConversationVersionConflictException> {
                agent.resume("order-1", sam, owner, ApprovalDecision.approve(approval, by = "manager-ann"))
            }
        }
        assertEquals(listOf(approval), agent.pendingApprovals("order-1", owner).map { it.approvalId })
        assertEquals(emptyList(), booked)
    }

    private fun refund(order: String, cents: Long) =
        FakeStep.toolCall("refund", buildJsonObject { put("order", order); put("cents", cents) })

    @Test
    fun `the page's refunds of 60 each wait for the manager together and run once approved`() = runBlocking {
        val model = FakeModel(
            listOf(FakeStep.toolCalls(refund("order-1", 6_000), refund("order-2", 6_000)), FakeStep.reply("Both refunded.")),
        )

        assertEquals("Both refunded.", refundAfterApproval(model, Staff("sam")))

        assertEquals(
            listOf("refunded 6000 cents of order-1 (refund:order-1:6000)", "refunded 6000 cents of order-2 (refund:order-2:6000)"),
            model.requests.last().messages.filterIsInstance<Message.ToolOutput>().map { it.text },
        )
    }

    @Test
    fun `an amount below zero makes no room under the page's limit`() = runBlocking {
        val model = FakeModel(
            listOf(FakeStep.toolCalls(refund("order-1", -5_000), refund("order-2", 12_000)), FakeStep.reply("Refunded.")),
        )

        assertEquals("Refunded.", refundAfterApproval(model, Staff("sam")))

        val told = model.requests.last().messages.filterIsInstance<Message.ToolOutput>().map { it.text }
        assertEquals("Error: tool call denied: A refund is 1 to 100000 cents.", told.first())
        assertEquals("refunded 12000 cents of order-2 (refund:order-2:12000)", told.last())
    }

    @Test
    fun `the conditional approval of the page pauses for a long stay only`() = runBlocking {
        fun booking(nights: Int) = FakeModel(
            listOf(
                FakeStep.toolCall("book_hotel", buildJsonObject { put("hotel", "Grand"); put("nights", nights) }),
                FakeStep.reply("Booked the Grand."),
            ),
        )
        val store = InMemoryExecutionStore()

        val short = longStaysNeedAManager(booking(2), store).start("Book it", Staff("sam"), "short", owner = owner)
        val long = longStaysNeedAManager(booking(7), store).start("Book it", Staff("sam"), "long", owner = owner)

        assertIs<Turn.Completed>(short)
        assertIs<Turn.AwaitingApproval>(long)
        Unit
    }
}
