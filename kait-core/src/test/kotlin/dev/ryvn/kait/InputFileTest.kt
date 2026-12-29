@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.InMemoryFileStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.testlogging.CapturedLogs
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.event.Level
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.writeBytes
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Serializable
private data class Total(val cents: Int)

@Serializable
private data class Sketch(val of: String)

internal val receiptPng: ByteArray =
    byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(2000) { (it % 251).toByte() }

internal fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

/** A model that answers from [replies] and keeps, for each request, the bytes `messageFile` gave for each file of the user messages. */
internal class LookingModel(vararg replies: ModelResponse) {
    private val script = replies.toList()
    private val next = AtomicInteger()
    val requests = CopyOnWriteArrayList<ModelRequest>()
    val looked = CopyOnWriteArrayList<List<ByteArray?>>()

    fun model(): ChatModel = FakeModel { request ->
        requests += request
        looked += request.userParts().map { messageFile(it) }
        script.getOrElse(next.getAndIncrement()) { ModelResponse(Message.Assistant("done")) }
    }
}

internal fun ModelRequest.userParts(): List<FileContentPart> =
    messages.filterIsInstance<Message.User>().flatMap { it.parts }.filterIsInstance<FileContentPart>()

/** A store over [kept] whose save reads 100 bytes of the content, closes it, and then does what [then] says. */
internal fun stoppingEarly(kept: FileStore, then: suspend (String, FileContentPart, () -> InputStream) -> Unit): FileStore = object : FileStore by kept {
    override suspend fun save(runId: String, file: FileContentPart, content: () -> InputStream) {
        content().use { it.readNBytes(100) }
        then(runId, file, content)
    }
}

/** A message with files: what the model is given,what is refused before the run, and what a conversation keeps. */
class InputFileTest {
    private val files = InMemoryFileStore()

    @BeforeTest
    fun clear() = CapturedLogs.clear()

    private fun agent(looking: LookingModel, settings: AgentBuilder<Unit>.() -> Unit = {}): SimpleAgent = createAgent {
        model = looking.model()
        fileStore = files
        settings()
    }

    private suspend fun ids(): Set<String> = files.saved(Instant.MAX, limit = 1000).mapTo(mutableSetOf()) { it.id }

    /** Every way to send [input] to [agent], by name. */
    private fun ways(agent: SimpleAgent, input: UserInput): Map<String, suspend () -> Any?> = mapOf(
        "invoke" to { agent.invoke(input) },
        "stream" to { agent.stream(input).toList() },
        "start" to { agent.start(input, runId = "r1", owner = null) },
        "streamTurn" to { agent.streamTurn(input, runId = "r1", owner = null).toList() },
        "invoke with a type" to { agent.invoke<Total>(input) },
    )

    @Test
    fun `invoke with a picture - the model gets the text, a part that names the file, and its bytes from the store`() = runBlocking {
        val looking = LookingModel()

        val result = agent(looking).invoke(UserInput("What did I pay?", listOf(InputFile.of(receiptPng, name = "my receipt.png"))))

        assertEquals("done", result.text)
        val sent = assertIs<Message.User>(looking.requests.single().messages.single())
        val part = FileContentPart(sha256(receiptPng), receiptPng.size.toLong(), "image/png", "my_receipt.png", result.runId)
        assertEquals(Message.User("What did I pay?", listOf(part)), sent)
        assertContentEquals(receiptPng, looking.looked.single().single())
        assertEquals(emptyList(), result.files, "files lists what the tools made, not what the user sent")
    }

    @Test
    fun `every entry point hands the files over`() = runBlocking {
        val input = UserInput("Read it", listOf(InputFile.of(receiptPng)))
        for (way in ways(agent(LookingModel()), input).keys) {
            val looking = LookingModel(ModelResponse(Message.Assistant("""{"cents":1250}""")))
            ways(agent(looking) { executionStore = InMemoryExecutionStore() }, input).getValue(way)()
            assertContentEquals(receiptPng, looking.looked.single().single(), way)
        }
    }

