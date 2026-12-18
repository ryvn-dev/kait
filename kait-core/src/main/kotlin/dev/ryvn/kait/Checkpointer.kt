package dev.ryvn.kait

import java.util.concurrent.ConcurrentHashMap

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
) : Checkpointer {
    private val threads = ConcurrentHashMap<String, List<Message>>()

    init {
        require(maxMessages > 0) { "maxMessages must be positive." }
    }

    override suspend fun load(threadId: String): List<Message> =
        threads[threadId]?.toList() ?: emptyList()

    override suspend fun save(threadId: String, messages: List<Message>) {
        threads[threadId] = trim(messages)
    }

    public fun clear(threadId: String) {
        threads.remove(threadId)
    }

    private fun trim(messages: List<Message>): List<Message> {
        var trimmed = if (messages.size > maxMessages) messages.takeLast(maxMessages) else messages
        while (trimmed.firstOrNull() is Message.ToolResult) {
            trimmed = trimmed.drop(1)
        }
        return trimmed.toList()
    }
}
