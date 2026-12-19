package dev.ryvn.kait

import kotlinx.coroutines.currentCoroutineContext

/** Versioned conversation history: [save] is a compare-and-set that throws [ConversationVersionConflictException] instead of overwriting another writer's version. */
@ExperimentalKaitApi
public interface ConversationStore {
    /** Returns the stored messages and version for [conversationId], or no messages at [VersionedConversation.NO_VERSION] when nothing is stored. */
    public suspend fun load(conversationId: String): VersionedConversation

    /** Replaces the history only when the stored version equals [expectedVersion] and returns the new, greater version; otherwise saves nothing and throws [ConversationVersionConflictException], and a negative [expectedVersion] throws [IllegalArgumentException]. */
    public suspend fun save(conversationId: String, messages: List<Message>, expectedVersion: Long): Long
}

/** Messages of one conversation and the [version] they were stored at. */
@ExperimentalKaitApi
public data class VersionedConversation(
    /** Stored messages, oldest first; empty when nothing is stored. */
    public val messages: List<Message>,
    /** Stored version, or [NO_VERSION] when nothing is stored. */
    public val version: Long,
) {
    /** Holds the version of a conversation that was never saved. */
    public companion object {
        /** Version 0 of a conversation that was never saved; pass it to [ConversationStore.save] to create the conversation. */
        public const val NO_VERSION: Long = 0L
    }
}

/** Compare-and-set save rejected because the store holds [actualVersion], not [expectedVersion] (KAIT-E123); nothing was saved and Kait never re-runs the turn. */
@ExperimentalKaitApi
public class ConversationVersionConflictException(
    /** Conversation whose save was rejected. */
    public val conversationId: String,
    /** Version the rejected save expected to replace. */
    public val expectedVersion: Long,
    /** Version found in the store when the save was rejected; 0 when nothing is stored. */
    public val actualVersion: Long,
) : KaitException(
    "Conversation '$conversationId' is at version $actualVersion, not the expected version " +
        "$expectedVersion: another writer saved first and this save was not applied. Reload the " +
        "conversation and decide whether to apply this turn again; Kait does not re-run it, " +
        "because its tools may already have run.",
    outcome = RunOutcome.CheckpointFailure,
    code = "KAIT-E123",
)

/** Bounded, thread-safe in-memory [ConversationStore]; history and versions are lost on process exit and on eviction. */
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
        while (trimmed.firstOrNull() is Message.ToolResult) {
            trimmed = trimmed.drop(1)
        }
        return trimmed.toList()
    }
}

/**
 * [Checkpointer] over a [ConversationStore] so today's agent gets compare-and-set saves: each save expects the version
 * the same run last loaded or saved and throws [ConversationVersionConflictException] rather than overwrite, which the
 * agent currently reports as a [CheckpointException] (KAIT-E106) whose cause is the conflict; versions are remembered per
 * run for at most [maxTrackedRuns] runs, and a save whose run was evicted expects [VersionedConversation.NO_VERSION], so it
 * conflicts instead of overwriting.
 */
@ExperimentalKaitApi
public class ConversationStoreCheckpointer(
    /** Store that holds the history and its versions. */
    public val store: ConversationStore,
    /** Maximum runs whose loaded version is remembered until their save, least-recently-used evicted; default 10000. */
    public val maxTrackedRuns: Int = 10_000,
) : Checkpointer {
    private data class RunKey(val runId: String?, val conversationId: String)

    private val versions = object : LinkedHashMap<RunKey, Long>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<RunKey, Long>): Boolean =
            size > maxTrackedRuns
    }

    init {
        require(maxTrackedRuns > 0) { "maxTrackedRuns must be positive." }
    }

    override suspend fun load(conversationId: String): List<Message> {
        val key = runKey(conversationId)
        val loaded = store.load(conversationId)
        synchronized(versions) { versions[key] = loaded.version }
        return loaded.messages
    }

    override suspend fun save(conversationId: String, messages: List<Message>) {
        val key = runKey(conversationId)
        val expected = synchronized(versions) { versions[key] } ?: VersionedConversation.NO_VERSION
        val saved = store.save(conversationId, messages, expected)
        synchronized(versions) { versions[key] = saved }
    }

    private suspend fun runKey(conversationId: String): RunKey =
        RunKey(currentCoroutineContext()[KaitRun]?.id, conversationId)
}
