package dev.ryvn.kait.core

import dev.ryvn.kait.ConversationStore
import dev.ryvn.kait.ConversationVersionConflictException
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.VersionedConversation

/** Bounded, thread-safe in-memory [ConversationStore]; history and versions are lost on process exit and on eviction. It has no `clear`, unlike [InMemoryCheckpointer]: create a new store to start empty. */
@ExperimentalKaitApi
public class InMemoryConversationStore(
    /** Maximum messages kept per conversation, oldest dropped on save; default 100. */
    public val maxMessages: Int = 100,
    /** Maximum conversations kept, least-recently-used evicted together with its version; default 1000. */
    public val maxConversations: Int = 1_000,
) : ConversationStore {
    private class Stored(val messages: List<Message>, val version: Long)

    private val conversations = object : LinkedHashMap<String, Stored>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Stored>): Boolean =
            size > maxConversations
    }

    init {
        require(maxMessages > 0) { "maxMessages must be positive." }
        require(maxConversations > 0) { "maxConversations must be positive." }
    }

    override suspend fun load(conversationId: String): VersionedConversation {
        val stored = synchronized(conversations) { conversations[conversationId] }
            ?: return VersionedConversation(emptyList(), VersionedConversation.NO_VERSION)
        return VersionedConversation(stored.messages.toList(), stored.version)
    }

    override suspend fun save(conversationId: String, messages: List<Message>, expectedVersion: Long): Long {
        require(expectedVersion >= 0) {
            "expectedVersion must be VersionedConversation.NO_VERSION (0) or a version returned by load or save; got $expectedVersion."
        }
        val kept = trim(messages)
        synchronized(conversations) {
            val actual = conversations[conversationId]?.version ?: VersionedConversation.NO_VERSION
            if (actual != expectedVersion) {
                throw ConversationVersionConflictException(conversationId, expectedVersion, actual)
            }
            val next = expectedVersion + 1
            conversations[conversationId] = Stored(kept, next)
            return next
        }
    }

    private fun trim(messages: List<Message>): List<Message> {
        var trimmed = if (messages.size > maxMessages) messages.takeLast(maxMessages) else messages
        while (trimmed.firstOrNull() is Message.ToolOutput) {
            trimmed = trimmed.drop(1)
        }
        return trimmed.toList()
    }
}
