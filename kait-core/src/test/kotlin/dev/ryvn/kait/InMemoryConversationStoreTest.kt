@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.ConversationStoreCheckpointer
import dev.ryvn.kait.core.InMemoryConversationStore
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class InMemoryConversationStoreTest {

    @Test
    fun `save keeps the newest maxMessages without a leading tool result`() = runTest {
        val store = InMemoryConversationStore(maxMessages = 3)
        val messages = listOf(
            Message.User("look it up"),
            Message.Assistant("", listOf(ToolCall("c1", "lookup", buildJsonObject { }))),
            Message.ToolResult("c1", "found"),
            Message.Assistant("here it is"),
            Message.User("thanks"),
        )

        val version = store.save("t1", messages, VersionedConversation.NO_VERSION)

        assertEquals(
            VersionedConversation(listOf(Message.Assistant("here it is"), Message.User("thanks")), version),
            store.load("t1"),
        )
    }

    @Test
    fun `eviction forgets the least recently used conversation together with its version`() = runTest {
        val store = InMemoryConversationStore(maxConversations = 2)
        store.save("a", listOf(Message.User("a")), VersionedConversation.NO_VERSION)
        val evictedVersion = store.save("b", listOf(Message.User("b")), VersionedConversation.NO_VERSION)
        store.load("a")
        store.save("c", listOf(Message.User("c")), VersionedConversation.NO_VERSION)

        assertEquals(VersionedConversation(emptyList(), VersionedConversation.NO_VERSION), store.load("b"))
        val conflict = assertFailsWith<ConversationVersionConflictException> {
            store.save("b", listOf(Message.User("late write")), evictedVersion)
        }
        assertEquals(VersionedConversation.NO_VERSION, conflict.actualVersion)
        assertEquals(listOf<Message>(Message.User("a")), store.load("a").messages)
    }

    @Test
    fun `non-positive bounds are rejected`() {
        assertFailsWith<IllegalArgumentException> { InMemoryConversationStore(maxMessages = 0) }
        assertFailsWith<IllegalArgumentException> { InMemoryConversationStore(maxConversations = 0) }
        assertFailsWith<IllegalArgumentException> { ConversationStoreCheckpointer(InMemoryConversationStore(), maxTrackedRuns = 0) }
    }

    @Test
    fun `conflict exception carries its stable code and names the fix`() {
        val conflict = ConversationVersionConflictException("t1", expectedVersion = 2, actualVersion = 4)

        assertEquals("KAIT-E124", conflict.code)
        assertEquals(RunOutcome.CheckpointFailure, conflict.outcome)
        val message = conflict.message!!
        assertTrue(message.startsWith("KAIT-E124: Conversation 't1' is at version 4, not the expected version 2"), message)
        assertTrue(message.contains("Reload the conversation"), message)
        assertTrue(message.contains("does not re-run"), message)
    }
}
