package dev.ryvn.kait


/**
 * Stores conversation history by conversationId between runs. The agent loads once when a run starts and saves the
 * whole history once after it completes. One agent instance serializes runs on the same conversationId; runs in other
 * agent instances or processes are not serialized, so a [save] that must not overwrite a newer turn should throw
 * [ConversationVersionConflictException] (KAIT-E124), as the built-in in-memory and conversation-store checkpointers
 * do. That exception reaches the caller unwrapped; any other exception from [save] becomes [CheckpointException]
 * (KAIT-E106) with the answer on it.
 */
public interface Checkpointer {
    /** Returns saved history for [conversationId], or an empty list when none exists. */
    public suspend fun load(conversationId: String): List<Message>
    /** Replaces saved history for [conversationId] with [messages]; see the class KDoc for conflicts and failures. */
    public suspend fun save(conversationId: String, messages: List<Message>)

}
