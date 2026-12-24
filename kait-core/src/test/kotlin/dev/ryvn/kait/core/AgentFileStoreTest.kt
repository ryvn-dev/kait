@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FileContentPart
import dev.ryvn.kait.FileStore
import dev.ryvn.kait.FileStoreProvider
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Which file store an agent keeps its files in, and what the in-memory execution store does with the files of its runs. */
class AgentFileStoreTest {
    private fun agent(executionStore: ExecutionStore? = null, fileStore: FileStore? = null) = createAgent {
        model = FakeModel.scripted("done")
        this.executionStore = executionStore
        this.fileStore = fileStore
    }

    private fun bytesOf(seed: Int, size: Int): ByteArray = ByteArray(size).also { java.util.Random(seed.toLong()).nextBytes(it) }

    private suspend fun FileStore.put(runId: String, bytes: ByteArray): FileContentPart {
        val id = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        return FileContentPart(id, bytes.size.toLong(), "application/octet-stream").also { save(runId, it) { ByteArrayInputStream(bytes) } }
    }

    /** An execution store as a user wrote it before file stores: it forwards what it knows. */
    private class Wrapping(inner: ExecutionStore) : ExecutionStore by inner

    private class Forwarding(private val inner: InMemoryExecutionStore) : ExecutionStore by inner, FileStoreProvider {
        override val fileStore: FileStore get() = inner.fileStore
    }

    @Test
    fun `the file store the builder sets is used, whatever the execution store`() {
        val set = InMemoryFileStore()

        for (executionStore in listOf(null, InMemoryExecutionStore(), Wrapping(InMemoryExecutionStore()))) {
            assertSame(set, fileStoreOf(agent(executionStore, fileStore = set)), "with the execution store $executionStore")
        }
    }

    @Test
    fun `without an execution store the files are kept in memory, in a store of the agent's own`() = runBlocking<Unit> {
        val one = agent()
        val other = agent()

        val store = fileStoreOf(one)

        assertIs<InMemoryFileStore>(store)
        assertSame(store, fileStoreOf(one), "the same store on every call")
        assertNotSame(store, fileStoreOf(other), "another agent has another")
        val part = store.put("run-1", bytesOf(1, 100))
        assertContentEquals(bytesOf(1, 100), fileStoreOf(one).open("run-1", part.id)!!.readBytes())
    }

    @Test
    fun `an execution store that has a file store gives it to the agent`() {
        val executionStore = InMemoryExecutionStore()

        assertSame(executionStore.fileStore, fileStoreOf(agent(executionStore)))
        assertSame(executionStore.fileStore, executionStore.fileStore, "the same store on every call")
        assertSame(executionStore.fileStore, fileStoreOf(agent(Forwarding(executionStore))), "through a wrapper that forwards it")
    }

    @Test
    fun `another execution store and no file store - the agent is built and runs, and the first file is refused with the line to add`() = runBlocking<Unit> {
        val built = agent(Wrapping(InMemoryExecutionStore()))

        assertEquals("done", built.invoke("hello").text)
        val refused = assertFailsWith<KaitConfigurationException> { fileStoreOf(built) }

        assertEquals("KAIT-E247", refused.code)
        val message = refused.message.orEmpty()
        assertTrue("fileStore = " in message && "FileStoreProvider" in message && "Wrapping" in message, message)
        assertEquals("KAIT-E247", assertFailsWith<KaitConfigurationException> { fileStoreOf(built) }.code, "and every later one")
    }

    @Test
    fun `the in-memory execution store forgets the files of a finished run when room is needed, and of no other`() = runBlocking<Unit> {
        val store = InMemoryExecutionStore(maxRuns = 10, files = InMemoryFileStore(maxBytes = 100))
        val files = store.fileStore
        val first = store.saveRun("run-1", RunStatus.Running, JsonPrimitive("state"), RunSnapshot.NO_VERSION)
        store.saveRun("run-2", RunStatus.Running, JsonPrimitive("state"), RunSnapshot.NO_VERSION)
        val kept = files.put("run-1", bytesOf(2, 60))

        assertFailsWith<IllegalStateException>("both runs are unfinished") { files.put("run-2", bytesOf(3, 60)) }
        assertNotNull(files.open("run-1", kept.id))
        store.saveRun("run-1", RunStatus.Finished, JsonPrimitive("state"), first)
        val second = files.put("run-2", bytesOf(3, 60))

        assertNull(files.open("run-1", kept.id), "the file of the finished run made room")
        assertContentEquals(bytesOf(3, 60), files.open("run-2", second.id)!!.readBytes())
    }

    @Test
    fun `the in-memory execution store deletes the files of a run it evicts`() = runBlocking<Unit> {
        val store = InMemoryExecutionStore(maxRuns = 1, files = InMemoryFileStore(maxBytes = 1_000))
        val files = store.fileStore
        val first = store.saveRun("run-1", RunStatus.Running, JsonPrimitive("state"), RunSnapshot.NO_VERSION)
        val part = files.put("run-1", bytesOf(4, 60))
        store.saveRun("run-1", RunStatus.Finished, JsonPrimitive("state"), first)
        assertNotNull(files.open("run-1", part.id), "a finished run keeps its files while it is kept")

        store.saveRun("run-2", RunStatus.Running, JsonPrimitive("state"), RunSnapshot.NO_VERSION)

        assertNull(store.loadRun("run-1"), "the finished run was evicted")
        assertNull(files.open("run-1", part.id))
        assertEquals(emptyList(), files.saved(java.time.Instant.MAX))
    }
}
