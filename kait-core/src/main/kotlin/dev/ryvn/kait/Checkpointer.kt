@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait


/** Stores conversation history by conversationId between runs. */
public interface Checkpointer {
    /** Returns saved history for [conversationId], or an empty list when none exists. */
    public suspend fun load(conversationId: String): List<Message>
    /** Replaces saved history for [conversationId] with [messages]. */
    public suspend fun save(conversationId: String, messages: List<Message>)

}

/** Bounded in-memory [Checkpointer]; history is lost on process exit, and agent saves are version-checked so a stale run fails with [ConversationVersionConflictException] instead of overwriting another run's turn. */
public class InMemoryCheckpointer(
    /** Maximum messages kept per conversation; default 100. */
    public val maxMessages: Int = 100,
    /** Maximum conversations kept, least-recently-used evicted; default 1000. */
    public val maxThreads: Int = 1_000,
) : Checkpointer {
    private class Stored(val messages: List<Message>, val version: Long)

    private val threads = object : LinkedHashMap<String, Stored>(16, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, Stored>,
        ): Boolean = size > maxThreads
    }

    init {
        require(maxMessages > 0) { "maxMessages must be positive." }
        require(maxThreads > 0) { "maxThreads must be positive." }
    }

    override suspend fun load(conversationId: String): List<Message> =
        synchronized(threads) { threads[conversationId]?.messages?.toList() ?: emptyList() }

    override suspend fun save(conversationId: String, messages: List<Message>) {
        synchronized(threads) {
            val next = (threads[conversationId]?.version ?: VersionedConversation.NO_VERSION) + 1
            threads[conversationId] = Stored(trim(messages), next)
        }
    }

    internal suspend fun loadVersioned(conversationId: String): VersionedConversation =
        synchronized(threads) {
            val stored = threads[conversationId]
                ?: return VersionedConversation(emptyList(), VersionedConversation.NO_VERSION)
            VersionedConversation(stored.messages.toList(), stored.version)
        }

    internal suspend fun saveVersioned(
        conversationId: String,
        messages: List<Message>,
        expectedVersion: Long,
    ): Long = synchronized(threads) {
        val actual = threads[conversationId]?.version ?: VersionedConversation.NO_VERSION
        if (actual != expectedVersion) {
            throw ConversationVersionConflictException(conversationId, expectedVersion, actual)
        }
        val next = expectedVersion + 1
        threads[conversationId] = Stored(trim(messages), next)
        next
    }

    /** Drops saved history for [conversationId]. */
    public fun clear(conversationId: String) {
        synchronized(threads) { threads.remove(conversationId) }
    }

    private fun trim(messages: List<Message>): List<Message> {
        var trimmed = if (messages.size > maxMessages) messages.takeLast(maxMessages) else messages
        while (trimmed.firstOrNull() is Message.ToolResult) {
            trimmed = trimmed.drop(1)
        }
        return trimmed.toList()
    }
}
