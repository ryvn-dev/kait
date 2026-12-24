package dev.ryvn.kait.core

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FileContentPart
import dev.ryvn.kait.FileStore
import dev.ryvn.kait.SavedFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant

/**
 * Experimental: a [FileStore] in this process's memory, for tests and for an agent without an execution store. All
 * files together have at most [maxBytes]. A save that would go over forgets the files of finished runs, whole runs,
 * the run that finished longest ago first, and only as many as it needs; when the runs that are not finished leave no
 * room, it throws [IllegalStateException] and forgets nothing, as `InMemoryExecutionStore` does when it is full of
 * unfinished runs. Kait's runtime tells it which runs are finished; to a store used on its own every run is unfinished.
 */
@ExperimentalKaitApi
public class InMemoryFileStore(
    /** The most bytes all files together may have; default 256 MiB, not measured. */
    public val maxBytes: Long = 256L * 1024 * 1024,
    private val clock: Clock = Clock.systemUTC(),
) : FileStore {
    private class Stored(val bytes: ByteArray, val savedAt: Instant)

    private val lock = Any()
    private val files = HashMap<String, LinkedHashMap<String, Stored>>()
    private val finished = LinkedHashSet<String>()
    private var used = 0L

    init {
        require(maxBytes > 0) { "maxBytes must be positive, but was $maxBytes. Pass the most bytes the files may take in memory." }
    }

    /** Marks [runId] as finished: its files may be forgotten when room is needed, after those of runs that finished before it. */
    internal fun runFinished(runId: String) {
        synchronized(lock) {
            finished += runId
            val marks = finished.iterator()
            while (finished.size > MAX_FINISHED_MARKS && marks.hasNext()) if (marks.next() !in files) marks.remove()
        }
    }

    /** Forgets every file of [runId] and that it finished, for a run its execution store no longer keeps. */
    internal fun forgetRun(runId: String) {
        synchronized(lock) {
            used -= files.remove(runId)?.values?.sumOf { it.bytes.size.toLong() } ?: 0L
            finished -= runId
        }
    }

    override suspend fun save(runId: String, file: FileContentPart, content: () -> InputStream) {
        if (synchronized(lock) { files[runId]?.containsKey(file.id) == true }) return
        val bytes = withContext(Dispatchers.IO) { content().use { read(it, file) } }
        currentCoroutineContext().ensureActive()
        synchronized(lock) {
            val ofRun = files.getOrPut(runId) { LinkedHashMap() }
            if (file.id in ofRun) return
            try {
                makeRoom(bytes.size.toLong())
            } catch (full: IllegalStateException) {
                if (ofRun.isEmpty()) files.remove(runId)
                throw full
            }
            files.getOrPut(runId) { LinkedHashMap() }[file.id] = Stored(bytes, clock.instant())
            used += bytes.size
        }
    }

    private fun read(stream: InputStream, file: FileContentPart): ByteArray {
        val most = file.bytes.coerceAtMost(maxBytes)
        val bytes = stream.readNBytes((most + 1).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        require(bytes.size.toLong() == file.bytes) {
            if (file.bytes > maxBytes) {
                "File ${file.id} has ${file.bytes} bytes and this store holds $maxBytes in all, so it was not stored. Raise maxBytes of InMemoryFileStore, or save a smaller file."
            } else {
                "The content of file ${file.id} is not the ${file.bytes} bytes its part names, so nothing was stored. Pass the bytes the part was made from."
            }
        }
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        require(hash == file.id) { "The content has the SHA-256 $hash and the part names ${file.id}, so nothing was stored. Pass the bytes the part was made from." }
        return bytes
    }

    /** Forgets the files of finished runs, oldest finish first, until [needed] more bytes fit; throws and forgets nothing when they cannot. */
    private fun makeRoom(needed: Long) {
        if (used + needed <= maxBytes) return
        val going = mutableListOf<String>()
        var free = maxBytes - used
        for (runId in finished) {
            if (free >= needed) break
            val ofRun = files[runId] ?: continue
            if (ofRun.isEmpty()) continue
            free += ofRun.values.sumOf { it.bytes.size.toLong() }
            going += runId
        }
        check(free >= needed) {
            "InMemoryFileStore holds $used of its $maxBytes bytes in files of runs that are not finished, so a file of $needed bytes " +
                "was not stored and nothing was forgotten. Raise maxBytes, or delete the files of a run with delete(runId)."
        }
        for (runId in going) used -= files.remove(runId)!!.values.sumOf { it.bytes.size.toLong() }
    }

    override suspend fun open(runId: String, id: String): InputStream? =
        synchronized(lock) { files[runId]?.get(id) }?.let { ByteArrayInputStream(it.bytes) }

    override suspend fun delete(runId: String, ids: Set<String>?): Int = synchronized(lock) {
        val ofRun = files[runId] ?: return 0
        val gone = (ids ?: ofRun.keys.toSet()).mapNotNull { ofRun.remove(it) }
        used -= gone.sumOf { it.bytes.size.toLong() }
        if (ofRun.isEmpty()) files.remove(runId)
        gone.size
    }

    override suspend fun saved(before: Instant, after: SavedFile?, limit: Int): List<SavedFile> {
        require(limit > 0) { "limit must be positive; got $limit." }
        val order = compareBy<SavedFile>({ it.savedAt }, { it.runId }, { it.id })
        return synchronized(lock) {
            files.flatMap { (runId, ofRun) -> ofRun.map { (id, stored) -> SavedFile(runId, id, stored.savedAt) } }
        }.filter { it.savedAt < before && (after == null || order.compare(it, after) > 0) }.sortedWith(order).take(limit)
    }

    private companion object {
        const val MAX_FINISHED_MARKS = 10_000
    }
}
