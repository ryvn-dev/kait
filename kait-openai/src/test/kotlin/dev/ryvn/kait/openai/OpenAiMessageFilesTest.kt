@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.openai

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FileContentPart
import dev.ryvn.kait.InputFile
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.Message
import dev.ryvn.kait.MessageFiles
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.UserInput
import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.InMemoryFileStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.invoke
import dev.ryvn.kait.stream
import dev.ryvn.kait.testlogging.CapturedLogs
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.io.IOException
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** What a request says of the files of a user message, in each request shape, and what is refused before it is sent. */
class OpenAiMessageFilesTest {
    private val bodies = CopyOnWriteArrayList<JsonObject>()

    private val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0D, 0x0A, 0x1A, 0x0A, 1)
    private val pdf = "%PDF-1.7 receipt".toByteArray()
    private val wav = "RIFF0000WAVEfmt ".toByteArray()
    private val mp3 = "ID3 sound".toByteArray()

    private fun base64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    private fun model(
        api: OpenAiApi = OpenAiApi.ChatCompletions,
        baseUrl: String = "https://api.openai.com/v1",
        status: HttpStatusCode = HttpStatusCode.OK,
        answer: String? = null,
    ): OpenAiChatModel {
        val engine = MockEngine { request ->
            val body = Json.parseToJsonElement((request.body as TextContent).text).jsonObject
            bodies += body
            val streamed = body["stream"] == JsonPrimitive(true)
            val content = answer ?: when {
                streamed -> "data: {\"choices\":[{\"delta\":{\"content\":\"hi\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
                api == OpenAiApi.Responses ->
                    """{"status":"completed","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"hi"}]}]}"""
                else -> """{"choices":[{"message":{"role":"assistant","content":"hi"},"finish_reason":"stop"}]}"""
            }
            respond(content, status, headersOf(HttpHeaders.ContentType, if (streamed) "text/event-stream" else "application/json"))
        }
        return OpenAiChatModel(
            apiKey = ApiKey("test"), model = "m", api = api, baseUrl = baseUrl, httpClient = HttpClient(engine) { expectSuccess = false },
        )
    }

    /** The user messages of request [at], as they were sent. */
    private fun users(at: Int = bodies.lastIndex): List<JsonElement> =
        (bodies[at]["messages"] ?: bodies[at].getValue("input")).jsonArray.filter { it.jsonObject["role"] == JsonPrimitive("user") }

    private fun json(text: String): JsonElement = Json.parseToJsonElement(text)

    @Test
    fun `chat completions - the text, then a picture as a data url`() = runBlocking {
        createAgent(model()) {}.invoke(UserInput("What did I pay?", listOf(InputFile.of(png, name = "receipt.png"))))

        val expected = """{"role":"user","content":[{"type":"text","text":"What did I pay?"},""" +
            """{"type":"image_url","image_url":{"url":"data:image/png;base64,${base64(png)}"}}]}"""
        assertEquals(listOf(json(expected)), users())
    }

    @Test
    fun `responses - the text, then a picture as a data url`() = runBlocking {
        createAgent(model(OpenAiApi.Responses)) {}.invoke(UserInput("What did I pay?", listOf(InputFile.of(png))))

        val expected = """{"role":"user","content":[{"type":"input_text","text":"What did I pay?"},""" +
            """{"type":"input_image","image_url":"data:image/png;base64,${base64(png)}"}]}"""
        assertEquals(listOf(json(expected)), users())
    }

    @Test
    fun `every type that is sent, in both shapes and in the order given`() = runBlocking {
        val files = listOf(
            InputFile.of(pdf, name = "bill.pdf"), InputFile.of(pdf + 1), InputFile.of(wav), InputFile.of(mp3),
            InputFile.of(png, mediaType = "image/jpg"), InputFile.of(png + 1, mediaType = "IMAGE/WebP; q=1"), InputFile.of(png + 2, mediaType = "image/gif"),
            InputFile.of(wav + 1, mediaType = "audio/x-wav"), InputFile.of(mp3 + 1, mediaType = "audio/mp3"),
            InputFile.of(wav + 2, mediaType = "audio/wave"),
        )
        createAgent(model()) {}.invoke(UserInput("", files))
        createAgent(model(OpenAiApi.Responses)) {}.invoke(UserInput("", files))

        fun chat(kind: String, fields: String) = json("""{"type":"$kind","$kind":{$fields}}""")
        fun url(type: String, bytes: ByteArray) = "data:$type;base64,${base64(bytes)}"
        val chatParts = listOf(
            chat("file", """"filename":"bill.pdf","file_data":"${url("application/pdf", pdf)}""""),
            chat("file", """"filename":"file.pdf","file_data":"${url("application/pdf", pdf + 1)}""""),
            chat("input_audio", """"data":"${base64(wav)}","format":"wav""""),
            chat("input_audio", """"data":"${base64(mp3)}","format":"mp3""""),
            chat("image_url", """"url":"${url("image/jpeg", png)}""""),
            chat("image_url", """"url":"${url("image/webp", png + 1)}""""),
            chat("image_url", """"url":"${url("image/gif", png + 2)}""""),
            chat("input_audio", """"data":"${base64(wav + 1)}","format":"wav""""),
            chat("input_audio", """"data":"${base64(mp3 + 1)}","format":"mp3""""),
            chat("input_audio", """"data":"${base64(wav + 2)}","format":"wav""""),
        )
        val responsesParts = listOf(
            """{"type":"input_file","filename":"bill.pdf","file_data":"${url("application/pdf", pdf)}"}""",
            """{"type":"input_file","filename":"file.pdf","file_data":"${url("application/pdf", pdf + 1)}"}""",
            """{"type":"input_audio","audio_url":"${url("audio/wav", wav)}"}""",
            """{"type":"input_audio","audio_url":"${url("audio/mpeg", mp3)}"}""",
            """{"type":"input_image","image_url":"${url("image/jpeg", png)}"}""",
            """{"type":"input_image","image_url":"${url("image/webp", png + 1)}"}""",
            """{"type":"input_image","image_url":"${url("image/gif", png + 2)}"}""",
            """{"type":"input_audio","audio_url":"${url("audio/wav", wav + 1)}"}""",
            """{"type":"input_audio","audio_url":"${url("audio/mpeg", mp3 + 1)}"}""",
            """{"type":"input_audio","audio_url":"${url("audio/wav", wav + 2)}"}""",
        ).map(::json)
        assertEquals(chatParts, users(0).single().jsonObject.getValue("content").jsonArray.toList(), "no text part for an empty text")
        assertEquals(responsesParts, users(1).single().jsonObject.getValue("content").jsonArray.toList())
    }

    @Test
    fun `a stream sends the same content as a call`() = runBlocking {
        val input = UserInput("Look", listOf(InputFile.of(png), InputFile.of(pdf)))
        val agent = createAgent(model()) {}
        agent.invoke(input)
        agent.stream(input).toList()
        assertEquals(JsonPrimitive(true), bodies[1]["stream"])
        assertEquals(users(0), users(1))
    }

    @Test
    fun `a file of another type - KAIT-E212 before any call, on invoke and on stream, in both shapes`() = runBlocking {
        val input = UserInput("Watch", listOf(InputFile.of(png), InputFile.of(byteArrayOf(1, 2), name = "clip.mp4", mediaType = "video/mp4")))
        for (api in OpenAiApi.entries) {
            val agent = createAgent(model(api)) {}
            for (call in listOf<suspend () -> Any>({ agent.invoke(input) }, { agent.stream(input).toList() })) {
                val refused = assertFailsWith<KaitConfigurationException> { call() }
                assertEquals("KAIT-E212", refused.code)
                assertTrue(
                    "A file of type 'video/mp4' cannot be sent to this model through kait-openai, and nothing was sent. It sends images " +
                        "(png, jpeg, gif, webp), PDF and audio (wav, mp3). Remove the file or convert it first." in refused.message!!,
                    refused.message,
                )
            }
        }
        assertEquals(0, bodies.size)
    }

    @Test
    fun `the next turn sends the picture again, and once it is deleted a line that says so`() = runBlocking {
        CapturedLogs.clear()
        val files = InMemoryFileStore()
        val agent = createAgent(model()) { checkpointer = InMemoryCheckpointer(); fileStore = files }
        val first = agent.invoke(UserInput("What is this?", listOf(InputFile.of(png, name = "receipt.png"))), "c1")
        agent.invoke("And the date?", "c1")
        assertEquals(users(0).single(), users(1).first())

        files.delete(first.runId)
        assertEquals("hi", agent.invoke("And the shop?", "c1").text)

        val gone = """{"role":"user","content":[{"type":"text","text":"What is this?"},""" +
            """{"type":"text","text":"[file receipt.png, image/png, 9 bytes: no longer stored]"}]}"""
        assertEquals(json(gone), users(2).first())
        assertEquals(1, CapturedLogs.from("dev.ryvn.kait.core.MessageFiles").size)
    }

    @Test
    fun `a file store that fails - its own exception and no call, not a provider that cannot be reached`() = runBlocking {
        val broken = object : MessageFiles() {
            override suspend fun read(part: FileContentPart): ByteArray? = throw IOException("disk gone")
        }
        val model = model()
        val request = ModelRequest(model, listOf(Message.User("x", listOf(FileContentPart("a".repeat(64), 1, "image/png")))))
        for (call in listOf<suspend () -> Any>({ model.complete(request) }, { model.stream(request).toList() })) {
            assertEquals("disk gone", assertFailsWith<IOException> { withContext(broken) { call() } }.message)
        }
        assertEquals(0, bodies.size)
    }

    @Test
    fun `sizes OpenAI states for its own API are checked before the call, and another server answers for itself`() = runBlocking {
        fun large(bytes: Int) = object : MessageFiles() {
            override suspend fun read(part: FileContentPart): ByteArray = ByteArray(bytes)
        }
        fun part(type: String, bytes: Int, id: String = "a") = FileContentPart(id.repeat(64), bytes.toLong(), type, "big")
        suspend fun ask(model: OpenAiChatModel, bytes: Int, vararg parts: FileContentPart) =
            withContext(large(bytes)) { model.complete(ModelRequest(model, listOf(Message.User("x", parts.toList())))) }

        // Four characters for three bytes, after the 22 characters of "data:image/png;base64,": 15,728,622 bytes are 20,971,518 characters.
        val fits = 15_728_622
        ask(model(OpenAiApi.Responses), fits, part("image/png", fits))
        val image = assertFailsWith<KaitConfigurationException> { ask(model(OpenAiApi.Responses), fits + 3, part("image/png", fits + 3)) }
        assertEquals("KAIT-E212", image.code)
        assertTrue(
            "The file 'big' has 15728625 bytes, which are 20971522 characters in a request, and OpenAI's Responses API takes at most 20971520 " +
                "for one, so nothing was sent. Send a smaller file." in image.message!!,
            image.message,
        )
        val half = 27_000_000
        val pdfs = arrayOf(part("application/pdf", half), part("application/pdf", half, "b"))
        for (api in OpenAiApi.entries) {
            val together = assertFailsWith<KaitConfigurationException> { ask(model(api), half, *pdfs) }
            assertTrue("The PDF files of this request have 54000000 bytes together" in together.message!!, together.message)
        }
        assertEquals(1, bodies.size)

        val refusal = """{"error":{"message":"image too large for this server"}}"""
        val local = model(OpenAiApi.Responses, "http://localhost:11434/v1", HttpStatusCode.BadRequest, refusal)
        val answered = assertFailsWith<ProviderException> { ask(local, fits + 3, part("image/png", fits + 3)) }
        assertEquals(400, answered.statusCode)
        assertTrue("image too large for this server" in answered.message!!, answered.message)
    }

    @Test
    fun `a file part on another message than the user's is refused, not dropped`() = runBlocking<Unit> {
        val model = model()
        val part = FileContentPart("a".repeat(64), 1, "image/png")
        val request = ModelRequest(model, listOf(Message.User("x"), Message.Assistant("y", parts = listOf(part))))
        assertEquals("KAIT-E212", assertFailsWith<KaitConfigurationException> { model.complete(request) }.code)
        assertEquals(JsonArray(emptyList()), JsonArray(bodies.toList()))
    }
}
