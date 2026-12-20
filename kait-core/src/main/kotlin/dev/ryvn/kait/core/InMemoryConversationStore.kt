package dev.ryvn.kait.core

import dev.ryvn.kait.ConversationStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.VersionedConversation

/**
 * Bounded, thread-safe in-memory [ConversationStore]; history is lost on process exit and on eviction. Versions come
 * from one counter per store and are never reused, also after eviction, so a writer that loaded an evicted
 * conversation conflicts when it is saved again. It has no `clear`, unlike [InMemoryCheckpointer]: create a new store
 * to start empty.
 */
@ExperimentalKaitApi
public class InMemoryConversationStore(
    /** Maximum messages kept per conversation, oldest dropped on save; default 100. */
    public val maxMessages: Int = 100,
    /** Maximum conversations kept, least-recently-used evicted together with its version; default 1000. */
    public val maxConversations: Int = 1_000,
) : ConversationStore {
    private val history = InMemoryHistory(maxMessages, maxConversations)

    override suspend fun load(conversationId: String): VersionedConversation = history.load(conversationId)

    override suspend fun save(conversationId: String, messages: List<Message>, expectedVersion: Long): Long =
        history.compareAndSet(conversationId, messages, expectedVersion)
}
