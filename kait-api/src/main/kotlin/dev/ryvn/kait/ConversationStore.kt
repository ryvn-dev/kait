package dev.ryvn.kait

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

/**
 * Compare-and-set save rejected because the store holds [actualVersion], not [expectedVersion] (KAIT-E124); nothing
 * was saved and Kait never re-runs the turn. When [actualVersion] is 0 and [expectedVersion] is not, the conversation
 * is no longer stored (evicted, cleared or deleted after it was loaded), and the message says so. Stable, unlike the
 * store: `invoke` with the default checkpointer throws it, so callers can catch it by type without opt-in.
 */
public class ConversationVersionConflictException(
    /** Conversation whose save was rejected. */
    public val conversationId: String,
    /** Version the rejected save expected to replace. */
    public val expectedVersion: Long,
    /** Version found in the store when the save was rejected; 0 when nothing is stored. */
    public val actualVersion: Long,
) : KaitException(
    versionConflictMessage(conversationId, expectedVersion, actualVersion),
    outcome = RunOutcome.CheckpointFailure,
    code = "KAIT-E124",
)

private fun versionConflictMessage(conversationId: String, expectedVersion: Long, actualVersion: Long): String {
    val cause = if (actualVersion == 0L && expectedVersion != 0L) {
        "Conversation '$conversationId' is no longer stored: it was evicted, cleared or deleted after version " +
            "$expectedVersion was loaded, and this save was not applied."
    } else {
        "Conversation '$conversationId' is at version $actualVersion, not the expected version " +
            "$expectedVersion: another writer saved first and this save was not applied."
    }
    return "$cause Reload the conversation and decide whether to apply this turn again; Kait does not re-run it, " +
        "because its tools may already have run. A turn that was started with a run id stays open: finishRun(runId) closes it."
}