    @Test
    fun `path, bytes and a function that opens a stream give the same part, and the type comes from the first bytes`() = runBlocking {
        val path = Files.createTempDirectory("input").resolve("receipt.png").also { it.writeBytes(receiptPng) }
        val looking = LookingModel()
        val given = receiptPng.copyOf()
        val ofBytes = InputFile.of(given, name = "receipt.png")
        given.fill(0)

        agent(looking).invoke(
            UserInput("", listOf(InputFile.of(path), ofBytes, InputFile.of("receipt.png", null) { ByteArrayInputStream(receiptPng) })),
        )

        val parts = looking.requests.single().userParts()
        assertEquals(1, parts.toSet().size, "$parts")
        assertEquals("image/png" to "receipt.png", parts.first().let { it.mediaType to it.name })
        assertEquals(1, ids().size)

        fun wave(vararg head: Any): ByteArray = head.map { if (it is String) it.toByteArray() else byteArrayOf((it as Int).toByte()) }.reduce(ByteArray::plus)
        val kinds = mapOf(
            "audio/wav" to wave("RIFF", 1, 2, 3, 4, "WAVEfmt "), "audio/mpeg" to wave("ID3", 4, 0), "application/pdf" to "%PDF-1.7".toByteArray(),
            "image/jpeg" to wave(0xFF, 0xD8, 0xFF, 0xE0), "text/plain" to "plain".toByteArray(),
        )
        val sounds = LookingModel()
        agent(sounds).invoke(UserInput("", kinds.values.map { InputFile.of(it) } + InputFile.of(wave(0xFF, 0xFB, 0x90, 0)) + InputFile.of(wave(0xFF, 0xF1, 0x50, 0))))
        assertEquals(kinds.keys.toList() + "audio/mpeg" + "application/octet-stream", sounds.requests.single().userParts().map { it.mediaType })
    }

    @Test
    fun `a file over a limit, of a type not allowed or that cannot be read - KAIT-E150 on every entry point, no model call, nothing kept`() = runBlocking<Unit> {
        fun tiny(count: Int) = List(count) { InputFile.of("file $it".toByteArray()) }
        val gone = Files.createTempDirectory("input").resolve("gone.png")
        val cases: List<Triple<AgentBuilder<Unit>.() -> Unit, List<InputFile>, String>> = listOf(
            Triple(
                { maxFileBytes = 100 }, listOf(InputFile.of(receiptPng, name = "a.png")),
                "File 1 of the message, 'a.png', was not accepted: it has more than 100 bytes, which is maxFileBytes, so nothing ran. " +
                    "Send a smaller file, or raise maxFileBytes in the agent's builder.",
            ),
            Triple(
                {}, tiny(33),
                "File 33 of the message was not accepted: the run already has 32 files and maxFilesPerRun is 32, so nothing ran. " +
                    "Send fewer or smaller files, or raise the limit in the agent's builder.",
            ),
            Triple(
                { maxFileBytesPerRun = 10 }, tiny(2),
                "File 2 of the message was not accepted: it has 6 bytes, the run's files have 6, and maxFileBytesPerRun is 10, so nothing ran. " +
                    "Send fewer or smaller files, or raise the limit in the agent's builder.",
            ),
            Triple(
                { fileMediaTypes = setOf("image/png", "image/jpeg") }, listOf(InputFile.of("%PDF-1.7".toByteArray())),
                "File 1 of the message was not accepted: its media type is application/pdf and fileMediaTypes allows only image/jpeg, image/png, " +
                    "so nothing ran. Send a file of an allowed type, or add the type to fileMediaTypes in the agent's builder.",
            ),
            Triple(
                {}, listOf(InputFile.of(gone)),
                "File 1 of the message, 'gone.png', was not accepted: it could not be read (NoSuchFileException), so nothing ran. Check the path, " +
                    "or that the function given for it opens a new stream on each call; the cause says what failed.",
            ),
        )
        for ((settings, sent, sentence) in cases) {
            val looking = LookingModel()
            val store = InMemoryExecutionStore()
            val agent = agent(looking) { executionStore = store; settings() }
            for ((way, call) in ways(agent, UserInput("Look", sent))) {
                val refused = assertFailsWith<KaitConfigurationException>(way) { call() }
                assertEquals("KAIT-E150", refused.code, way)
                assertTrue(refused.message!!.startsWith("KAIT-E150: $sentence"), "$way: ${refused.message}")
            }
            assertEquals(0, looking.requests.size, sentence)
            assertNull(store.loadRun("r1"), sentence)
        }
        assertEquals(emptySet(), ids())
        val unread = assertFailsWith<KaitConfigurationException> { agent(LookingModel()).invoke(UserInput("", listOf(InputFile.of(gone)))) }
        assertIs<NoSuchFileException>(unread.cause)
    }

