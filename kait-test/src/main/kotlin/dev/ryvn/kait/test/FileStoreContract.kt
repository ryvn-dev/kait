@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FileContentPart
import dev.ryvn.kait.FileStore
import dev.ryvn.kait.SavedFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * JUnit 5 contract every [FileStore] must pass; extend it, implement [createStore], and declare JUnit Jupiter (API and
 * engine) for your tests. Override [openSameStorage] to return a store on a new client over the same storage, so the
 * cases with two writers and two readers cross instances. It checks the nine rules of docs/stores.md: a save is whole
 * or absent, a second save changes nothing, the content may be read more than once and must be the bytes the part
 * names, the key is the run and the id, a file that is not there is null, the bytes come back as they were saved,
 * delete can be repeated, the listing returns each file once, and ids are data. It cannot cut your storage's
 * connection: write one test of your own that a save your storage fails half way leaves no file.
 */
@ExperimentalKaitApi
public abstract class FileStoreContract {

    /** Creates a store over new, empty storage that reads time from [clock]; called before each test. */
    protected abstract fun createStore(clock: Clock): FileStore

    /** Opens another store over the storage of the last [createStore], as a second process would; the default reuses it. */
    protected open fun openSameStorage(clock: Clock): FileStore = store

    /** Releases the storage after each test. */
    protected open fun disposeStore() {}

    /** The largest file the cases save, 3 MiB by default so that it spans parts of a store that splits files; lower it for a slow storage. */
    protected open val largeFileBytes: Int get() = 3 * 1024 * 1024 + 17

    private val clock = FileStoreClock(Instant.parse("2026-01-05T09:00:00Z"))
    private lateinit var store: FileStore
    private val second: FileStore by lazy { openSameStorage(clock) }

    /** Calls [createStore]. Public only because JUnit runs it; do not call it. */
    @BeforeEach
    public fun openStore() {
        store = createStore(clock)
    }

    /** Calls [disposeStore]. Public only because JUnit runs it; do not call it. */
    @AfterEach
    public fun closeStore() {
        disposeStore()
    }

    private fun bytesOf(seed: Int, size: Int): ByteArray = ByteArray(size).also { Random(seed.toLong()).nextBytes(it) }

