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
 * forwards [versioning]. A direct call of [save] is last-writer-wins. Versions come from one counter per
 * checkpointer and are never reused, also after [clear] or eviction.
 */
public class InMemoryCheckpointer(
    /** Maximum messages kept per conversation; default 100. */
    public val maxMessages: Int = 100,
    /**
     * Maximum conversations kept, least-recently-used evicted; default 1000. An evicted conversation loses its history.
     * A run that loaded it before the eviction fails its save with [ConversationVersionConflictException] (KAIT-E124),
     * whose message says the conversation is no longer stored, and a later save never gets one of its old versions.
     */
    public val maxConversations: Int = 1_000,
) : Checkpointer {
    /** Versions never repeat, even across [clear] and eviction. */
    private val history = InMemoryHistory(maxMessages, maxConversations)

    /** Compare-and-set over this checkpointer's history: the agent loads and saves through it, never through [save]. */
    override val versioning: CheckpointVersioning = CheckpointVersioning.CompareAndSet(
        object : ConversationStore {
            override suspend fun load(conversationId: String): VersionedConversation = history.load(conversationId)

            override suspend fun save(conversationId: String, messages: List<Message>, expectedVersion: Long): Long =
                history.compareAndSet(conversationId, messages, expectedVersion)

            override fun toString(): String = "InMemoryCheckpointer history"
        },
    )

    override suspend fun load(conversationId: String): List<Message> = history.load(conversationId).messages

    override suspend fun save(conversationId: String, messages: List<Message>) {
        history.overwrite(conversationId, messages)
    }

    /**
     * Drops saved history for [conversationId]; the in-memory stores have no such call, so create a new one to start
     * empty. A run that loaded the conversation before fails its save with KAIT-E124.
     */
    public fun clear(conversationId: String) {
        history.remove(conversationId)
    }
}