    @Test
    fun `a file that gives other bytes, or fails, when it is saved - KAIT-E150 and no model call`() = runBlocking<Unit> {
        val looking = LookingModel()
        fun second(then: () -> InputStream): InputFile {
            val opened = AtomicInteger()
            return InputFile.of("a.png", null) { if (opened.getAndIncrement() == 0) ByteArrayInputStream(receiptPng) else then() }
        }
        val changed = assertFailsWith<KaitConfigurationException> {
            agent(looking).invoke(UserInput("", listOf(second { ByteArrayInputStream(receiptPng.reversedArray()) })))
        }
        assertTrue(
            "File 1 of the message, 'a.png', was not accepted: it changed between the two times it was read, so nothing ran. " +
                "Send a file that nothing writes to any more, or its bytes." in changed.message!!,
            changed.message,
        )
        val failing = object : InputStream() {
            override fun read(): Int = throw IOException("the share is gone")
        }
        for (then in listOf<() -> InputStream>({ throw IOException("the share is gone") }, { failing })) {
            val failed = assertFailsWith<KaitConfigurationException> { agent(looking).invoke(UserInput("", listOf(second(then)))) }
            assertEquals("KAIT-E150" to "the share is gone", failed.code to failed.cause?.message)
        }
        // A store that takes whatever it is given is not believed.
        val credulous = object : FileStore by files {
            override suspend fun save(runId: String, file: FileContentPart, content: () -> InputStream) {
                val given = content().use { it.readBytes() }
                files.save(runId, file) { ByteArrayInputStream(if (given.contentEquals(receiptPng)) given else receiptPng) }
            }
        }
        val refused = assertFailsWith<KaitConfigurationException> {
            agent(looking) { fileStore = credulous }.invoke(UserInput("", listOf(second { ByteArrayInputStream(receiptPng.reversedArray()) })))
        }
        assertEquals("KAIT-E150", refused.code)
        assertEquals(emptySet(), ids())
        assertEquals(0, looking.requests.size)
    }

    @Test
    fun `a store that stopped reading early and has the whole file is believed`() = runBlocking {
        val stores = mapOf<String, FileStore>(
            "reads again from the start" to stoppingEarly(files) { runId, file, content -> files.save(runId, file, content) },
            "finds the file there meanwhile" to stoppingEarly(files) { runId, file, _ -> files.save(runId, file) { ByteArrayInputStream(receiptPng) } },
            "goes back to a mark" to object : FileStore by files {
                override suspend fun save(runId: String, file: FileContentPart, content: () -> InputStream) = files.save(runId, file) {
                    content().also {
                        if (it.markSupported()) {
                            it.mark(Int.MAX_VALUE)
                            it.readAllBytes()
                            it.reset()
                        }
                    }
                }
            },
        )
        for ((what, store) in stores) {
            val looking = LookingModel()
            agent(looking) { fileStore = store }.invoke(UserInput("", listOf(InputFile.of(receiptPng))))
            assertContentEquals(receiptPng, looking.looked.single().single(), what)
        }
    }

    @Test
    fun `a store that read a part of a file and does not have it - its own failure, not a file that changed`() = runBlocking<Unit> {
        val looking = LookingModel()
        val failed = assertFailsWith<IllegalStateException> {
            agent(looking) { fileStore = stoppingEarly(files) { _, _, _ -> } }.invoke(UserInput("", listOf(InputFile.of(receiptPng))))
        }
        assertTrue("does not have its bytes" in failed.message!!, failed.message)
        assertEquals(0, looking.requests.size)
    }

    @Test
    fun `a file store that cannot take the bytes - its own failure, before the run`() = runBlocking<Unit> {
        val looking = LookingModel()
        val store = InMemoryExecutionStore()
        val small = agent(looking) { fileStore = InMemoryFileStore(maxBytes = 10); executionStore = store }
        for ((way, call) in ways(small, UserInput("", listOf(InputFile.of(receiptPng))))) {
            val failed = assertFailsWith<IllegalArgumentException>(way) { call() }
            assertTrue("this store holds 10 in all" in failed.message!!, "$way: ${failed.message}")
        }
        assertNull(store.loadRun("r1"))
        assertEquals(0, looking.requests.size)
        val none = createAgent { model = looking.model(); executionStore = object : ExecutionStore by store {} }
        assertEquals("KAIT-E247", assertFailsWith<KaitConfigurationException> { none.invoke(UserInput("", listOf(InputFile.of(receiptPng)))) }.code)
    }

