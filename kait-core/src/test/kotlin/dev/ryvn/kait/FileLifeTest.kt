@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.InMemoryFileStore
import dev.ryvn.kait.core.childAgent
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.deleteUnnamedFiles
import dev.ryvn.kait.core.finishRun
import dev.ryvn.kait.core.namedFiles
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.test.CrashTest
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.test.FaultyStore
import dev.ryvn.kait.test.ProcessStopped
import dev.ryvn.kait.test.StorePoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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
private data class Sheet(val of: String)

/** How long a file is kept: what the clean-up removes and leaves, at a crash and beside running turns, and whose a child agent's file is. */
class FileLifeTest {
    private val clock = TestClock(at("10:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val files = InMemoryFileStore(clock = clock)
    private val alice = Customer("alice")
    private val later: Instant = at("23:00")

    private fun bytesOf(of: String): ByteArray = "the sheet of $of ".repeat(40).toByteArray()

    private fun sha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun sheet(id: String, of: String): ToolCall = ToolCall(id, "make_sheet", buildJsonObject { put("of", of) })

    private suspend fun FileStore.put(runId: String, of: String): String {
        val bytes = bytesOf(of)
        return sha(bytes).also { id -> save(runId, FileContentPart(id, bytes.size.toLong(), "text/plain")) { ByteArrayInputStream(bytes) } }
    }

    private suspend fun FileStore.ids(): Set<Pair<String, String>> = saved(Instant.MAX, limit = 1000).mapTo(mutableSetOf()) { it.runId to it.id }

    /** An agent whose sheet tool keeps a file, and whose booking waits for a person. */
    private fun agent(
        script: TurnScript,
        executionStore: ExecutionStore = store,
        fileStore: FileStore = files,
        made: (String) -> ByteArray = ::bytesOf,
        settings: AgentBuilder<Customer>.() -> Unit = {},
    ): Agent<Customer> = createAgent<Customer> {
        model = script.model()
        this.executionStore = executionStore
        this.fileStore = fileStore
        settings()
        tools {
            readTool<Sheet, ToolContent>("make_sheet", "Makes a sheet") { ToolContent("sheet of ${it.of}").withParts(listOf(toolFile(made(it.of), name = "${it.of}.txt"))) }
            writeTool<BookingRequest>(
                "create_booking", "Books a hotel",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { request, _ -> "book:${request.hotel}" },
                approval = requireApproval(
                    principal = { _, customer -> customer.principal }, tenant = { _, _ -> "acme" }, domainVersion = { _, _ -> "1" },
                    approvers = { _, _ -> true }, expiresIn = 30.minutes,
                ),
            ) { request, _, _ -> "booked ${request.hotel}" }
        }
    }

    /** The last tool output the model of [script] read. */
    private fun lastOutput(script: TurnScript): String = script.requests.last().messages.filterIsInstance<Message.ToolOutput>().last().text

    /** Runs a turn that keeps the sheets of may and june and then waits for a person, and returns that person's approval. */
    private suspend fun pausedWithTwoSheets(runId: String, settings: AgentBuilder<Customer>.() -> Unit): ApprovalDecision {
        val first = agent(TurnScript(calls(sheet("c1", "may")), calls(sheet("c2", "june")), calls(book("c3"))), settings = settings)
        val paused = assertIs<Turn.AwaitingApproval>(first.start("Sheets and book", alice, runId, owner = aliceOwner))
        return ApprovalDecision.approve(paused.approvals.single().approvalId, by = "bob")
    }

    @Test
    fun `limits - a second agent resumes a run that has maxFilesPerRun files - the next file is refused and a fresh run starts at zero`() = runBlocking {
        val limit: AgentBuilder<Customer>.() -> Unit = { maxFilesPerRun = 2 }
        val approved = pausedWithTwoSheets("r1", limit)
        val script = TurnScript(calls(sheet("c4", "may")), calls(sheet("c5", "july")))
        val second = agent(script, settings = limit)

        val done = assertIs<Turn.Completed>(second.resume("r1", alice, aliceOwner, approved)).result

        val today = "The file was not kept: the run already has 2 files and maxFilesPerRun is 2. Hand over fewer or smaller files, or raise the limit in the agent's builder."
        assertTrue(today in lastOutput(script), lastOutput(script))
        assertEquals(listOf("may.txt", "june.txt"), done.files.map { it.name }, "the sheet of may again is the file the run has, and counts once")
        assertNull(files.open("r1", sha(bytesOf("july"))), "the refused file was saved")
        val fresh = assertIs<Turn.Completed>(agent(TurnScript(calls(sheet("c1", "july")), calls(sheet("c2", "august"))), settings = limit).start("Sheets", alice, "r2", owner = aliceOwner))
        assertEquals(2, fresh.result.files.size, "a new run counts from zero")
    }

    @Test
    fun `limits - a second agent resumes a run whose files fill maxFileBytesPerRun - the next file is refused`() = runBlocking {
        val two = (bytesOf("may").size + bytesOf("june").size).toLong()
        val limit: AgentBuilder<Customer>.() -> Unit = { maxFileBytesPerRun = two + 10 }
        val approved = pausedWithTwoSheets("r1", limit)
        val script = TurnScript(calls(sheet("c4", "july")))

        val done = assertIs<Turn.Completed>(agent(script, settings = limit).resume("r1", alice, aliceOwner, approved)).result

        val told = lastOutput(script)
        assertTrue("it has ${bytesOf("july").size} bytes, the run's files have $two, and maxFileBytesPerRun is ${two + 10}" in told, told)
        assertEquals(2, done.files.size)
        assertEquals(2, files.ids().size)
    }

    @Test
    fun `clean-up - a run that is gone loses every file and a finished run the files it does not name`() = runBlocking {
        val done = assertIs<Turn.Completed>(agent(TurnScript(calls(sheet("c1", "may")))).start("Sheet", alice, "r1", owner = aliceOwner)).result
        val named = done.files.single().id
        val unnamed = files.put("r1", "a call that failed")
        val ofGone = files.put("never-stored", "june")

        val deleted = deleteUnnamedFiles(store, files, savedBefore = later)

        assertEquals(2, deleted)
        assertEquals(setOf("r1" to named), files.ids())
        assertTrue(unnamed != named && ofGone != named)
        assertEquals(0, deleteUnnamedFiles(store, files, savedBefore = later), "a second clean-up finds nothing")
    }

    @Test
    fun `clean-up - a run that is not finished keeps every file, named or not`() = runBlocking {
        val paused = agent(TurnScript(calls(sheet("c1", "may")), calls(book("c2")))).start("Sheet and book", alice, "r1", owner = aliceOwner)
        assertIs<Turn.AwaitingApproval>(paused)
        files.put("r1", "a call that may still name it")

        assertEquals(0, deleteUnnamedFiles(store, files, savedBefore = later))
        assertEquals(2, files.ids().size)

        store.finishRun("r1")
        assertEquals(1, deleteUnnamedFiles(store, files, savedBefore = later), "finished, the run keeps what it names")
        assertEquals(1, files.ids().size)
    }

    @Test
    fun `clean-up - only files saved before the time given go, and no more than the limit in one call`() = runBlocking {
        repeat(5) { files.put("gone-$it", "early $it") }
        clock.set(at("10:10"))
        files.put("gone-late", "late")

        assertEquals(2, deleteUnnamedFiles(store, files, savedBefore = at("10:05"), limit = 2))
        assertEquals(3, deleteUnnamedFiles(store, files, savedBefore = at("10:05"), limit = 100))
        assertEquals(setOf("gone-late"), files.ids().mapTo(mutableSetOf()) { it.first })
    }

    @Test
    fun `clean-up - a file of a child run is named by the child, and stays while the child's run does`() = runBlocking {
        val shop = Shop()
        val child = createAgent<Customer> {
            model = FakeModel { request ->
                if (request.messages.none { it is Message.ToolOutput }) calls(sheet("c1", "stock")) else ModelResponse(Message.Assistant("made the sheet"))
            }
            executionStore = store
            tools { readTool<Sheet, ToolContent>("make_sheet", "Makes a sheet") { ToolContent("sheet").withParts(listOf(toolFile(bytesOf(it.of), name = "stock.txt"))) } }
        }
        val parent = shop.parent(store, child) { fileStore = files }

        val done = assertIs<Turn.Completed>(parent.start("Sheet of the stock", alice, "r1", owner = aliceOwner)).result

        val part = done.files.single()
        val childRun = assertNotNull(done.toolCalls.single().childRunId)
        assertEquals(childRun, part.run, "the file is the child run's")
        assertEquals(setOf(childRun to part.id), files.ids(), "kept where the parent keeps its files")
        val told = done.messages.filterIsInstance<Message.ToolOutput>().single()
        assertTrue("[file stock.txt, text/plain, ${part.bytes} bytes]" in told.text, "$told")
        assertContentEquals(bytesOf("stock"), parent.openFile("r1", part.id, aliceOwner)!!.use { it.readBytes() })
        assertNull(parent.openFile(childRun, part.id, aliceOwner), "a child run is reached through its root run only")
        assertNull(parent.openFile("r1", part.id, TurnOwner("bob", "acme")))
        assertEquals(0, deleteUnnamedFiles(store, files, savedBefore = later))
    }

    @Test
    fun `file - stopped after the save - a read that makes other bytes leaves the first unnamed until the run is finished`() = runBlocking {
        val attempt = AtomicInteger()
        val fails = AtomicBoolean(true)
        val script = TurnScript(calls(sheet("c1", "may")), calls(sheet("c2", "may")), calls(book("c3")))
        val agent = createAgent<Customer> {
            model = script.model()
            executionStore = store
            fileStore = files
            maxRetries = 0
            tools {
                readTool<Sheet, ToolContent>("make_sheet", "Makes a sheet") {
                    val part = toolFile(bytesOf("try ${attempt.incrementAndGet()}"))
                    if (fails.getAndSet(false)) throw IllegalStateException("stopped after the save")
                    ToolContent("sheet").withParts(listOf(part))
                }
                writeTool<BookingRequest>(
                    "create_booking", "Books a hotel", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { request, _ -> "book:${request.hotel}" },
                    approval = requireApproval(
                        principal = { _, customer -> customer.principal }, tenant = { _, _ -> "acme" }, domainVersion = { _, _ -> "1" },
                        approvers = { _, _ -> true }, expiresIn = 30.minutes,
                    ),
                ) { request, _, _ -> "booked ${request.hotel}" }
            }
        }
        // The first call saves a file and fails: the model reads an error and asks again, and the tool makes other bytes.
        val paused = assertIs<Turn.AwaitingApproval>(agent.start("Sheet and book", alice, "r1", owner = aliceOwner))

        assertEquals(2, files.ids().size)
        assertEquals(0, deleteUnnamedFiles(store, files, savedBefore = later), "the run is not finished")

        val done = assertIs<Turn.Completed>(agent.resume("r1", alice, aliceOwner, ApprovalDecision.approve(paused.approvals.single().approvalId, by = "bob"))).result
        assertEquals(1, deleteUnnamedFiles(store, files, savedBefore = later))
        assertEquals(setOf("r1" to done.files.single().id), files.ids())
        assertEquals(sha(bytesOf("try 2")), done.files.single().id)
    }

    private class Stopped : VirtualMachineError("the process stopped while the file was saved")

    /** An agent with a sheet tool and a note tool that each keep a file; [made] counts the handlers that ran. */
    private fun worker(executionStore: ExecutionStore, fileStore: FileStore, made: AtomicInteger, reply: List<ToolCall>): Agent<Customer> = createAgent<Customer> {
        model = FakeModel { request -> if (request.messages.none { it is Message.ToolOutput }) calls(*reply.toTypedArray()) else ModelResponse(Message.Assistant("Done.")) }
        this.executionStore = executionStore
        this.fileStore = fileStore
        tools {
            readTool<Sheet, ToolContent>("make_sheet", "Makes a sheet") {
                made.incrementAndGet()
                ToolContent("sheet of ${it.of}").withParts(listOf(toolFile(bytesOf(it.of), name = "${it.of}.txt")))
            }
            writeTool<Note, ToolContent>("note", "Notes", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { note, _ -> "note-${note.text}" }) { _, _, _ ->
                made.incrementAndGet()
                ToolContent("noted").withParts(listOf(toolFile(bytesOf("the note"), name = "note.txt")))
            }
        }
    }

    private val note = ToolCall("c1", "note", buildJsonObject { put("text", "x") })

    @Test
    fun `file - stopped while it is saved - no reader sees a part of it, and the call runs again`() = runBlocking {
        val made = AtomicInteger()
        val faulty = FaultyStore(store)
        val stops = object : FileStore by files {
            override suspend fun save(runId: String, part: FileContentPart, content: () -> InputStream) = files.save(runId, part) {
                val bytes = content()
                object : InputStream() {
                    var read = 0

                    override fun read(): Int = if (read++ < 100) bytes.read() else throw Stopped().also { StorePoint.entries.forEach(faulty::stopAt) }
                }
            }
        }

        assertFailsWith<VirtualMachineError> { worker(faulty, stops, made, listOf(sheet("c1", "may"))).start("Sheet", alice, "r1", owner = aliceOwner) }
        assertTrue(faulty.stopped)
        assertEquals(emptySet(), files.ids(), "nothing of the half-saved file is visible")
        assertNull(files.open("r1", sha(bytesOf("may"))))

        clock.set(at("10:10"))
        val done = faulty.restart { reopened -> assertIs<Turn.Completed>(worker(reopened, files, made, listOf(sheet("c1", "may"))).resume("r1", alice, aliceOwner)).result }
        assertEquals(2, made.get(), "the call ran again")
        assertEquals(setOf("r1" to done.files.single().id), files.ids())
    }

    @Test
    fun `file - stopped after the save and before the step end - a read saves the same bytes once more and one file is named`() = runBlocking {
        val made = AtomicInteger()
        val faulty = FaultyStore(store).apply { stopAt(StorePoint.StepEnd) }

        assertFailsWith<ProcessStopped> { worker(faulty, files, made, listOf(sheet("c1", "may"))).start("Sheet", alice, "r1", owner = aliceOwner) }
        assertEquals(setOf("r1" to sha(bytesOf("may"))), files.ids(), "saved, and no step end names it")
        assertEquals(emptyList(), namedFiles(assertNotNull(store.loadRun("r1"))))

        val done = faulty.restart { reopened -> assertIs<Turn.Completed>(worker(reopened, files, made, listOf(sheet("c1", "may"))).resume("r1", alice, aliceOwner)).result }
        assertEquals(2, made.get())
        assertEquals(setOf("r1" to done.files.single().id), files.ids())
        assertEquals(0, deleteUnnamedFiles(store, files, savedBefore = later))
    }

    @Test
    fun `file - stopped after the save of a write - StepOutcomeUnknown, no end names the file, clean-up removes it once reconciled and finished`() = runBlocking {
        val made = AtomicInteger()
        val faulty = FaultyStore(store).apply { stopAt(StorePoint.StepEnd) }
        assertFailsWith<ProcessStopped> { worker(faulty, files, made, listOf(note)).start("Note", alice, "r1", owner = aliceOwner) }
        clock.set(at("10:10"))

        val done = faulty.restart { reopened ->
            val unknown = assertFailsWith<ExecutionConflictException> { worker(reopened, files, made, listOf(note)).resume("r1", alice, aliceOwner) }
            assertEquals(ExecutionConflictReason.StepOutcomeUnknown, unknown.reason)
            assertEquals(1, files.ids().size)
            assertEquals(0, deleteUnnamedFiles(store, files, savedBefore = later), "the run is not finished")
            store.reconcileCompleted("r1", assertNotNull(unknown.step), "noted")
            assertIs<Turn.Completed>(worker(reopened, files, made, listOf(note)).resume("r1", alice, aliceOwner)).result
        }

        assertEquals(1, made.get(), "the write did not run again")
        assertEquals(emptyList(), done.files, "the operator's result has no part, so no end names the file")
        assertEquals(1, deleteUnnamedFiles(store, files, savedBefore = later))
        assertEquals(emptySet(), files.ids())
    }

    @Test
    fun `file - stopped after the step end and before the checkpoint - resume reads the part back and the handler does not run`() = runBlocking {
        val made = AtomicInteger()
        val faulty = FaultyStore(store).apply { stopAfter(StorePoint.StepEnd) }
        assertFailsWith<ProcessStopped> { worker(faulty, files, made, listOf(note)).start("Note", alice, "r1", owner = aliceOwner) }

        val agent = worker(store, files, made, listOf(note))
        val done = faulty.restart { reopened -> assertIs<Turn.Completed>(worker(reopened, files, made, listOf(note)).resume("r1", alice, aliceOwner)).result }

        assertEquals(1, made.get())
        val part = done.files.single()
        assertEquals("note.txt", part.name)
        assertContentEquals(bytesOf("the note"), agent.openFile("r1", part.id, aliceOwner)!!.use { it.readBytes() })
        assertEquals(0, deleteUnnamedFiles(store, files, savedBefore = later))
    }

    @Test
    fun `tool file - a step end the store refuses as stale after the save - the file is unnamed, removed after the run finished`() = runBlocking {
        val made = AtomicInteger()
        val faulty = FaultyStore(store).apply { refuse(StorePoint.StepEnd) }

        val lost = assertFailsWith<ExecutionConflictException> { worker(faulty, files, made, listOf(note)).start("Note", alice, "r1", owner = aliceOwner) }

        assertEquals(ExecutionConflictReason.StaleVersion, lost.reason)
        assertEquals(1, files.ids().size, "the save went through")
        assertEquals(emptyList(), namedFiles(assertNotNull(store.loadRun("r1"))))
        assertEquals(0, deleteUnnamedFiles(store, files, savedBefore = later))
        clock.set(at("10:10"))
        val open = assertFailsWith<ExecutionConflictException> { store.finishRun("r1") }
        store.reconcileFailed("r1", assertNotNull(open.step), "the worker lost its lease")
        store.finishRun("r1")
        assertEquals(1, deleteUnnamedFiles(store, files, savedBefore = later))
    }

    @Test
    fun `tool file - three calls of one reply save the same bytes at once - one file, named once in the result`() = runBlocking {
        val made = AtomicInteger()
        val done = assertIs<Turn.Completed>(
            worker(store, files, made, listOf(sheet("c1", "may"), sheet("c2", "may"), sheet("c3", "may"))).start("Sheets", alice, "r1", owner = aliceOwner),
        ).result

        assertEquals(3, made.get())
        assertEquals(1, done.files.size)
        assertEquals(setOf("r1" to done.files.single().id), files.ids())
    }

    @Test
    fun `chart turn of five steps with a 2 MiB file - the characters stored and sent to the model do not grow with the file`() = runBlocking {
        suspend fun turn(runId: String, size: Int): Pair<Int, Int> {
            var sent = 0
            val agent = createAgent<Customer> {
                model = FakeModel { request ->
                    sent += request.messages.sumOf { it.toString().length }
                    val round = request.messages.count { it is Message.ToolOutput }
                    if (round < 4) calls(sheet("c$round", "month $round")) else ModelResponse(Message.Assistant("Four charts."))
                }
                executionStore = store
                fileStore = files
                tools {
                    readTool<Sheet, ToolContent>("make_sheet", "Makes a sheet") {
                        ToolContent("A chart of ${it.of}.").withParts(listOf(toolFile(ByteArray(size) { at -> (at + it.of.last().code).toByte() }, name = "chart.png", mediaType = "image/png")))
                    }
                }
            }
            val done = assertIs<Turn.Completed>(agent.start("Charts", alice, runId, owner = aliceOwner)).result
            assertEquals(List(4) { size.toLong() }, done.files.map { it.bytes })
            return sent to assertNotNull(store.loadRun(runId)).toString().length
        }

        val (sentSmall, storedSmall) = turn("small", 2 * 1024)
        val (sentLarge, storedLarge) = turn("large", 2 * 1024 * 1024)

        assertTrue(sentLarge - sentSmall in 0..200, "sent to the model: $sentSmall characters with 2 KiB files, $sentLarge with 2 MiB files")
        assertTrue(storedLarge - storedSmall in 0..200, "stored: $storedSmall characters with 2 KiB files, $storedLarge with 2 MiB files")
        assertTrue(storedLarge < 20_000 && sentLarge < 20_000, "stored $storedLarge, sent $sentLarge")
    }

    @Test
    fun `file - every store point of a turn with a file - never a named file that is missing while its run exists`() = runBlocking {
        lateinit var roundFiles: InMemoryFileStore
        lateinit var roundStore: ExecutionStore
        val owner = aliceOwner
        fun model() = FakeModel.byRound(
            FakeStep.toolCalls(FakeStep.toolCall("make_sheet", """{"of":"may"}"""), FakeStep.toolCall("note", """{"text":"x"}""")),
            FakeStep.toolCalls(FakeStep.toolCall("make_sheet", """{"of":"june"}""")),
            FakeStep.reply("Two sheets."),
        )
        fun CrashTest.Process.agent(model: ChatModel) = createAgent {
            this.model = model
            executionStore = store
            fileStore = roundFiles
            tools {
                readTool<Sheet, ToolContent>("make_sheet", "Makes a sheet") { ToolContent("sheet of ${it.of}").withParts(listOf(toolFile(bytesOf(it.of), name = "${it.of}.txt"))) }
                writeTool<Note, ToolContent>("note", "Notes", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { note, _ -> "note-${note.text}" }) { _, _, key ->
                    ToolContent(system.act(key, "noted")).withParts(listOf(toolFile(bytesOf("the note"), name = "note.txt")))
                }
            }
        }
        suspend fun CrashTest.Process.recover(model: ChatModel): Turn {
            while (true) {
                try {
                    return if (store.loadRun("r1") == null) agent(model).start("Sheets", runId = "r1", owner = owner) else agent(model).resume("r1", owner)
                } catch (e: ExecutionConflictException) {
                    val step = e.step.takeIf { e.reason == ExecutionConflictReason.StepOutcomeUnknown } ?: throw e
                    val answer = system.find("note-x")
                    if (answer != null) store.reconcileCompleted("r1", step, answer) else store.reconcileFailed("r1", step, "not noted")
                }
            }
        }
        val completed = CopyOnWriteArrayList<AgentResult>()

        CrashTest.atEveryPoint(
            createStore = { clock -> InMemoryExecutionStore(clock = clock).also { roundFiles = InMemoryFileStore() } },
            run = { agent(model()).start("Sheets", runId = "r1", owner = owner) },
            restart = { roundStore = store; recover(model()) },
            downtime = 10.minutes,
        ) { crash ->
            crash.system.assertNoDuplicateEffects()
            val stored = crash.storedAfterRestart ?: return@atEveryPoint
            val kept = roundFiles.ids()
            for (part in namedFiles(stored)) {
                assertTrue((part.run ?: "r1") to part.id in kept, "at ${crash.point}: the run names ${part.name} and its file is gone")
            }
            val finished = (crash.returnedAfterRestart.exceptionOrNull() as? ExecutionConflictException)?.reason == ExecutionConflictReason.RunFinished
            if (finished) return@atEveryPoint
            val result = assertIs<Turn.Completed>(crash.returnedAfterRestart.getOrThrow()).result.also { completed += it }
            assertTrue(result.files.map { it.name }.containsAll(listOf("may.txt", "june.txt")), "at ${crash.point}: ${result.files}")
            // What a crash left unnamed goes once the run is finished, and nothing that is named goes with it.
            deleteUnnamedFiles(roundStore, roundFiles, savedBefore = Instant.MAX)
            for (part in result.files) assertTrue("r1" to part.id in roundFiles.ids(), "at ${crash.point}: clean-up removed the named ${part.name}")
        }
        assertTrue(completed.size > 10, "only ${completed.size} rounds went on to an answer")
    }

    @Test
    fun `clean-up - while files are saved and turns run - nothing named is removed`() = runBlocking {
        val results = CopyOnWriteArrayList<AgentResult>()
        val running = AtomicBoolean(true)
        coroutineScope {
            val sweeper = launch(Dispatchers.Default) {
                while (running.get()) deleteUnnamedFiles(store, files, savedBefore = Instant.MAX)
            }
            (0 until 40).map { n ->
                async(Dispatchers.Default) {
                    val agent = agent(TurnScript(calls(sheet("c1", "a$n")), calls(sheet("c2", "b$n"))))
                    results += assertIs<Turn.Completed>(agent.start("Sheets", alice, "run-$n", owner = aliceOwner)).result
                }
            }.awaitAll()
            running.set(false)
            sweeper.join()
        }
        deleteUnnamedFiles(store, files, savedBefore = Instant.MAX)

        assertEquals(40, results.size)
        for (result in results) {
            assertEquals(2, result.files.size)
            for (part in result.files) assertNotNull(files.open(result.runId, part.id), "a named file of ${result.runId} was removed").close()
        }
    }
}

@Serializable
private data class Note(val text: String)
