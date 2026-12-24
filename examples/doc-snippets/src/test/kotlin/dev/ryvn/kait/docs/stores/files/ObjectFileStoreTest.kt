@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.stores.files

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FileContentPart
import dev.ryvn.kait.FileStore
import dev.ryvn.kait.test.FileStoreContract
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

// region contract-test
class ObjectFileStoreContractTest : FileStoreContract() {
    private lateinit var bucket: Bucket

    override fun createStore(clock: Clock): FileStore {
        bucket = MemoryBucket()
        return ObjectFileStore(bucket, clock)
    }

    override fun openSameStorage(clock: Clock): FileStore = ObjectFileStore(bucket, clock)
}
// endregion

class ObjectFileStoreTest {
    // region own-test
    @Test
    fun `an upload the storage fails half way leaves no file`(): Unit = runBlocking {
        val bucket = MemoryBucket()
        val bytes = ByteArray(100_000) { it.toByte() }
        val id = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val file = FileContentPart(id, bytes.size.toLong(), "application/octet-stream")

        bucket.failAfterBytes = 50_000
        assertThrows(IOException::class.java) {
            runBlocking { ObjectFileStore(bucket).save("run-1", file) { ByteArrayInputStream(bytes) } }
        }

        assertNull(ObjectFileStore(bucket).open("run-1", id))
    }
    // endregion
}

/** Stands for an object storage in these tests: an object is there only when its whole upload ended. */
class MemoryBucket : Bucket {
    private class Kept(val bytes: ByteArray, val runId: String, val savedAt: Instant)

    private val objects = ConcurrentHashMap<String, Kept>()
    var failAfterBytes: Int = Int.MAX_VALUE

    override fun putIfAbsent(key: String, content: InputStream, runId: String, savedAt: Instant): Boolean {
        if (objects.containsKey(key)) return false
        val bytes = content.readAllBytes()
        if (bytes.size > failAfterBytes) throw IOException("the connection to the storage was lost")
        return objects.putIfAbsent(key, Kept(bytes, runId, savedAt)) == null
    }

    override fun exists(key: String): Boolean = objects.containsKey(key)

    override fun get(key: String): InputStream? = objects[key]?.let { ByteArrayInputStream(it.bytes) }

    override fun delete(key: String): Boolean = objects.remove(key) != null

    override fun list(prefix: String): List<StoredObject> =
        objects.filterKeys { it.startsWith(prefix) }.map { StoredObject(it.key, it.value.runId, it.value.savedAt) }
}
