@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryConversationStore
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class Alpha1AuditConversationStoreTest {

    @Test
    fun `P1-03 a stale writer conflicts after its conversation was evicted and recreated`() = runTest {
        val store = InMemoryConversationStore(maxConversations = 1)
        val staleVersion = store.save("a", listOf(Message.User("first a")), VersionedConversation.NO_VERSION)
        store.save("b", listOf(Message.User("b")), VersionedConversation.NO_VERSION)
        store.save("a", listOf(Message.User("recreated a")), VersionedConversation.NO_VERSION)

        val stale = runCatching { store.save("a", listOf(Message.User("stale write")), staleVersion) }

        assertFailsWith<ConversationVersionConflictException>(
            "stale save at version $staleVersion was accepted as version ${stale.getOrNull()}",
        ) { stale.getOrThrow() }
        assertEquals(listOf<Message>(Message.User("recreated a")), store.load("a").messages)
    }
}
