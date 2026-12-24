@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FileContentPart
import dev.ryvn.kait.FileStore
import dev.ryvn.kait.test.FileStoreContract
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InMemoryFileStoreContractTest : FileStoreContract() {
    override fun createStore(clock: Clock): FileStore = InMemoryFileStore(clock = clock)
}

class InMemoryFileStoreTest {
    private fun bytesOf(seed: Int, size: Int): ByteArray = ByteArray(size) { (it * 31 + seed).toByte() }

    private fun partOf(bytes: ByteArray): FileContentPart =
        FileContentPart(MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }, bytes.size.toLong(), "application/octet-stream")

    private suspend fun InMemoryFileStore.put(runId: String, seed: Int, size: Int): FileContentPart =
        bytesOf(seed, size).let { bytes -> partOf(bytes).also { save(runId, it) { ByteArrayInputStream(bytes) } } }

    @Test
    fun `full of unfinished runs - the save is refused, nothing is forgotten, and the message names both ways out`() = runBlocking<Unit> {
        val store = InMemoryFileStore(maxBytes = 1_000)
        val first = store.put("run-1", 1, 600)

        val refused = assertFailsWith<IllegalStateException> { store.put("run-2", 2, 600) }

        assertTrue("maxBytes" in refused.message.orEmpty() && "delete" in refused.message.orEmpty(), refused.message)
        assertNotNull(store.open("run-1", first.id), "a file of a run that is not finished is never forgotten")
        assertEquals(1, store.saved(Instant.MAX).size)
        store.put("run-2", 3, 400)
    }

    @Test
    fun `over the limit - the files of the run that finished longest ago go first, whole runs, and only as many as needed`() = runBlocking<Unit> {
        val store = InMemoryFileStore(maxBytes = 1_000)
        val a = listOf(store.put("run-a", 1, 200), store.put("run-a", 2, 100))
        val b = store.put("run-b", 3, 300)
        val c = store.put("run-c", 4, 300)
        store.runFinished("run-b")
        store.runFinished("run-a")

        val d = store.put("run-d", 5, 350)

        assertNull(store.open("run-b", b.id), "run-b finished first, so its file went")
        a.forEach { assertNotNull(store.open("run-a", it.id), "run-a finished later and there was room without it") }
        assertNotNull(store.open("run-c", c.id))
        assertContentEquals(bytesOf(5, 350), store.open("run-d", d.id)!!.readBytes())

        store.put("run-d", 6, 300)
        a.forEach { assertNull(store.open("run-a", it.id), "a finished run goes whole") }
        assertFailsWith<IllegalStateException> { store.put("run-c", 7, 200) }
    }

    @Test
    fun `a file larger than the whole store is refused whatever is finished`() = runBlocking<Unit> {
        val store = InMemoryFileStore(maxBytes = 100)
        val kept = store.put("run-1", 1, 50)
        store.runFinished("run-1")

        assertFailsWith<IllegalStateException> { store.put("run-2", 2, 101) }

        assertNotNull(store.open("run-1", kept.id), "nothing is forgotten for a file that cannot fit")
    }

    @Test
    fun `a finished run can still save, and its files go before those of runs that are not finished`() = runBlocking<Unit> {
        val store = InMemoryFileStore(maxBytes = 500)
        store.runFinished("run-1")
        val late = store.put("run-1", 1, 300)

        val next = store.put("run-2", 2, 300)

        assertNull(store.open("run-1", late.id))
        assertNotNull(store.open("run-2", next.id))
    }

    @Test
    fun `a limit that is not positive is refused`() {
        assertFailsWith<IllegalArgumentException> { InMemoryFileStore(maxBytes = 0) }
    }
}
