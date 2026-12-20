package dev.ryvn.kait.core

import dev.ryvn.kait.CheckpointVersioning
import dev.ryvn.kait.Checkpointer
import dev.ryvn.kait.ConversationStore
import dev.ryvn.kait.ConversationVersionConflictException
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitRun
import dev.ryvn.kait.Message
import dev.ryvn.kait.VersionedConversation
import kotlinx.coroutines.currentCoroutineContext

/**
 * [Checkpointer] over a [ConversationStore] so today's agent gets compare-and-set saves: its [versioning] is
 * [CheckpointVersioning.CompareAndSet] over [store], so the agent holds the version it loaded for the run, saves once
 * against that version, and surfaces a conflict as the typed [ConversationVersionConflictException] (KAIT-E124)
 * itself, never wrapped or re-run, also through a wrapper that forwards [versioning]. Direct calls of [load] and
 * [save] are version-checked too: versions are remembered per run for at most [maxTrackedRuns] runs, and a save whose
 * run was evicted expects [VersionedConversation.NO_VERSION], so it conflicts instead of overwriting.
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

    /** Compare-and-set over [store]. */
    override val versioning: CheckpointVersioning = CheckpointVersioning.CompareAndSet(store)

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
        RunKey(currentCoroutineContext()[KaitRun]?.runId, conversationId)
}
