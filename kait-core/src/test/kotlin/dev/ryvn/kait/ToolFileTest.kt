@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.InMemoryFileStore
import dev.ryvn.kait.core.createAgent
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.writeBytes
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Serializable
private data class Draw(val what: String)

/** What a tool handler hands over with `toolFile`, what the run's result names of it, and who may open it. */
class ToolFileTest {
    private val store = InMemoryExecutionStore(clock = TestClock(at("10:00")))
    private val alice = Customer("alice")
    private val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(2000) { (it % 251).toByte() }

    private fun sha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun draw(id: String, what: String = "sales"): ToolCall = ToolCall(id, "make_chart", buildJsonObject { put("what", what) })

    /** An agent whose chart tool returns what [handler] makes. */
    private fun agent(
        script: TurnScript,
        executionStore: ExecutionStore? = null,
        settings: AgentBuilder<Customer>.() -> Unit = {},
        handler: suspend (Draw) -> ToolContent,
    ): Agent<Customer> = createAgent<Customer> {
        model = script.model()
        this.executionStore = executionStore
        settings()
        tools { readTool<Draw, ToolContent>("make_chart", "Draws a chart") { handler(it) } }
    }

    private fun outputs(request: ModelRequest): List<Message.ToolOutput> = request.messages.filterIsInstance<Message.ToolOutput>()

    @Test
    fun `the chart program - the tool hands a file over, the result names it and the agent opens it`() = runBlocking {
        val script = TurnScript(calls(draw("c1")))
        val agent = agent(script) { ToolContent("A chart of sales by month.").withParts(listOf(toolFile(png, name = "chart.png"))) }

        val result = agent.invoke("Chart the sales", alice)

        val chart = result.files.single()
        assertEquals(FileContentPart(sha(png), png.size.toLong(), "image/png", "chart.png", result.runId), chart)
        assertContentEquals(png, agent.openFile(result.runId, chart.id, owner = null)!!.use { it.readBytes() })
        val sent = outputs(script.requests.last()).single()
        assertEquals("A chart of sales by month.\n\n[file chart.png, image/png, ${png.size} bytes]", sent.text)
        assertEquals(listOf<ContentPart>(chart), sent.parts)
        assertFalse(result.messages.toString().contains("iVBOR"), "no message holds the bytes")
    }

    @Test
    fun `tool file - path, stream and bytes give the same part for the same bytes`() = runBlocking {
        val path = Files.createTempFile("chart", ".png").also { it.writeBytes(png) }
        val script = TurnScript(calls(draw("c1", "path"), draw("c2", "stream"), draw("c3", "bytes")))
        val agent = agent(script) { draw ->
            val part = when (draw.what) {
                "path" -> toolFile(path, name = "chart.png")
                "stream" -> toolFile(ByteArrayInputStream(png), name = "chart.png")
                else -> toolFile(png, name = "chart.png")
            }
            ToolContent(draw.what).withParts(listOf(part))
        }

        val result = agent.invoke("Chart the sales", alice)

        val parts = result.toolCalls.map { it.content!!.parts.single() }
        assertEquals(3, parts.size)
        assertEquals(1, parts.toSet().size, "$parts")
        assertEquals(1, result.files.size, "each id once")
        assertTrue(Files.exists(path), "the handler's own file stays")
    }

    @Test
    fun `tool file - the name and the type come from the path and the first bytes, and a name is reduced to plain characters`() = runBlocking {
        val directory = Files.createTempDirectory("charts")
        val pdf = directory.resolve("report 2026 (final).pdf").also { it.writeBytes("%PDF-1.7 and more".toByteArray()) }
        val script = TurnScript(calls(draw("c1", "pdf"), draw("c2", "text"), draw("c3", "binary"), draw("c4", "named")))
        val agent = agent(script) { draw ->
            val part = when (draw.what) {
                "pdf" -> toolFile(pdf)
                "text" -> toolFile("sales, month\n12, May\n".toByteArray())
                "binary" -> toolFile(byteArrayOf(0, 1, 2, 3, 0xFF.toByte()))
                else -> toolFile(png, name = "../../etc/pass wd\u0000.png", mediaType = "application/x-own")
            }
            ToolContent(draw.what).withParts(listOf(part))
        }

        val files = agent.invoke("Chart the sales", alice).files

        assertEquals(listOf("application/pdf", "text/plain", "application/octet-stream", "application/x-own"), files.map { it.mediaType })
        assertEquals(listOf("report_2026__final_.pdf", null, null, ".._.._etc_pass_wd_.png"), files.map { it.name })
    }

