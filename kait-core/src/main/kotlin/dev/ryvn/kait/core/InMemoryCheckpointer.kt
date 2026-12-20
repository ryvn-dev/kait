@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.CheckpointVersioning
import dev.ryvn.kait.Checkpointer
import dev.ryvn.kait.ConversationStore
import dev.ryvn.kait.ConversationVersionConflictException
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.VersionedConversation

/**
 * Bounded in-memory [Checkpointer]; history is lost on process exit. Agent saves are version-checked
 * ([CheckpointVersioning.CompareAndSet] over this checkpointer's own history), so a stale run fails with
 * [ConversationVersionConflictException] instead of overwriting another run's turn, also through a wrapper that
 * forwards [versioning]. A direct call of [save] is last-writer-wins.
 */
public class InMemoryCheckpointer(
    /** Maximum messages kept per conversation; default 100. */
    public val maxMessages: Int = 100,
    /** Maximum conversations kept, least-recently-used evicted; default 1000. */
    public val maxConversations: Int = 1_000,
) : Checkpointer {
    private class Stored(val messages: List<Message>, val version: Long)

    private val threads = object : LinkedHashMap<String, Stored>(16, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, Stored>,
        ): Boolean = size > maxConversations
    }

    init {
        require(maxMessages > 0) { "maxMessages must be positive." }
        require(maxConversations > 0) { "maxConversations must be positive." }
    }

    /** Compare-and-set over this checkpointer's history: the agent loads and saves through it, never through [save]. */
    override val versioning: CheckpointVersioning = CheckpointVersioning.CompareAndSet(
        object : ConversationStore {
            override suspend fun load(conversationId: String): VersionedConversation = loadVersioned(conversationId)

            override suspend fun save(conversationId: String, messages: List<Message>, expectedVersion: Long): Long =
                saveVersioned(conversationId, messages, expectedVersion)

            override fun toString(): String = "InMemoryCheckpointer history"
        },
    )

    override suspend fun load(conversationId: String): List<Message> =
        synchronized(threads) { threads[conversationId]?.messages?.toList() ?: emptyList() }

    override suspend fun save(conversationId: String, messages: List<Message>) {
        synchronized(threads) {
            val next = (threads[conversationId]?.version ?: VersionedConversation.NO_VERSION) + 1
            threads[conversationId] = Stored(trim(messages), next)
        }
    }

    private fun loadVersioned(conversationId: String): VersionedConversation =
        synchronized(threads) {
            val stored = threads[conversationId]
                ?: return VersionedConversation(emptyList(), VersionedConversation.NO_VERSION)
            VersionedConversation(stored.messages.toList(), stored.version)
        }

    private fun saveVersioned(
        conversationId: String,
        messages: List<Message>,
        expectedVersion: Long,
    ): Long = synchronized(threads) {
        require(expectedVersion >= 0) { "expectedVersion must not be negative." }
        val actual = threads[conversationId]?.version ?: VersionedConversation.NO_VERSION
        if (actual != expectedVersion) {
            throw ConversationVersionConflictException(conversationId, expectedVersion, actual)
        }
        val next = expectedVersion + 1
        threads[conversationId] = Stored(trim(messages), next)
        next
    }

    /** Drops saved history for [conversationId]; the in-memory stores have no such call, so create a new one to start empty. */
    public fun clear(conversationId: String) {
        synchronized(threads) { threads.remove(conversationId) }
    }

    private fun trim(messages: List<Message>): List<Message> {
        var trimmed = if (messages.size > maxMessages) messages.takeLast(maxMessages) else messages
        while (trimmed.firstOrNull() is Message.ToolOutput) {
            trimmed = trimmed.drop(1)
        }
        return trimmed.toList()
    }
}