    private fun partOf(bytes: ByteArray): FileContentPart =
        FileContentPart(MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }, bytes.size.toLong(), "application/octet-stream")

    private suspend fun FileStore.put(runId: String, bytes: ByteArray): FileContentPart =
        partOf(bytes).also { part -> save(runId, part) { ByteArrayInputStream(bytes) } }

    private suspend fun FileStore.read(runId: String, id: String): ByteArray? =
        open(runId, id)?.let { stream -> withContext(Dispatchers.IO) { stream.use { it.readBytes() } } }

    private suspend fun FileStore.everySaved(before: Instant, pageSize: Int): List<SavedFile> {
        val all = mutableListOf<SavedFile>()
        while (true) {
            val page = saved(before, all.lastOrNull(), pageSize)
            assertTrue(page.size <= pageSize, "a page of $pageSize held ${page.size} files")
            all += page
            if (page.size < pageSize) return all
        }
    }

    /** Rule 6: what was saved comes back, byte for byte, for a file of no bytes, a small one and one of several megabytes. */
    @Test
    public fun `a file is read back as it was saved`(): Unit = runBlocking {
        for (bytes in listOf(ByteArray(0), bytesOf(1, 1), bytesOf(2, 70_000), bytesOf(3, largeFileBytes))) {
            val part = store.put("run-1", bytes)

            assertArrayEquals(bytes, second.read("run-1", part.id), "a file of ${bytes.size} bytes")
        }
    }

    /** Rule 6: readers do not share a position. */
    @Test
    public fun `two readers at once each get every byte`(): Unit = runBlocking {
        val bytes = bytesOf(4, largeFileBytes)
        val part = store.put("run-1", bytes)

        val read = withContext(Dispatchers.IO) { List(4) { reader -> async { (if (reader % 2 == 0) store else second).read("run-1", part.id) } }.awaitAll() }

        read.forEach { assertArrayEquals(bytes, it) }
    }

    /** Rule 5. */
    @Test
    public fun `a file that is not there is null, not an exception`(): Unit = runBlocking {
        val part = store.put("run-1", bytesOf(5, 100))

        assertNull(store.open("run-1", partOf(bytesOf(6, 100)).id), "an id nothing was saved under")
        assertNull(store.open("run-2", part.id), "the id of another run's file")
        assertNull(store.open("run-1", "not-an-id"), "text that is no id")
    }

    /** Rule 4: equal bytes under two runs are two files. */
    @Test
    public fun `the same bytes under two runs are two files, and deleting one leaves the other`(): Unit = runBlocking {
        val bytes = bytesOf(7, 5_000)
        val part = store.put("run-1", bytes)
        store.put("run-2", bytes)

        assertEquals(1, store.delete("run-1"))

        assertNull(store.open("run-1", part.id))
        assertArrayEquals(bytes, store.read("run-2", part.id))
    }

    /** Rule 2: the first save wins and a second one is no error. */
    @Test
    public fun `a second save of a file changes nothing and is no error`(): Unit = runBlocking {
        val bytes = bytesOf(8, 5_000)
        val part = store.put("run-1", bytes)
        val first = store.saved(Instant.MAX, limit = 10).single()
        clock.advance(Duration.ofMinutes(5))

        second.save("run-1", part) { ByteArrayInputStream(bytes) }
        second.save("run-1", part) { throw IOException("the content of a file that is already there need not be readable") }

        assertArrayEquals(bytes, store.read("run-1", part.id))
        assertEquals(listOf(first), store.saved(Instant.MAX, limit = 10), "still one file, with the time of its first save")
    }

    /** Rule 2 with two writers: one file, whole. */
    @Test
    public fun `two saves of the same file at once leave one whole file`(): Unit = runBlocking {
        val bytes = bytesOf(9, largeFileBytes)
        val part = partOf(bytes)

        withContext(Dispatchers.IO) {
            listOf(store, second, store, second).map { writer -> async { writer.save("run-1", part) { ByteArrayInputStream(bytes) } } }.awaitAll()
        }

        assertArrayEquals(bytes, store.read("run-1", part.id))
        assertEquals(1, store.saved(Instant.MAX, limit = 10).size)
    }

    /** Rule 3: a store may ask for the content again, and must not keep bytes the part does not name. */
    @Test
    public fun `content that is longer, shorter or other bytes than the part names is refused and nothing is stored`(): Unit = runBlocking {
        val bytes = bytesOf(10, 4_000)
        val part = partOf(bytes)
        val wrong = mapOf(
            "one byte more" to bytes + 1,
            "one byte less" to bytes.copyOf(bytes.size - 1),
            "other bytes of the same length" to bytes.copyOf().also { it[100] = (it[100] + 1).toByte() },
            "nothing" to ByteArray(0),
        )

        for ((what, content) in wrong) {
            try {
                store.save("run-1", part) { ByteArrayInputStream(content) }
                fail<Unit>("a save of $what was not refused")
            } catch (refused: IllegalArgumentException) {
                assertTrue(refused.message.orEmpty().isNotBlank())
            }
            assertNull(store.open("run-1", part.id), "after a refused save of $what")
        }
        assertEquals(emptyList<SavedFile>(), store.saved(Instant.MAX, limit = 10))
        store.save("run-1", part) { ByteArrayInputStream(bytes) }
        assertArrayEquals(bytes, store.read("run-1", part.id), "the right bytes are stored afterwards")
    }

    /** Rule 1: a source that fails half way leaves no file, and the next save works. */
    @Test
    public fun `a save whose content fails half way leaves no file`(): Unit = runBlocking {
        val bytes = bytesOf(11, largeFileBytes)
        val part = partOf(bytes)
        val opened = AtomicInteger()

        try {
            store.save("run-1", part) { opened.incrementAndGet(); FailingAfter(bytes, bytes.size / 2) }
            fail<Unit>("the failure of the content was swallowed")
        } catch (failure: IOException) {
            assertTrue(opened.get() >= 1)
        }

        assertNull(second.open("run-1", part.id))
        assertEquals(emptyList<SavedFile>(), second.saved(Instant.MAX, limit = 10))
        store.save("run-1", part) { ByteArrayInputStream(bytes) }
        assertArrayEquals(bytes, second.read("run-1", part.id))
    }

    /** Rule 1: a save that is cancelled while it reads leaves no file. */
    @Test
    public fun `a save that is cancelled half way leaves no file`(): Unit = runBlocking {
        val bytes = bytesOf(12, largeFileBytes)
        val part = partOf(bytes)
        val halfRead = CountDownLatch(1)
        val release = CountDownLatch(1)

        val saving = launch(Dispatchers.IO) {
            store.save("run-1", part) { PausingAt(bytes, bytes.size / 2, halfRead, release) }
        }
        assertTrue(withContext(Dispatchers.IO) { halfRead.await(30, TimeUnit.SECONDS) }, "the store never read half of the content")
        assertNull(second.open("run-1", part.id), "half a file is not a file")
        saving.cancel()
        release.countDown()
        saving.join()

        assertTrue(saving.isCancelled, "the save went on after it was cancelled")
        assertNull(second.open("run-1", part.id))
        store.save("run-1", part) { ByteArrayInputStream(bytes) }
        assertArrayEquals(bytes, second.read("run-1", part.id))
    }

    /** Rule 7. */
    @Test
    public fun `delete says how many files there were, can be repeated, and the id can be saved again`(): Unit = runBlocking {
        val kept = store.put("run-1", bytesOf(13, 10))
        val gone = listOf(store.put("run-1", bytesOf(14, 10)), store.put("run-1", bytesOf(15, 3_000_000.coerceAtMost(largeFileBytes))))
        store.put("run-2", bytesOf(13, 10))

        assertEquals(2, store.delete("run-1", gone.map { it.id }.toSet() + "not-an-id"))
        assertEquals(0, second.delete("run-1", gone.map { it.id }.toSet()))
        gone.forEach { assertNull(store.open("run-1", it.id)) }
        assertNotNull(store.read("run-1", kept.id))
        assertEquals(0, store.delete("run-1", emptySet()), "an empty set names no file")

        val again = store.put("run-1", bytesOf(14, 10))
        assertArrayEquals(bytesOf(14, 10), store.read("run-1", again.id))
        assertEquals(2, store.delete("run-1"))
        assertEquals(0, store.delete("run-1"))
        assertEquals(0, store.delete("run-never-seen"))
        assertNotNull(store.read("run-2", kept.id), "the other run keeps its file")
    }

    /** Rule 8: oldest first, each file once over the pages, and only those saved before the time asked for. */
    @Test
    public fun `the listing returns each file saved before a time once, oldest first, over pages of any size`(): Unit = runBlocking {
        val start = clock.instant()
        val expected = mutableListOf<Pair<String, String>>()
        repeat(7) { at ->
            val runId = "run-${at % 3}"
            expected += runId to store.put(runId, bytesOf(100 + at, 50)).id
            if (at != 3) clock.advance(Duration.ofSeconds(10))
        }
        val end = clock.instant()

        for (pageSize in listOf(1, 2, 3, 7, 50)) {
            val listed = second.everySaved(end, pageSize)
            assertEquals(expected.toSet(), listed.map { it.runId to it.id }.toSet(), "pages of $pageSize")
            assertEquals(7, listed.size, "each file once in pages of $pageSize")
            assertEquals(listed.map { it.savedAt }.sorted(), listed.map { it.savedAt }, "oldest first in pages of $pageSize")
        }
        assertEquals(emptyList<SavedFile>(), store.saved(start, limit = 10), "nothing was saved before the first save")
        assertEquals(expected.take(2).toSet(), store.everySaved(start.plusSeconds(20), 5).map { it.runId to it.id }.toSet(), "saved before the third")
        assertEquals(start, store.saved(end, limit = 1).single().savedAt, "the time is the store's clock at the save")
    }

    /** Rule 8: a listing that runs while files come and go still returns every file that stayed. */
    @Test
    public fun `files saved and deleted during a listing do not hide a file that was there all along`(): Unit = runBlocking {
        val stayed = (0 until 6).map { at -> ("run-a" to store.put("run-a", bytesOf(200 + at, 20)).id).also { clock.advance(Duration.ofSeconds(1)) } }
        val end = clock.instant()
        val seen = mutableListOf<SavedFile>()

        while (true) {
            val page = store.saved(end, seen.lastOrNull(), 2)
            seen += page
            val came = second.put("run-b", bytesOf(300 + seen.size, 20))
            second.delete("run-b", setOf(came.id))
            if (page.size < 2) break
        }

        assertEquals(stayed, seen.filter { it.runId == "run-a" }.map { it.runId to it.id })
    }

    /** Rule 9: the text of a run id or an id is never a path or a statement. */
    @Test
    public fun `run ids and ids are data`(): Unit = runBlocking {
        val hostile = listOf("../run-1", "run-1/../run-2", "a/b", "a\\b", "run 1", "o'brien", "%", "run-1%", "x;DROP", "caf\u00e9", "RUN-1", "run-1")
        val parts = hostile.mapIndexed { at, runId -> runId to store.put(runId, bytesOf(400 + at, 30)) }

        for ((at, pair) in parts.withIndex()) {
            val (runId, part) = pair
            assertArrayEquals(bytesOf(400 + at, 30), second.read(runId, part.id), "the file of run '$runId'")
            for ((other, _) in parts) if (other != runId) assertNull(store.open(other, part.id), "run '$other' reads the file of run '$runId'")
        }
        for (id in listOf("../" + parts[0].second.id, parts[0].second.id + "/..", "%", "", "' OR '1'='1")) {
            assertNull(store.open(parts[0].first, id), "the id '$id'")
        }
        assertEquals(1, store.delete("%"), "a run id that is a pattern elsewhere deletes its own file only")
        assertEquals(hostile.size - 1, store.saved(Instant.MAX, limit = 100).size)
    }

    private class FailingAfter(bytes: ByteArray, private val limit: Int) : InputStream() {
        private val inner = ByteArrayInputStream(bytes)
        private var read = 0

        override fun read(): Int = if (read++ >= limit) throw IOException("the source failed half way") else inner.read()

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (read >= limit) throw IOException("the source failed half way")
            return inner.read(buffer, offset, minOf(length, limit - read)).also { if (it > 0) read += it }
        }
    }

    private class PausingAt(bytes: ByteArray, private val limit: Int, private val reached: CountDownLatch, private val release: CountDownLatch) : InputStream() {
        private val inner = ByteArrayInputStream(bytes)
        private var read = 0

        private fun pause() {
            if (read < limit) return
            reached.countDown()
            if (!release.await(60, TimeUnit.SECONDS)) throw IOException("nobody released the paused content")
        }

        override fun read(): Int {
            pause()
            return inner.read().also { if (it >= 0) read++ }
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            pause()
            val most = if (read < limit) minOf(length, limit - read) else length
            return inner.read(buffer, offset, most).also { if (it > 0) read += it }
        }
    }

    private class FileStoreClock(@Volatile private var now: Instant) : Clock() {
        fun advance(by: Duration) {
            now = now.plus(by)
        }

        override fun getZone(): java.time.ZoneId = java.time.ZoneOffset.UTC

        override fun withZone(zone: java.time.ZoneId): Clock = this

        override fun instant(): Instant = now
    }
}