    @Test
    fun `tool file - over the size, the count, the run's total, outside the media types - an error result that names the limit, nothing saved`() = runBlocking {
        val files = InMemoryFileStore()
        suspend fun refused(what: ByteArray, settings: AgentBuilder<Customer>.() -> Unit): String {
            val script = TurnScript(calls(draw("c1")), calls(draw("c2")))
            val calls = AtomicInteger()
            val agent = agent(script, settings = { fileStore = files; settings() }) {
                ToolContent("chart").withParts(listOf(toolFile(if (calls.incrementAndGet() == 1) byteArrayOf(1, 2, 3) else what)))
            }
            val result = agent.invoke("Chart the sales", alice)
            val second = result.toolCalls.last()
            assertEquals(ToolCallOutcome.Failed, second.outcome, "${second.content}")
            assertEquals(1, result.files.size, "only the first file is named")
            assertNull(files.open(result.runId, sha(what)), "the refused file was saved")
            return outputs(script.requests.last()).last().text
        }

        val tooLarge = refused(ByteArray(11)) { maxFileBytes = 10 }
        assertTrue("11 bytes" in tooLarge && "maxFileBytes" in tooLarge && "10" in tooLarge, tooLarge)
        val tooMany = refused(ByteArray(4)) { maxFilesPerRun = 1 }
        assertTrue("maxFilesPerRun" in tooMany && "1" in tooMany, tooMany)
        val tooMuch = refused(ByteArray(8)) { maxFileBytesPerRun = 10 }
        assertTrue("maxFileBytesPerRun" in tooMuch && "10" in tooMuch && "8 bytes" in tooMuch, tooMuch)
        val otherType = refused(png) { fileMediaTypes = setOf("application/octet-stream") }
        assertTrue("image/png" in otherType && "fileMediaTypes" in otherType, otherType)
    }

    @Test
    fun `tool file - the same file again in one run counts once`() = runBlocking {
        val script = TurnScript(calls(draw("c1"), draw("c2"), draw("c3")))
        val agent = agent(script, settings = { maxFilesPerRun = 1; maxFileBytesPerRun = png.size.toLong() }) {
            ToolContent("chart").withParts(listOf(toolFile(png)))
        }

        val result = agent.invoke("Chart the sales", alice)

        assertEquals(List(3) { ToolCallOutcome.Completed }, result.toolCalls.map { it.outcome })
        assertEquals(1, result.files.size)
    }

    @Test
    fun `tool file - a stream longer than the limit is read no further than the limit`() = runBlocking {
        val read = AtomicLong()
        val endless = object : InputStream() {
            override fun read(): Int = 7.also { read.incrementAndGet() }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                b.fill(7, off, off + len)
                read.addAndGet(len.toLong())
                return len
            }
        }
        val script = TurnScript(calls(draw("c1")))
        val agent = agent(script, settings = { maxFileBytes = 100_000 }) { ToolContent("chart").withParts(listOf(toolFile(endless))) }

        val result = agent.invoke("Chart the sales", alice)

