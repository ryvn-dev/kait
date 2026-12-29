@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.InMemoryFileStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.deleteUnnamedFiles
import dev.ryvn.kait.core.finishRun
import dev.ryvn.kait.test.CrashTest
import dev.ryvn.kait.test.FaultyStore
import dev.ryvn.kait.test.ProcessStopped
import dev.ryvn.kait.test.StorePoint
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.io.InputStream
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

@Serializable
private data class Copy(val of: String)

/** A turn whose message came with a file: what its state holds, what a resume in another process gives the model, and how long the file stays. */
class InputFileTurnTest {
    private val clock = TestClock(at("10:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val files = InMemoryFileStore(clock = clock)
    private val alice = Customer("alice")
    private val receipt = UserInput("Book what this says", listOf(InputFile.of(receiptPng, name = "receipt.png")))

    private fun agent(
        looking: LookingModel,
        executionStore: ExecutionStore = store,
        fileStore: FileStore = files,
        settings: AgentBuilder<Customer>.() -> Unit = {},
    ): Agent<Customer> = createAgent<Customer> {
        model = looking.model()
        this.executionStore = executionStore
        this.fileStore = fileStore
        settings()
        tools {
            writeTool<BookingRequest>(
                "create_booking", "Books a hotel",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { request, _ -> "book:${request.hotel}" },
                approval = requireApproval(
                    principal = { _, customer -> customer.principal }, tenant = { _, _ -> "acme" }, domainVersion = { _, _ -> "1" },
                    approvers = { _, _ -> true }, expiresIn = 30.minutes,
                ),
            ) { request, _, _ -> "booked ${request.hotel}" }
            readTool<Copy, ToolContent>("copy", "Copies") { ToolContent("copied").withParts(listOf(toolFile("copy of ${it.of}".toByteArray()))) }
        }
    }

    private fun copy(id: String, of: String) = ToolCall(id, "copy", buildJsonObject { put("of", of) })

    private suspend fun state(runId: String = "r1"): JsonObject = store.loadRun(runId)!!.run.state.jsonObject

    private suspend fun names(state: JsonObject): List<String?> =
        state["files"]?.jsonArray.orEmpty().map { (contentPartFromJson(it.jsonObject) as FileContentPart).id }

    private suspend fun FileStore.has(runId: String, bytes: ByteArray): Boolean = open(runId, sha256(bytes))?.use { true } ?: false

    @Test
    fun `a turn that waits for a person and is resumed by another agent gives the model the file again`() = runBlocking {
        val first = LookingModel(calls(book("c1")))
        val paused = assertIs<Turn.AwaitingApproval>(agent(first).start(receipt, alice, "r1", owner = aliceOwner))
        assertContentEquals(receiptPng, first.looked.single().single())

        val second = LookingModel()
        val approved = ApprovalDecision.approve(paused.approvals.single().approvalId, by = "bob")
        val done = assertIs<Turn.Completed>(agent(second).resume("r1", alice, aliceOwner, approved)).result

        assertEquals("done", done.text)
        val part = second.requests.single().userParts().single()
        assertEquals(FileContentPart(sha256(receiptPng), receiptPng.size.toLong(), "image/png", "receipt.png", "r1"), part)
        assertContentEquals(receiptPng, second.looked.single().single())
    }

    @Test
    fun `a turn stopped before its first model request - its state requires a reader of files, and another agent goes on with the file`() = runBlocking {
        val faulty = FaultyStore(store).apply { stopAfter(StorePoint.RunSave) }
        assertFailsWith<ProcessStopped> { agent(LookingModel(), faulty).start(receipt, alice, "r1", owner = aliceOwner) }

        val state = state()
        assertEquals(JsonPrimitive("started"), state["phase"])
        assertEquals(JsonPrimitive(6), state["kaitTurn"])
        assertEquals(JsonArray(listOf(JsonPrimitive("messageFiles"))), state["requires"], "a version that does not know files refuses the turn")
        assertEquals(listOf<String?>(sha256(receiptPng)), names(state))

        val looking = LookingModel()
        assertIs<Turn.Completed>(agent(looking).resume("r1", alice, aliceOwner))
        assertEquals("Book what this says", looking.requests.single().messages.filterIsInstance<Message.User>().single().text)
        assertContentEquals(receiptPng, looking.looked.single().single())
    }

    @Test
    fun `a turn without files is stored as before, and one the version before files stored still loads`() = runBlocking {
        val faulty = FaultyStore(store).apply { stopAfter(StorePoint.RunSave) }
        val agent = agent(LookingModel(), faulty)
        assertFailsWith<ProcessStopped> { agent.start("Book it", alice, "r1", owner = aliceOwner) }
        val config = state().getValue("config").toString()
        val before = """{"kaitTurn":6,"requires":[],"config":$config,"owner":{"principal":"alice","tenant":"acme"},"leased":true,"child":null,""" +
            """"phase":"started","message":"Book it","conversationId":null}"""
        assertEquals(before, state().toString())

        store.withRunLease("old") { store.saveRun("old", RunStatus.Running, Json.parseToJsonElement(before), RunSnapshot.NO_VERSION) }
        val looking = LookingModel()
        assertIs<Turn.Completed>(agent(looking).resume("old", alice, aliceOwner))
        assertEquals(Message.User("Book it"), looking.requests.single().messages.single())
        assertEquals(finishedTurnFields, state("old").keys)
    }

    @Test
    fun `state whose files are not files, or that requires something unknown beside them - KAIT-E138`() = runBlocking {
        val faulty = FaultyStore(store).apply { stopAfter(StorePoint.RunSave) }
        assertFailsWith<ProcessStopped> { agent(LookingModel(), faulty).start(receipt, alice, "r1", owner = aliceOwner) }
        val good = state()
        val damaged = listOf(
            "files" to JsonArray(listOf(Message.User("x", listOf(UnknownContentPart("image", buildJsonObject { }))).parts.single().toJson())),
            "files" to JsonPrimitive("receipt.png"),
            "requires" to JsonArray(listOf(JsonPrimitive("messageFiles"), JsonPrimitive("parts"))),
        )
        for ((index, change) in damaged.withIndex()) {
            val id = "bad$index"
            store.withRunLease(id) { store.saveRun(id, RunStatus.Running, JsonObject(good + change), RunSnapshot.NO_VERSION) }
            assertEquals("KAIT-E138", assertFailsWith<KaitConfigurationException>("$change") { agent(LookingModel()).resume(id, alice, aliceOwner) }.code)
        }
    }

    @Test
    fun `clean-up keeps the file of a finished and of an abandoned turn while the run is stored, and takes it once the run is gone`() = runBlocking {
        agent(LookingModel()).start(receipt, alice, "done", owner = aliceOwner)
        agent(LookingModel(calls(book("c1")))).start(receipt, alice, "left", owner = aliceOwner)
        // What dropped the message from the run does not drop the file from the run's state.
        val forgetful = object : AgentMiddleware<Customer> {
            override suspend fun beforeModel(state: AgentState, context: Customer): AgentState = state.withMessages(listOf(Message.User("Summary")))
        }
        agent(LookingModel(calls(book("c1")))) { middleware { use(forgetful) } }.start(receipt, alice, "forgot", owner = aliceOwner)
        store.finishRun("left")
        store.finishRun("forgot")
        for (runId in listOf("done", "left", "forgot")) assertEquals(listOf<String?>(sha256(receiptPng)), names(state(runId)), runId)

        assertEquals(0, deleteUnnamedFiles(store, files, savedBefore = Instant.MAX))
        val opened = agent(LookingModel()).openFile("done", sha256(receiptPng), aliceOwner)
        assertContentEquals(receiptPng, assertNotNull(opened).use { it.readBytes() })
        assertNull(agent(LookingModel()).openFile("done", sha256(receiptPng), TurnOwner("mallory", "acme")))

        assertEquals(3, deleteUnnamedFiles(InMemoryExecutionStore(), files, savedBefore = Instant.MAX), "a store that no longer has the runs")
    }

    @Test
    fun `a run id that is taken - refused as before, and nothing is saved under it`() = runBlocking {
        assertIs<Turn.AwaitingApproval>(agent(LookingModel(calls(book("c1")))).start("Hello", alice, "r1", owner = aliceOwner))
        val again = LookingModel()

        assertFailsWith<ExecutionConflictException> { agent(again).start(receipt, alice, "r1", owner = aliceOwner) }

        assertEquals(false, files.has("r1", receiptPng))
        assertEquals(0, again.requests.size)
    }

    @Test
    fun `limits - after a resume the file of the message still counts`() = runBlocking {
        val limit: AgentBuilder<Customer>.() -> Unit = { maxFilesPerRun = 1 }
        val paused = assertIs<Turn.AwaitingApproval>(agent(LookingModel(calls(book("c1"))), settings = limit).start(receipt, alice, "r1", owner = aliceOwner))
        val second = LookingModel(calls(copy("c2", "it")))

        agent(second, settings = limit).resume("r1", alice, aliceOwner, ApprovalDecision.approve(paused.approvals.single().approvalId, by = "bob"))

        val told = second.requests.last().messages.filterIsInstance<Message.ToolOutput>().last().text
        assertTrue("the run already has 1 files and maxFilesPerRun is 1" in told, told)
    }

    @Test
    fun `a file store that fails during a model call - its failure, and the turn stays open and goes on`() = runBlocking {
        val down = AtomicBoolean(true)
        val flaky = object : FileStore by files {
            override suspend fun open(runId: String, id: String): InputStream? = if (down.get()) throw IOException("no route") else files.open(runId, id)
        }

        val failed = assertFailsWith<IOException> { agent(LookingModel(), fileStore = flaky).start(receipt, alice, "r1", owner = aliceOwner) }
        assertEquals("no route", failed.message)
        assertEquals(RunStatus.Running, store.loadRun("r1")!!.run.status)

        down.set(false)
        val looking = LookingModel()
        assertIs<Turn.Completed>(agent(looking, fileStore = flaky).resume("r1", alice, aliceOwner))
        assertContentEquals(receiptPng, looking.looked.single().single())
    }

    @Test
    fun `a turn with a file stopped at every store point - its next process gives the model the bytes each time`() = runBlocking {
        lateinit var roundFiles: InMemoryFileStore
        val rounds = CopyOnWriteArrayList<LookingModel>()
        fun CrashTest.Process.looking() = LookingModel(calls(copy("c1", "it")), ModelResponse(Message.Assistant("read"))).also { rounds += it }
        suspend fun CrashTest.Process.run(): Turn {
            val agent = agent(looking(), store, roundFiles)
            return if (store.loadRun("r1") == null) agent.start(receipt, alice, "r1", owner = aliceOwner) else agent.resume("r1", alice, aliceOwner)
        }

        CrashTest.atEveryPoint(
            createStore = { clock -> InMemoryExecutionStore(clock = clock).also { roundFiles = InMemoryFileStore() } },
            run = { run() },
            restart = { run() },
            downtime = 10.minutes,
        ) { crash ->
            val ended = crash.returnedAfterRestart
            if ((ended.exceptionOrNull() as? ExecutionConflictException)?.reason == ExecutionConflictReason.RunFinished) return@atEveryPoint
            assertIs<Turn.Completed>(ended.getOrThrow(), "at ${crash.point}")
        }

        val looked = rounds.flatMap { it.looked }
        assertTrue(looked.size > 10, "only ${looked.size} model calls")
        for (seen in looked) assertContentEquals(receiptPng, seen.single())
    }
}
