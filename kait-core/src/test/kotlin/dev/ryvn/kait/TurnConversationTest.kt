@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.InMemoryExecutionStore
import kotlinx.coroutines.runBlocking
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class TurnConversationTest {
    private val store = InMemoryExecutionStore(clock = TestClock(at("10:00")))
    private val desk = TurnDesk()
    private val alice = Customer("alice")

    @Test
    fun `a conversation that moved on while the turn waited fails the resume before any write`() = runBlocking {
        val history = InMemoryCheckpointer()
        val script = TurnScript(calls(book("c1")))
        val id = assertIs<Turn.AwaitingApproval>(
            desk.agent(script.model(), store, checkpointer = history).start("Book it", "t1", alice, "r1", aliceOwner),
        ).approvals.single().approvalId
        desk.agent(TurnScript().model(), store, checkpointer = history).invoke("Another question", "t1", alice)

        assertFailsWith<ConversationVersionConflictException> {
            desk.agent(script.model(), store, checkpointer = history).resume("r1", alice, aliceOwner, ApprovalDecision.approve(id, by = "manager-bob"))
        }

        assertEquals(emptyList(), desk.ops)
        assertEquals(ApprovalState.Pending, store.loadApproval("r1", id)!!.state)
    }

    @Test
    fun `resuming under another checkpointer mode than the turn started under is refused with a code`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val id = assertIs<Turn.AwaitingApproval>(
            desk.agent(script.model(), store, checkpointer = InMemoryCheckpointer()).start("Book it", "t1", alice, "r1", aliceOwner),
        ).approvals.single().approvalId

        val changed = assertFailsWith<KaitConfigurationException> {
            desk.agent(script.model(), store, checkpointer = LastWriterWinsHistory())
                .resume("r1", alice, aliceOwner, ApprovalDecision.approve(id, by = "manager-bob"))
        }

        assertEquals("KAIT-E221", changed.code)
        assertEquals(emptyList(), desk.ops)
    }
}

/** History without compare-and-set, as a checkpointer that cannot detect a concurrent turn declares itself. */
internal class LastWriterWinsHistory : Checkpointer {
    private val saved = ConcurrentHashMap<String, List<Message>>()

    override val versioning: CheckpointVersioning = CheckpointVersioning.LastWriterWins

    override suspend fun load(conversationId: String): List<Message> = saved[conversationId].orEmpty()

    override suspend fun save(conversationId: String, messages: List<Message>) {
        saved[conversationId] = messages
    }
}
