package dev.ryvn.kait


public interface Checkpointer {
    public suspend fun load(conversationId: String): List<Message>
    public suspend fun save(conversationId: String, messages: List<Message>)

}

public class InMemoryCheckpointer(
    public val maxMessages: Int = 100,
    public val maxThreads: Int = 1_000,
) : Checkpointer {
    private val threads = object : LinkedHashMap<String, List<Message>>(16, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, List<Message>>,
        ): Boolean = size > maxThreads
    }

    init {
        require(maxMessages > 0) { "maxMessages must be positive." }
        require(maxThreads > 0) { "maxThreads must be positive." }
    }

    override suspend fun load(conversationId: String): List<Message> =
        synchronized(threads) { threads[conversationId]?.toList() ?: emptyList() }

    override suspend fun save(conversationId: String, messages: List<Message>) {
        synchronized(threads) { threads[conversationId] = trim(messages) }
    }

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
