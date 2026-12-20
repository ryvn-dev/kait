@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ConversationStore
import dev.ryvn.kait.ConversationVersionConflictException
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.VersionedConversation
import dev.ryvn.kait.core.InMemoryConversationStore
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class InMemoryConversationStoreContractTest : ConversationStoreContract() {
    override fun createStore(): ConversationStore =
        InMemoryConversationStore(maxMessages = 10_000, maxConversations = MAX_CONVERSATIONS)

    private suspend fun evict(store: ConversationStore) {
        repeat(MAX_CONVERSATIONS) { index ->
            store.save("filler-$index", listOf(Message.User("filler")), VersionedConversation.NO_VERSION)
        }
    }

    @Test
    fun `a stale writer conflicts after its conversation was evicted and created again`() = runTest {
        val store = createStore()
        val stale = store.save("c1", listOf(Message.User("first")), VersionedConversation.NO_VERSION)
        evict(store)
        assertEquals(VersionedConversation(emptyList(), VersionedConversation.NO_VERSION), store.load("c1"))
        val recreated = store.save("c1", listOf(Message.User("recreated")), VersionedConversation.NO_VERSION)

        val conflict = assertFailsWith<ConversationVersionConflictException> {
            store.save("c1", listOf(Message.User("stale write")), stale)
        }

        assertEquals(stale, conflict.expectedVersion)
        assertEquals(recreated, conflict.actualVersion)
        assertEquals(VersionedConversation(listOf(Message.User("recreated")), recreated), store.load("c1"))
    }

    private companion object {
        const val MAX_CONVERSATIONS = 16
    }
}
