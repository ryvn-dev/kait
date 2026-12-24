@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FileStore
import dev.ryvn.kait.FileStoreProvider
import dev.ryvn.kait.FileContentPart
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.SavedFile
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.StoredRun
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant

/**
 * Where one agent keeps the bytes of files: what its builder [set]; else the file store of its [executionStore] when
 * that is a [FileStoreProvider]; else, without an execution store, memory. Decided at the first use, so building an
 * agent opens nothing.
 */
internal class AgentFiles(private val set: FileStore?, private val executionStore: ExecutionStore?) {
    /** The files of the agent this one is a child agent of, which it uses when its own builder set no file store. */
    @Volatile
    private var parent: AgentFiles? = null

    private val followed: FileStore? by lazy {
        set ?: parent?.storeOrNull() ?: when (executionStore) {
            null -> InMemoryFileStore()
            is FileStoreProvider -> executionStore.fileStore
            else -> null
        }
    }

    /** The file store of the agent; KAIT-E247 when the execution store offers none and none was set. */
    fun store(): FileStore = followed ?: throw noFileStore(checkNotNull(executionStore))

    /** The file store of the agent, or null where [store] refuses. */
    fun storeOrNull(): FileStore? = followed

    /**
     * Makes this the files of a child agent of the agent of [parent]: without a file store of its own it keeps its files
     * where the parent does. False when it already follows another agent that keeps them elsewhere.
     */
    fun follow(parent: AgentFiles): Boolean {
        if (set != null) return true
        val before = this.parent
        if (before != null && before !== parent && before.storeOrNull() !== parent.storeOrNull()) return false
        this.parent = parent
        return true
    }

    /** The class name of the agent's file store for its manifest; null when it has none. */
    fun kind(): String? = storeOrNull()?.let { it::class.simpleName ?: "custom" }

    /** Tells the in-memory file store of an agent without an execution store that [runId] is over, so its files may make room. */
    fun runFinished(runId: String) {
        if (executionStore == null) (followed as? InMemoryFileStore)?.runFinished(runId)
    }
}

/** KAIT-E247: [executionStore] offers no file store and the builder set none, so a file has nowhere to go. */
private fun noFileStore(executionStore: ExecutionStore): KaitConfigurationException = KaitConfigurationException(
    "KAIT-E247",
    "The agent's execution store, ${executionStore.javaClass.name}, offers no file store and the builder sets none, so the file " +
        "was not kept. Add fileStore = ... to the agent's builder, such as fileStore = JdbcFileStore(dataSource, dialect) or a " +
        "FileStore of your own; or make the execution store a FileStoreProvider: one that wraps a store of Kait forwards it with " +
        "override val fileStore: FileStore get() = inner.fileStore.",
)

/** The file store of [agent], an agent `createAgent` of this module built; where its first file is refused, this throws. */
internal fun fileStoreOf(agent: Agent<*>): FileStore {
    val built = requireNotNull(builtInAgent(agent)) { "fileStoreOf needs an agent that createAgent of kait-core built; got ${agent.javaClass.name}." }
    return built.files.store()
}

/** Whether [id] has the form of a file id: 64 lower-case hex digits. */
internal fun isFileId(id: String): Boolean = id.length == 64 && id.all { it in '0'..'9' || it in 'a'..'f' }

/** Whether [runId] is one a file store takes: 1 to 255 characters of `[A-Za-z0-9._:-]`. */
internal fun isPlainRunId(runId: String): Boolean =
    runId.length in 1..255 && runId.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it in "._:-" }

/**
 * The file parts that [stored] names anywhere: in its state, where a turn keeps its messages and results, and in the
 * start and the end of each of its steps. Read leniently: whatever has the form of a file part counts as naming it.
 */
internal fun namedFiles(stored: StoredRun): List<FileContentPart> {
    val found = LinkedHashSet<FileContentPart>()
    fun scan(json: JsonElement?) {
        when (json) {
            is JsonObject -> {
                val payload = json["payload"] as? JsonObject
                if ((json["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content == FileContentPart.TYPE && payload != null) {
                    runCatching { FileContentPart.fromPayload(payload) }.getOrNull()?.let { found += it }
                }
                json.values.forEach(::scan)
            }
            is JsonArray -> json.forEach(::scan)
            else -> Unit
        }
    }
    scan(stored.run.state)
    for (step in stored.steps) {
        scan(step.intent)
        when (step) {
            is StepRecord.Completed -> scan(step.result)
            is StepRecord.Failed -> scan(step.error)
            is StepRecord.Started -> Unit
        }
    }
    return found.toList()
}

/**
 * Experimental: deletes the files in [fileStore] that no run in [executionStore] names any more, among those saved
 * before [savedBefore], and returns how many it deleted, at most [limit] in one call. A file goes when its run is gone
 * from the execution store, or is finished and names it in no step and not in its state; a run that is not finished
 * keeps every file, named or not, since a call of it may be about to name one. It needs no stop of the agents: run it
 * on a schedule after `deleteFinishedRuns`, and again while it returns [limit]. Choose [savedBefore] further back than a
 * run without a stored turn, as one of `invoke` is, needs its files: such a run is not in the execution store.
 *
 * One case can cost a file that is named: a run is deleted, a new run starts under the same run id while this call is
 * between its last look at the run and its delete, and that run's tool hands over the very bytes of an old file of the
 * deleted run. The new run then names a file that is gone, once, and `openFile` returns null for it. A run id that is
 * not used again, or `savedBefore` further back than a run id may be used again, rules it out.
 */
@ExperimentalKaitApi
public suspend fun deleteUnnamedFiles(executionStore: ExecutionStore, fileStore: FileStore, savedBefore: Instant, limit: Int = 1000): Int {
    require(limit > 0) { "limit must be positive; got $limit." }
    var deleted = 0
    var after: SavedFile? = null
    while (deleted < limit) {
        val page = fileStore.saved(savedBefore, after, UNNAMED_PAGE)
        if (page.isEmpty()) break
        after = page.last()
        for ((runId, saved) in page.groupBy { it.runId }) {
            if (deleted >= limit) break
            val stored = executionStore.loadRun(runId)
            val unnamed = when {
                stored == null -> saved.map { it.id }
                stored.run.status != RunStatus.Finished -> emptyList()
                else -> namedFiles(stored).mapTo(HashSet()) { it.id }.let { named -> saved.map { it.id }.filter { it !in named } }
            }.take(limit - deleted)
            if (unnamed.isEmpty()) continue
            // The run is read again: one that came back, or went on, since the page was read keeps its files.
            val now = executionStore.loadRun(runId)
            if ((stored == null) != (now == null) || (now != null && now.run.version != stored?.run?.version)) continue
            deleted += fileStore.delete(runId, unnamed.toSet())
        }
        if (page.size < UNNAMED_PAGE) break
    }
    return deleted
}

private const val UNNAMED_PAGE = 100
