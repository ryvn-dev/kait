@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FileContentPart
import dev.ryvn.kait.InputFile
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.UserInput
import dev.ryvn.kait.core.ConversationStoreCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.messageFile
import dev.ryvn.kait.released.Desk
import dev.ryvn.kait.released.Errand
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FaultyStore
import dev.ryvn.kait.test.ProcessStopped
import dev.ryvn.kait.test.StorePoint
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A message with a file on one database: which table holds what, and what a process of each release does with the turn. */
@Timeout(value = 300, unit = TimeUnit.SECONDS)
class MessageFilesOnDiskTest {
    private lateinit var storage: WorkerDatabase
    private val picture = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0D, 0x0A, 0x1A, 0x0A) + "unmistakable".repeat(50).toByteArray()
    private val receipt = listOf(InputFile.of(picture, name = "receipt.png"))
    private val owner = TurnOwner(Desk.PRINCIPAL, Desk.TENANT)
    private val looked = CopyOnWriteArrayList<List<ByteArray?>>()

    @BeforeEach
    fun open() = runBlocking {
        storage = WorkerDatabase(JdbcDialect.Sqlite)
        storage.store().createSchema()
        storage.database.conversations(storage.database.dataSource()).createSchema()
    }

    @AfterEach
    fun close() = storage.close()

    private val looking: ChatModel = FakeModel { request ->
        looked += request.messages.filterIsInstance<Message.User>().flatMap { it.parts }.map { messageFile(it as FileContentPart) }
        ModelResponse(Message.Assistant("12.50"))
    }

    /** An agent of a process that has just started: its own data source and its own stores. */
    private fun agent(store: ExecutionStore = storage.store()): Agent<String> = createAgent<String> {
        model = looking
        executionStore = store
        fileStore = storage.store().fileStore
        checkpointer = ConversationStoreCheckpointer(storage.database.conversations(storage.database.dataSource()))
    }

    private suspend fun startAndStop(runId: String, text: String = "What did I pay?") {
        val stopping = FaultyStore(storage.store()).apply { stopAfter(StorePoint.RunSave) }
        assertFailsWith<ProcessStopped> { agent(stopping).start(UserInput(text, receipt), Desk.PRINCIPAL, runId, "conversation-$runId", owner) }
    }

    @Test
    fun `the bytes are in the file tables alone, and another process sends them again`() = runBlocking {
        startAndStop("r1")
        assertIs<Turn.Completed>(agent().resume("r1", Desk.PRINCIPAL, owner))
        assertIs<Turn.Completed>(agent().start("And the date?", Desk.PRINCIPAL, "r2", "conversation-r1", owner))

        assertEquals(2, looked.size)
        for (seen in looked) assertContentEquals(picture, seen.single())
        val prefix = storage.database.prefix
        val tables = listOf("conversations", "runs", "steps", "run_record_events")
        val rows = tables.associateWith { storage.database.rows("SELECT * FROM $prefix$it").toString() }
        for ((table, row) in rows) {
            assertTrue("unmistakable" !in row && "dW5taXN0YWthYmxl" !in row, "$table holds the content of the file")
        }
        for (table in listOf("conversations", "runs")) assertTrue("receipt.png" in rows.getValue(table), "$table does not name the file")
    }

    @Test
    fun `the earlier release refuses a turn whose file it would drop, and this build goes on with it`() = runBlocking {
        startAndStop("r1")
        val released = storage.process(ReleaseBeside.Earlier.classpath, "released")
        released.must("createOutside")

        val answer = released.ask("resume", "r1", "errand" to Errand.Note)

        assertEquals("KAIT-E138", answer["refused"]?.jsonPrimitive?.contentOrNull, "$answer")
        assertIs<Turn.Completed>(agent().resume("r1", Desk.PRINCIPAL, owner))
        assertContentEquals(picture, looked.single().single())
        // From the conversation on it reads the reference as any other part of a message.
        val story = released.must("story", "r1")
        assertTrue("receipt.png" in story.getValue("conversation").toString(), "$story")
    }

    @Test
    fun `the newest release ends a turn whose message has a file, and this build sends the file again in the next one`() = runBlocking {
        startAndStop("r1", Errand.Note.message("r1"))
        val released = storage.process(ReleaseBeside.Newest.classpath, "released")
        released.must("createOutside")

        val answer = released.must("resume", "r1", "errand" to Errand.Note)

        assertEquals("done: noted a", answer["text"]?.jsonPrimitive?.contentOrNull, "$answer")
        assertIs<Turn.Completed>(agent().start("And the date?", Desk.PRINCIPAL, "r2", "conversation-r1", owner))
        assertContentEquals(picture, looked.single().single())
    }
}
