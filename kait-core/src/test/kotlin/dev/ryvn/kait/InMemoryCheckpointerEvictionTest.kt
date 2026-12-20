@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@Serializable
private data class EvictionArgs(val note: String = "")

class InMemoryCheckpointerEvictionTest {

    private fun InMemoryCheckpointer.history(): ConversationStore =
        (versioning as CheckpointVersioning.CompareAndSet).store

    @Test
    fun `a stale save after its conversation was evicted and saved again fails instead of overwriting`() = runBlocking {
        val checkpointer = InMemoryCheckpointer(maxConversations = 1)
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val slow = createAgent {
            model = FakeModel.ofSteps(FakeStep.reply("a1"), FakeStep.toolCall("wait"), FakeStep.reply("a2"))
            this.checkpointer = checkpointer
            maxRetries = 0
            tools {
                readTool<EvictionArgs>("wait", "Waits") {
                    entered.complete(Unit)
                    gate.await()
                    "done"
                }
            }
        }
        val other = createAgent { model = FakeModel.scripted("z1", "b-reply"); this.checkpointer = checkpointer; maxRetries = 0 }
        slow.invoke("A-turn1", "a")
        val pending = async { runCatching { slow.invoke("A-turn2", "a") } }
        entered.await()
        other.invoke("z-turn", "z")
        other.invoke("B-turn", "a")
        gate.complete(Unit)

        val error = pending.await().exceptionOrNull()
        assertTrue(error is ConversationVersionConflictException, "the stale save was applied: $error")
        assertEquals("KAIT-E124", error.code)
        val stored = checkpointer.load("a")
        assertTrue(stored.any { it is Message.User && it.text == "B-turn" }, "the committed turn was overwritten: $stored")
        assertTrue(stored.none { it is Message.User && it.text == "A-turn2" }, "$stored")
    }

    @Test
    fun `a run whose conversation is evicted mid-run fails with KAIT-E124 saying it was evicted`() = runBlocking {
        val checkpointer = InMemoryCheckpointer(maxConversations = 1)
        val other = createAgent { model = FakeModel.scripted("b1"); this.checkpointer = checkpointer; maxRetries = 0 }
        val agent = createAgent {
            model = FakeModel.ofSteps(FakeStep.reply("t1"), FakeStep.toolCall("evict"), FakeStep.reply("t2"))
            this.checkpointer = checkpointer
            maxRetries = 0
            tools { readTool<EvictionArgs>("evict", "Evicts the conversation") { other.invoke("x", "b").text } }
        }
        agent.invoke("turn1", "a")
        val loaded = checkpointer.history().load("a").version

        val error = assertFailsWith<ConversationVersionConflictException> { agent.invoke("turn2", "a") }
        assertEquals("KAIT-E124", error.code)
        assertEquals(loaded, error.expectedVersion)
        assertEquals(VersionedConversation.NO_VERSION, error.actualVersion)
        val message = error.message!!
        assertTrue("no longer stored" in message && "evicted" in message && "cleared" in message, message)
        assertTrue("another writer saved first" !in message, message)
        assertEquals(emptyList(), checkpointer.load("a"))
    }

    @Test
    fun `versions never repeat after a conversation is cleared or evicted`() = runBlocking {
        val checkpointer = InMemoryCheckpointer(maxConversations = 1)
        val history = checkpointer.history()
        val seen = mutableListOf<Long>()
        val messages = listOf(Message.User("hi"))

        seen += history.save("a", messages, VersionedConversation.NO_VERSION)
        checkpointer.clear("a")
        seen += history.save("a", messages, VersionedConversation.NO_VERSION)
        seen += history.save("b", messages, VersionedConversation.NO_VERSION)
        seen += history.save("a", messages, VersionedConversation.NO_VERSION)
        checkpointer.save("b", messages)
        seen += history.load("b").version
        checkpointer.clear("b")
        checkpointer.save("b", messages)
        seen += history.load("b").version

        assertEquals(seen.distinct(), seen, "a version was reused: $seen")
        assertEquals(seen.sorted(), seen, "versions went down: $seen")
        val stale = assertFailsWith<ConversationVersionConflictException> {
            history.save("b", messages, seen.first())
        }
        assertEquals(seen.last(), stale.actualVersion)
    }
}
