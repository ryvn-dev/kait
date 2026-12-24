@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.stores.files

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FileContentPart
import dev.ryvn.kait.FileStore
import dev.ryvn.kait.SavedFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant

// region bucket
/** What the store below needs from an object storage client; yours has these under other names. */
interface Bucket {
    /** Uploads one object, visible only once the whole upload ended; false, and nothing changed, when the key is taken. */
    fun putIfAbsent(key: String, content: InputStream, runId: String, savedAt: Instant): Boolean

    fun exists(key: String): Boolean

    fun get(key: String): InputStream?

    fun delete(key: String): Boolean

    fun list(prefix: String): List<StoredObject>
}

class StoredObject(val key: String, val runId: String, val savedAt: Instant)
// endregion

// region object-file-store
class ObjectFileStore(private val bucket: Bucket, private val clock: Clock = Clock.systemUTC()) : FileStore {

    override suspend fun save(runId: String, file: FileContentPart, content: () -> InputStream): Unit = withContext(Dispatchers.IO) {
        val job = coroutineContext.job
        if (bucket.exists(key(runId, file.id))) return@withContext
        content().use { bytes ->
            bucket.putIfAbsent(key(runId, file.id), Checked(bytes, file, job), runId, clock.instant())
        }
    }

    override suspend fun open(runId: String, id: String): InputStream? = withContext(Dispatchers.IO) {
        if (isId(id)) bucket.get(key(runId, id)) else null
    }

    override suspend fun delete(runId: String, ids: Set<String>?): Int = withContext(Dispatchers.IO) {
        val keys = ids?.filter(::isId)?.map { key(runId, it) } ?: bucket.list(prefix(runId)).map { it.key }
        keys.count { bucket.delete(it) }
    }

    override suspend fun saved(before: Instant, after: SavedFile?, limit: Int): List<SavedFile> = withContext(Dispatchers.IO) {
        val order = compareBy<SavedFile>({ it.savedAt }, { it.runId }, { it.id })
        bucket.list("")
            .map { SavedFile(it.runId, it.key.substringAfter('/'), it.savedAt) }
            .filter { it.savedAt < before && (after == null || order.compare(it, after) > 0) }
            .sortedWith(order)
            .take(limit)
    }

    // The run id is hashed: its text never becomes part of a key.
    private fun prefix(runId: String): String = hex(MessageDigest.getInstance("SHA-256").digest(runId.toByteArray())) + "/"

    private fun key(runId: String, id: String): String = prefix(runId) + id

    private fun isId(id: String): Boolean = id.length == 64 && id.all { it in '0'..'9' || it in 'a'..'f' }
}

/** Fails the upload at its last byte when the bytes are not the ones the part names, or the save was cancelled. */
private class Checked(private val bytes: InputStream, private val file: FileContentPart, private val job: Job) : InputStream() {
    private val digest = MessageDigest.getInstance("SHA-256")
    private var count = 0L

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val read = bytes.read(buffer, offset, length)
        if (read > 0) {
            digest.update(buffer, offset, read)
            count += read
            require(count <= file.bytes) { "The content of file ${file.id} is longer than its ${file.bytes} bytes. Pass the bytes the part was made from." }
        }
        if (read < 0) {
            require(count == file.bytes && hex(digest.digest()) == file.id) {
                "The content of file ${file.id} is not the ${file.bytes} bytes with that SHA-256. Pass the bytes the part was made from."
            }
            if (!job.isActive) throw CancellationException("The save was cancelled.")
        }
        return read
    }
}

private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
// endregion
