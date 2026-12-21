@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** What a person decides reaches the model as text the person wrote within bounds, never as who that person is. */
class RejectionTextTest {
    private val clock = TestClock(at("10:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val desk = TurnDesk()
    private val alice = Customer("alice")

    private suspend fun paused(script: TurnScript, editable: Boolean = false): PendingApproval =
        assertIs<Turn.AwaitingApproval>(
            desk.agent(script.model(), store, lease = 2.minutes, editable = editable)
                .start("Book it", context = alice, runId = "r1", owner = aliceOwner),
        ).approvals.single()

    private fun toolText(script: TurnScript): String =
        script.requests.last().messages.filterIsInstance<Message.ToolOutput>().single().text

    @Test
    fun `a rejection reaches the model with its message and without the decider's id, on resume and on decide`() = runBlocking {
        val resumed = TurnScript(calls(book("c1")))
        val first = paused(resumed)
        desk.agent(resumed.model(), store).resume("r1", alice, aliceOwner, ApprovalDecision.reject(first.approvalId, by = "manager-bob", message = "Too expensive"))

        val decidedStore = InMemoryExecutionStore(clock = clock)
        val decided = TurnScript(calls(book("c1")))
        val second = assertIs<Turn.AwaitingApproval>(
            desk.agent(decided.model(), decidedStore).start("Book it", context = alice, runId = "r1", owner = aliceOwner),
        ).approvals.single()
        desk.agent(decided.model(), decidedStore).decide("r1", aliceOwner, ApprovalDecision.reject(second.approvalId, by = "manager-bob", message = "Too expensive"))
        desk.agent(decided.model(), decidedStore).resume("r1", alice, aliceOwner)

        for (text in listOf(toolText(resumed), toolText(decided))) {
            assertTrue(text.endsWith("was denied: Too expensive"), text)
            assertFalse("manager-bob" in text, text)
        }
    }

    @Test
    fun `an approval with changed arguments tells the model a person changed them, not who`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val pending = paused(script, editable = true)

        desk.agent(script.model(), store, lease = 2.minutes, editable = true)
            .resume("r1", alice, aliceOwner, ApprovalDecision.approve(pending.approvalId, by = "manager-bob", arguments = bookingArguments("hotel-2", 200)))

        val text = toolText(script)
        assertTrue(text.startsWith("Note: an approver changed this call's arguments before approving it"), text)
        assertFalse("manager-bob" in text, text)
    }

    @Test
    fun `reject takes a message of at most 1000 characters with no control characters`() {
        assertEquals(1000, ApprovalDecision.MAX_MESSAGE_LENGTH)
        ApprovalDecision.reject("a1", by = "bob", message = "x".repeat(1000))
        for (message in listOf("x".repeat(1001), "Too\nexpensive", "Too\u0000expensive", "Too\u001b[2Jexpensive", "Too\u0085expensive")) {
            val refused = assertFailsWith<IllegalArgumentException> { ApprovalDecision.reject("a1", by = "bob", message = message) }
            assertTrue("1000" in refused.message.orEmpty(), refused.message)
        }
    }
}