        assertEquals(ToolCallOutcome.Failed, result.toolCalls.single().outcome)
        assertTrue(read.get() in 100_001..200_000, "read ${read.get()} bytes of a stream with a limit of 100000")
        assertTrue("maxFileBytes" in outputs(script.requests.last()).single().text)
    }

    @Test
    fun `tool file - the path changes while it is saved - refused, nothing visible`() = runBlocking {
        val path = Files.createTempFile("chart", ".bin").also { it.writeBytes(ByteArray(5000) { 1 }) }
        val kept = InMemoryFileStore()
        val changing = object : FileStore by kept {
            override suspend fun save(runId: String, file: FileContentPart, content: () -> InputStream) {
                path.writeBytes(ByteArray(5000) { 2 })
                kept.save(runId, file, content)
            }
        }
        val script = TurnScript(calls(draw("c1")))
        val agent = agent(script, settings = { fileStore = changing }) { ToolContent("chart").withParts(listOf(toolFile(path))) }

        val result = agent.invoke("Chart the sales", alice)

        assertEquals(ToolCallOutcome.Failed, result.toolCalls.single().outcome)
        assertTrue("changed while" in outputs(script.requests.last()).single().text, outputs(script.requests.last()).single().text)
        assertEquals(emptyList(), kept.saved(Instant.MAX))
        assertEquals(emptyList(), result.files)
    }

    @Test
    fun `tool file - a store that takes changed bytes is not believed - the file is deleted again and the call refused`() = runBlocking {
        val path = Files.createTempFile("chart", ".bin").also { it.writeBytes(ByteArray(5000) { 1 }) }
        val taken = CopyOnWriteArrayList<String>()
        val deleted = CopyOnWriteArrayList<String>()
        val careless = object : FileStore {
            override suspend fun save(runId: String, file: FileContentPart, content: () -> InputStream) {
                path.writeBytes(ByteArray(5000) { 2 })
                content().use { it.readBytes() }
                taken += file.id
            }

            override suspend fun open(runId: String, id: String): InputStream? = null

            override suspend fun delete(runId: String, ids: Set<String>?): Int = ids.orEmpty().also { deleted += it }.size

            override suspend fun saved(before: Instant, after: SavedFile?, limit: Int): List<SavedFile> = emptyList()
        }
        val script = TurnScript(calls(draw("c1")))
        val agent = agent(script, settings = { fileStore = careless }) { ToolContent("chart").withParts(listOf(toolFile(path))) }

        val result = agent.invoke("Chart the sales", alice)

        assertEquals(ToolCallOutcome.Failed, result.toolCalls.single().outcome)
        assertEquals(taken.toList(), deleted.toList())
        assertEquals(1, taken.size)
    }

    @Test
    fun `tool file - a store that stopped reading a path early and has the whole file is believed`() = runBlocking {
        val path = Files.createTempFile("chart", ".png").also { it.writeBytes(png) }
        val kept = InMemoryFileStore()
        val stores = mapOf(
            "reads again from the start" to stoppingEarly(kept) { runId, file, content -> kept.save(runId, file, content) },
            "finds the file there meanwhile" to stoppingEarly(kept) { runId, file, _ -> kept.save(runId, file) { ByteArrayInputStream(png) } },
        )
        for ((what, store) in stores) {
            val agent = agent(TurnScript(calls(draw("c1"))), settings = { fileStore = store }) { ToolContent("chart").withParts(listOf(toolFile(path))) }

            val result = agent.invoke("Chart the sales", alice)

            assertEquals(ToolCallOutcome.Completed, result.toolCalls.single().outcome, "$what: ${result.toolCalls.single().content}")
            assertContentEquals(png, agent.openFile(result.runId, result.files.single().id, owner = null)?.use { it.readBytes() }, what)
        }
    }

    @Test
    fun `tool file - a store that does not take an unchanged path - the call fails and nobody says that the file changed`() = runBlocking {
        val path = Files.createTempFile("chart", ".png").also { it.writeBytes(png) }
        val stores = mapOf(
            "has no room and stops before the end" to InMemoryFileStore(maxBytes = 1000),
            "says it saved a part" to stoppingEarly(InMemoryFileStore()) { _, _, _ -> },
        )
        for ((what, store) in stores) {
            val script = TurnScript(calls(draw("c1")))
            val agent = agent(script, settings = { fileStore = store }) { ToolContent("chart").withParts(listOf(toolFile(path))) }

            val result = agent.invoke("Chart the sales", alice)

            assertEquals(ToolCallOutcome.Failed, result.toolCalls.single().outcome, what)
            assertFalse("changed" in outputs(script.requests.last()).single().text, "$what: ${outputs(script.requests.last()).single().text}")
            assertEquals(emptyList(), result.files, what)
        }
    }

    @Test
    fun `tool file - outside a handler, and with an execution store and no file store - refused with the line to add`() = runBlocking<Unit> {
        val outside = assertFailsWith<KaitConfigurationException> { toolFile(png) }
        assertEquals("KAIT-E265", outside.code)
        assertTrue("tool handler" in outside.message!!)

        val plain = object : ExecutionStore by store {}
        val script = TurnScript(calls(draw("c1")))
        val agent = agent(script, plain) { ToolContent("chart").withParts(listOf(toolFile(png))) }
        val refused = assertFailsWith<KaitConfigurationException> { agent.invoke("Chart the sales", alice) }
        assertEquals("KAIT-E247", refused.code)
        assertTrue("fileStore = " in refused.message!!)
    }

    @Test
    fun `tool file - a transient retry saves once more and there is one file`() = runBlocking {
        val files = InMemoryFileStore()
        val saves = AtomicInteger()
        val counting = object : FileStore by files {
            override suspend fun save(runId: String, file: FileContentPart, content: () -> InputStream) {
                saves.incrementAndGet()
                files.save(runId, file, content)
            }
        }
        val attempts = AtomicInteger()
        val script = TurnScript(calls(draw("c1")))
        val agent = createAgent<Customer> {
            model = script.model()
            fileStore = counting
            tools {
                readTool<Draw, ToolContent>("make_chart", "Draws a chart", retry = ToolRetryPolicy.Transient(maxAttempts = 2)) {
                    val part = toolFile(png)
                    if (attempts.incrementAndGet() == 1) throw java.io.IOException("the answer was lost")
                    ToolContent("chart").withParts(listOf(part))
                }
            }
        }

        val result = agent.invoke("Chart the sales", alice)

        assertEquals(2, saves.get())
        assertEquals(1, files.saved(Instant.MAX).size)
        assertEquals(1, result.files.size)
    }

    @Test
    fun `the file store fails on save - the call fails as any handler failure and no part is named`() = runBlocking {
        val failing = object : FileStore by InMemoryFileStore() {
            override suspend fun save(runId: String, file: FileContentPart, content: () -> InputStream): Unit = throw java.io.IOException("bucket is gone")
        }
        val script = TurnScript(calls(draw("c1")))
        val agent = agent(script, settings = { fileStore = failing }) { ToolContent("chart").withParts(listOf(toolFile(png))) }

        val result = agent.invoke("Chart the sales", alice)

        assertEquals(ToolCallOutcome.Failed, result.toolCalls.single().outcome)
        assertEquals(emptyList(), result.files)
    }

    @Test
    fun `a long text and a file - the text is cut, the file's line is not, and the part stays whole`() = runBlocking {
        val long = "0123456789".repeat(50)
        val script = TurnScript(calls(draw("c1")))
        val agent = agent(script, settings = { maxToolOutputChars = 100 }) { ToolContent(long).withParts(listOf(toolFile(png, name = "chart.png"))) }

        val result = agent.invoke("Chart the sales", alice)

        val sent = outputs(script.requests.last()).single()
        assertTrue(sent.text.startsWith(long.take(100) + "\n\n[file chart.png, image/png, ${png.size} bytes]\n\n[This output is not whole: the tool returned 500 characters"), sent.text)
        assertEquals(listOf<ContentPart>(result.files.single()), sent.parts)
        assertEquals(500, result.toolCalls.single().fullLength)
    }

    @Test
    fun `file - a later turn of the conversation sends the model one line, with the file kept and with it deleted`() = runBlocking {
        val files = InMemoryFileStore()
        val script = TurnScript(calls(draw("c1")), ModelResponse(Message.Assistant("Here it is.")), ModelResponse(Message.Assistant("Welcome.")), ModelResponse(Message.Assistant("Again.")))
        val agent = agent(script, settings = { fileStore = files; checkpointer = InMemoryCheckpointer() }) {
            ToolContent("A chart.").withParts(listOf(toolFile(png, name = "chart.png")))
        }
        val first = agent.invoke("Chart the sales", alice, conversationId = "talk")
        val line = "A chart.\n\n[file chart.png, image/png, ${png.size} bytes]"

        agent.invoke("Thanks", alice, conversationId = "talk")
        val kept = outputs(script.requests.last()).single()
        files.delete(first.runId)
        agent.invoke("Thanks again", alice, conversationId = "talk")
        val gone = outputs(script.requests.last()).single()

        assertEquals(line, kept.text)
        assertEquals(kept, gone)
        val part = assertIs<FileContentPart>(kept.parts.single())
        assertEquals(first.runId, part.run, "a message read in a later turn names the run that holds its file")
        assertTrue(script.requests.sumOf { it.toString().length } < 20 * line.length + 4000, "the requests grew with the file")
    }

    @Test
    fun `an agent without an execution store tells its file store that a run finished`() = runBlocking {
        val script = TurnScript(calls(draw("c1", "a")), ModelResponse(Message.Assistant("one")), calls(draw("c2", "b")), ModelResponse(Message.Assistant("two")))
        val agent = createAgent<Customer> {
            model = script.model()
            fileStore = InMemoryFileStore(maxBytes = 1500)
            tools { readTool<Draw, ToolContent>("make_chart", "Draws a chart") { ToolContent("chart").withParts(listOf(toolFile(ByteArray(1000) { _ -> it.what[0].code.toByte() }))) } }
        }

        val first = agent.invoke("Chart a", alice)
        val second = agent.invoke("Chart b", alice)

        assertEquals(ToolCallOutcome.Completed, second.toolCalls.single().outcome, "the finished run's file did not make room: ${second.toolCalls.single().content}")
        assertNull(agent.openFile(first.runId, first.files.single().id, owner = null))
        assertNotNull(agent.openFile(second.runId, second.files.single().id, owner = null)).close()
    }

    @Test
    fun `open file - another owner, no such run, no such file, no longer kept - null each time, and the four are alike`() = runBlocking {
        val script = TurnScript(calls(draw("c1")))
        val agent = agent(script, store) { ToolContent("chart").withParts(listOf(toolFile(png))) }
        val done = assertIs<Turn.Completed>(agent.start("Chart the sales", alice, "r1", owner = aliceOwner)).result
        val chart = done.files.single()
        val bob = TurnOwner("bob", "acme")
        assertContentEquals(png, agent.openFile("r1", chart.id, aliceOwner)!!.use { it.readBytes() })

        val anotherOwner = runCatching { agent.openFile("r1", chart.id, bob) }
        val noSuchRun = runCatching { agent.openFile("r9", chart.id, aliceOwner) }
        val noSuchFile = runCatching { agent.openFile("r1", "0".repeat(64), aliceOwner) }
        val notAFileId = runCatching { agent.openFile("r1", "../x", aliceOwner) }
        store.fileStore.delete("r1")
        val noLongerKept = runCatching { agent.openFile("r1", chart.id, aliceOwner) }

        assertEquals(List(5) { Result.success<InputStream?>(null) }, listOf(anotherOwner, noSuchRun, noSuchFile, notAFileId, noLongerKept))
        assertEquals(listOf(chart), done.files, "a part says that a file was made, not that it is kept")
    }

    @Test
    fun `open file - a run with an owner and no owner passed - refused`() = runBlocking<Unit> {
        val script = TurnScript(calls(draw("c1")))
        val agent = agent(script, store) { ToolContent("chart").withParts(listOf(toolFile(png))) }
        val chart = assertIs<Turn.Completed>(agent.start("Chart the sales", alice, "r1", owner = aliceOwner)).result.files.single()

        val refused = assertFailsWith<KaitConfigurationException> { agent.openFile("r1", chart.id, owner = null) }

        assertEquals("KAIT-E222", refused.code)
        assertTrue("owner" in refused.message!!)
    }

    @Test
    fun `open file - a run without a stored owner is guarded by its run id alone`() = runBlocking {
        val script = TurnScript(calls(draw("c1")), ModelResponse(Message.Assistant("done")), calls(draw("c2")))
        val agent = agent(script, store) { ToolContent("chart").withParts(listOf(toolFile(png))) }
        val invoked = agent.invoke("Chart the sales", alice)
        val turn = assertIs<Turn.Completed>(agent.start("Chart the sales", alice, "r2", owner = null)).result

        assertContentEquals(png, agent.openFile(invoked.runId, invoked.files.single().id, owner = null)!!.use { it.readBytes() })
        assertContentEquals(png, agent.openFile("r2", turn.files.single().id, owner = null)!!.use { it.readBytes() })
        assertNull(agent.openFile(invoked.runId, invoked.files.single().id, aliceOwner), "a run that names no owner is nobody's")
    }

    @Test
    fun `record - a turn with a file keeps the part and no bytes, and its manifest names the file store`() = runBlocking {
        val script = TurnScript(calls(draw("c1")))
        val agent = agent(script, store) { ToolContent("chart").withParts(listOf(toolFile("unmistakable-content-of-the-file".toByteArray(), name = "note.txt"))) }

        val done = assertIs<Turn.Completed>(agent.start("Chart the sales", alice, "r1", owner = aliceOwner)).result

        val stored = store.loadRun("r1")!!
        val everything = stored.run.state.toString() + stored.steps.joinToString { it.toString() } + store.runRecord("r1")
        assertTrue(done.files.single().id in everything, "the run names its file")
        assertFalse("unmistakable" in everything)
        val stores = agent.manifest().getValue("stores").jsonObject
        assertEquals("InMemoryFileStore", (stores.getValue("files") as kotlinx.serialization.json.JsonPrimitive).content)
    }
}
