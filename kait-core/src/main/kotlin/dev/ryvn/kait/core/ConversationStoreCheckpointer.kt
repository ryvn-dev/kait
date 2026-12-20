package dev.ryvn.kait.core

import dev.ryvn.kait.CheckpointVersioning
import dev.ryvn.kait.Checkpointer
import dev.ryvn.kait.ConversationStore
import dev.ryvn.kait.ConversationVersionConflictException
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitRun
import dev.ryvn.kait.Message
import dev.ryvn.kait.VersionedConversation
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext

/**
 * [Checkpointer] over a [ConversationStore] so today's agent gets compare-and-set saves: its [versioning] is
 * [CheckpointVersioning.CompareAndSet] over [store], so the agent holds the version it loaded for the run, saves once
 * against that version, and surfaces a conflict as the typed [ConversationVersionConflictException] (KAIT-E124)
 * itself, never wrapped or re-run, also through a wrapper that forwards [versioning]. Direct calls of [load] and
 * [save] are version-checked too, per writer: a save expects the version its writer last loaded or saved. The writer
 * is the run inside a run, and the calling coroutine outside one, so two coroutines that loaded the same version
 * cannot both save. At most [maxTrackedRuns] writers are remembered, a coroutine's until it completes, and a save
 * whose writer is not remembered expects [VersionedConversation.NO_VERSION], so it conflicts instead of overwriting.
 * A caller that loads and saves in different coroutines holds the version itself: `store.load(id).version` and
 * `store.save(id, messages, version)`.
 */
@ExperimentalKaitApi
public class ConversationStoreCheckpointer(
    /** Store that holds the history and its versions. */
    public val store: ConversationStore,
    /** Maximum writers (runs, or coroutines outside a run) whose version is remembered, least-recently-used evicted; default 10000. */
    public val maxTrackedRuns: Int = 10_000,
) : Checkpointer {
    private data class WriterKey(val writer: Any, val conversationId: String)

    private val versions = object : LinkedHashMap<WriterKey, Long>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<WriterKey, Long>): Boolean =
            size > maxTrackedRuns
    }

    init {
        require(maxTrackedRuns > 0) { "maxTrackedRuns must be positive." }
    }

    /** Compare-and-set over [store]. */
    override val versioning: CheckpointVersioning = CheckpointVersioning.CompareAndSet(store)

    override suspend fun load(conversationId: String): List<Message> {
        val key = writerKey(conversationId)
        val loaded = store.load(conversationId)
        remember(key, loaded.version)
        return loaded.messages
    }

    override suspend fun save(conversationId: String, messages: List<Message>) {
        val key = writerKey(conversationId)
        val expected = key?.let { synchronized(versions) { versions[it] } } ?: VersionedConversation.NO_VERSION
        val saved = store.save(conversationId, messages, expected)
        remember(key, saved)
    }

    private fun remember(key: WriterKey?, version: Long) {
        if (key == null) return
        val added = synchronized(versions) { versions.put(key, version) == null }
        val writer = key.writer
        if (added && writer is Job) {
            writer.invokeOnCompletion { synchronized(versions) { versions.remove(key) } }
        }
    }

    private suspend fun writerKey(conversationId: String): WriterKey? {
        val context = currentCoroutineContext()
        val writer: Any = context[KaitRun]?.runId ?: context[Job] ?: return null
        return WriterKey(writer, conversationId)
    }
}
