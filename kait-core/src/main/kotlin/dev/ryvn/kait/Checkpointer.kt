package dev.ryvn.kait


public data class Checkpoint(
    public val messages: List<Message>,
    public val step: Int = 0,
    public val pendingToolCalls: List<ToolCall> = emptyList(),
)

public interface Checkpointer {
    public suspend fun load(threadId: String): List<Message>
    public suspend fun save(threadId: String, messages: List<Message>)

    public suspend fun loadCheckpoint(threadId: String): Checkpoint =
        Checkpoint(load(threadId))

    public suspend fun saveCheckpoint(threadId: String, checkpoint: Checkpoint) {
        save(threadId, checkpoint.messages)
    }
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

    override suspend fun load(threadId: String): List<Message> =
        synchronized(threads) { threads[threadId]?.toList() ?: emptyList() }

    override suspend fun save(threadId: String, messages: List<Message>) {
        synchronized(threads) { threads[threadId] = trim(messages) }
    }

    public fun clear(threadId: String) {
        synchronized(threads) { threads.remove(threadId) }
    }

    private fun trim(messages: List<Message>): List<Message> {
        var trimmed = if (messages.size > maxMessages) messages.takeLast(maxMessages) else messages
        while (trimmed.firstOrNull() is Message.ToolResult) {
            trimmed = trimmed.drop(1)
        }
        return trimmed.toList()
    }
}
