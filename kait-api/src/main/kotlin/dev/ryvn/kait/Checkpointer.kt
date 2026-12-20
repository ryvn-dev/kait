package dev.ryvn.kait


/**
 * Stores conversation history by conversationId between runs. The agent loads once when a run starts and saves the
 * whole history once after it completes. One agent instance serializes runs on the same conversationId; runs in other
 * agent instances or processes are not serialized, so every checkpointer states with [versioning] whether a stale
 * save is refused: under [CheckpointVersioning.CompareAndSet] the agent loads and saves through that versioned store
 * and a stale save throws [ConversationVersionConflictException] (KAIT-E124); under
 * [CheckpointVersioning.LastWriterWins] the agent calls [load] and [save] and a concurrent turn can be lost. A
 * [ConversationVersionConflictException] reaches the caller unwrapped; any other exception from saving becomes
 * [CheckpointException] (KAIT-E106) with the answer on it.
 */
public interface Checkpointer {
    /** Returns saved history for [conversationId], or an empty list when none exists. */
    public suspend fun load(conversationId: String): List<Message>
    /** Replaces saved history for [conversationId] with [messages]; see the class KDoc for conflicts and failures. */
    public suspend fun save(conversationId: String, messages: List<Message>)

    /**
     * Whether the agent's save is a compare-and-set. It has no default, so a checkpointer says so explicitly: a
     * wrapper forwards it (`override val versioning get() = inner.versioning`, or `Checkpointer by inner`) and keeps
     * the wrapped checkpointer's compare-and-set; a checkpointer that cannot compare-and-set declares
     * [CheckpointVersioning.LastWriterWins] and accepts that a concurrent turn can be lost. Under
     * [CheckpointVersioning.CompareAndSet] the agent reads and writes the store it names, not [load] and [save], so a
     * wrapper that observes agent saves wraps that store.
     */
    public val versioning: CheckpointVersioning
}

/** How a [Checkpointer] saves a turn that another writer changed since the run loaded it. */
public sealed interface CheckpointVersioning {
    /**
     * The checkpointer cannot compare-and-set: the agent calls [Checkpointer.load] and [Checkpointer.save], and when
     * two runs in different agent instances or processes save one conversation, the later save replaces the earlier
     * turn (a lost update). Declare it only where that is acceptable.
     */
    public data object LastWriterWins : CheckpointVersioning

    /**
     * Experimental: the agent loads the history and its version from [store] when a run starts and saves against that
     * version when it completes, so a stale save throws [ConversationVersionConflictException] (KAIT-E124) and saves
     * nothing. A plain class: equal when the stores are equal.
     */
    @ExperimentalKaitApi
    public class CompareAndSet(
        /** Versioned store the agent loads from and saves to. */
        public val store: ConversationStore,
    ) : CheckpointVersioning {
        override fun equals(other: Any?): Boolean = other is CompareAndSet && store == other.store

        override fun hashCode(): Int = store.hashCode()

        override fun toString(): String = "CompareAndSet(store=$store)"
    }
}