    @Test
    fun `a conversation keeps the reference and none of the bytes, and its next turn gives the model the file again`() = runBlocking {
        val conversations = InMemoryCheckpointer()
        val looking = LookingModel()
        val agent = agent(looking) { checkpointer = conversations }

        val first = agent.invoke(UserInput("What is this?", listOf(InputFile.of(receiptPng))), conversationId = "c1")
        agent.invoke("And the date?", conversationId = "c1")

        val kept = conversations.load("c1").filterIsInstance<Message.User>()
        val stored = kept.map { kotlinx.serialization.json.Json.encodeToString(Message.serializer(), it) }
        assertTrue(sha256(receiptPng) in stored.first(), "$stored")
        assertFalse(Base64.getEncoder().encodeToString(receiptPng).take(40) in stored.toString())
        assertEquals(first.runId, looking.requests[1].userParts().single().run)
        assertContentEquals(receiptPng, looking.looked[1].single())
    }

    @Test
    fun `a file that was deleted - null for the provider, the run goes on, and one warning names the run`() = runBlocking {
        val looking = LookingModel(ModelResponse(Message.Assistant("a receipt")), calls(ToolCall("c1", "sketch", buildJsonObject { put("of", "it") })))
        val agent = agent(looking) {
            checkpointer = InMemoryCheckpointer()
            tools { readTool<Sketch>("sketch", "Sketches") { "sketched" } }
        }
        val first = agent.invoke(UserInput("What is this?", listOf(InputFile.of(receiptPng, name = "a.png"))), conversationId = "c1")
        files.delete(first.runId)

        val second = agent.invoke("And the date?", conversationId = "c1")

        assertEquals("done", second.text)
        assertEquals(listOf(null, null), looking.looked.drop(1).map { it.single() }, "two model calls, both without the bytes")
        val warning = CapturedLogs.from("dev.ryvn.kait.core.MessageFiles").single()
        assertEquals(Level.WARN, warning.level)
        assertEquals(listOf(second.runId, first.runId), listOf("runId", "fileRunId").map { warning.keyValues[it] })
        assertFalse("a.png" in warning.toString(), "a name can say what the file is")
    }

    @Test
    fun `files of the message and of the tools count together`() = runBlocking {
        val looking = LookingModel(calls(ToolCall("c1", "sketch", buildJsonObject { put("of", "it") })))
        val agent = agent(looking) {
            maxFilesPerRun = 1
            tools { readTool<Sketch, ToolContent>("sketch", "Sketches") { ToolContent("ok").withParts(listOf(toolFile("sketch".toByteArray()))) } }
        }

        agent.invoke(UserInput("Sketch it", listOf(InputFile.of(receiptPng))))

        val output = looking.requests.last().messages.filterIsInstance<Message.ToolOutput>().single()
        assertTrue("the run already has 1 files and maxFilesPerRun is 1" in output.text, output.text)
    }

    @Test
    fun `a child agent gets the text it was sent and not the files of the message`() = runBlocking {
        val asked = CopyOnWriteArrayList<ModelRequest>()
        val shop = Shop()
        val store = InMemoryExecutionStore()
        val child = shop.child(store, model = FakeModel { request -> asked += request; shop.childModel().complete(request) }) { fileStore = files }
        val parent = shop.parent(store, child) { fileStore = files }

        val input = UserInput("Order what the picture shows", listOf(InputFile.of(receiptPng)))
        val turn = parent.start(input, Customer("ann"), runId = "r1", owner = TurnOwner("ann", "acme"))

        assertEquals(listOf("lamp"), shop.reserved.toList())
        assertEquals(1, assertIs<Turn.Completed>(turn).result.messages.filterIsInstance<Message.User>().single().parts.size)
        assertTrue(asked.isNotEmpty())
        assertEquals(emptyList(), asked.flatMap { it.userParts() })
    }

    @Test
    fun `messageFile outside a model call - KAIT-E265 that says how to ask`() = runBlocking<Unit> {
        val part = FileContentPart(sha256(receiptPng), 3, "image/png", "a.png", "r1")
        val refused = assertFailsWith<KaitConfigurationException> { messageFile(part) }
        assertEquals("KAIT-E265", refused.code)
        assertTrue("'a.png'" in refused.message!! && "KaitRun.callModel" in refused.message!!, refused.message)
    }

    @Test
    fun `a message without files is the message alone`() = runBlocking {
        val looking = LookingModel()
        agent(looking).invoke(UserInput("Hello"))
        assertEquals(Message.User("Hello"), looking.requests.single().messages.single())
        assertEquals(UserInput("Hello"), UserInput("Hello", emptyList()))
        val file = InputFile.of(receiptPng, "a.png")
        assertEquals(UserInput("Hi", listOf(file)), UserInput("Hello").withText("Hi").withFiles(listOf(file)))
        assertEquals("UserInput(text=Hi, files=[InputFile(name=a.png, mediaType=null)])", UserInput("Hi", listOf(file)).toString())
    }
}
