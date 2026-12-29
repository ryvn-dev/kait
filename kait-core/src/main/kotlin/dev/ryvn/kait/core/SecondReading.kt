@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FileContentPart
import dev.ryvn.kait.FileStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The reading of [source] a file store makes: hashed again, since a path or a function can give other bytes than the first
 * time. A store may open the source more than once and may stop before its end, which alone says nothing about the source.
 */
internal class SecondReading(private val source: () -> InputStream) {
    private val streams = CopyOnWriteArrayList<Watched>()

    /** What the source threw, to tell it from what the store threw. */
    @Volatile
    var failure: Exception? = null
        private set

    fun open(): InputStream = noting { Watched(source()) }.also { streams += it }

    /** Whether the source gave other bytes than the [bytes] with the hash [id]; a store that stopped reading before their end does not say so. */
    fun changedFrom(id: String, bytes: Long): Boolean = streams.any { (it.ended || it.count >= bytes) && it.hash != id }

    /**
     * Whether [store], whose save returned, has the file [part] of [runId]. It is believed when it read all the bytes once,
     * or none because the file was there. One that only began to read may have found the file there meanwhile: it is asked.
     */
    suspend fun isIn(store: FileStore, runId: String, part: FileContentPart): Boolean {
        if (streams.isEmpty() || streams.any { it.hash == part.id }) return true
        val stored = store.open(runId, part.id) ?: return false
        return withContext(Dispatchers.IO) { stored.use { Hashed.of(it, part.bytes) { _, _ -> } } }?.id == part.id
    }

    private inline fun <T> noting(read: () -> T): T = try {
        read()
    } catch (e: Exception) {
        failure = e
        throw e
    }

    /** Has no mark to go back to, and skips by reading, so the hash is that of the bytes in their order. */
    private inner class Watched(private val stream: InputStream) : InputStream() {
        private val digest = MessageDigest.getInstance("SHA-256")
        var count = 0L
            private set
        var ended = false
            private set

        /** The hash of what was read, asked for once the store is done. */
        val hash: String by lazy { hex(digest.digest()) }

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(target: ByteArray, offset: Int, length: Int): Int {
            val read = noting { stream.read(target, offset, length) }
            if (read < 0) {
                ended = true
            } else {
                digest.update(target, offset, read)
                count += read
            }
            return read
        }

        override fun available(): Int = stream.available()

        override fun close() = stream.close()
    }
}

/** The failure of a [store] that returned from the save of [part] without having the file. */
internal fun notStored(store: FileStore, part: FileContentPart): IllegalStateException = IllegalStateException(
    "The file store ${store::class.simpleName ?: "of the agent"} returned from save and does not have its bytes: it read a part of file " +
        "${part.id}, which has ${part.bytes} bytes. Fix its save, which stores a file whole or throws; FileStoreContract of kait-test checks it.",
)
