package dev.ryvn.kait


/** Stores conversation history by conversationId between runs. */
public interface Checkpointer {
    /** Returns saved history for [conversationId], or an empty list when none exists. */
    public suspend fun load(conversationId: String): List<Message>
    /** Replaces saved history for [conversationId] with [messages]. */
    public suspend fun save(conversationId: String, messages: List<Message>)

}
