@file:OptIn(ExperimentalKaitApi::class)

import dev.langchain4j.data.embedding.Embedding
import dev.langchain4j.data.segment.TextSegment
import dev.langchain4j.model.embedding.EmbeddingModel
import dev.langchain4j.model.output.Response
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.mcp.kaitTools
import dev.ryvn.kait.middleware.listenerMiddleware
import dev.ryvn.kait.otel.openTelemetryListener
import dev.ryvn.kait.rag.DocumentPart
import dev.ryvn.kait.rag.InMemoryDocumentIndex
import dev.ryvn.kait.rag.PassageSearch
import dev.ryvn.kait.rag.SearchScope
import dev.ryvn.kait.rag.langchain4j.LangChain4jDocumentIndex
import dev.ryvn.kait.rag.pdf.readPdf
import dev.ryvn.kait.rag.searchTools
import dev.ryvn.kait.rag.test.PassageSearchContract
import dev.ryvn.kait.rag.test.StoredDocument
import dev.ryvn.kait.runScope
import dev.ryvn.kait.strategies.readChildren
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.tools.code.codeToolsContract
import dev.ryvn.kait.tools.files.fileTools
import dev.ryvn.kait.tools.sheets.SheetFile
import dev.ryvn.kait.tools.sql.ReadOnlyDatabase
import dev.ryvn.kait.tools.sql.sqlTools
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.opentelemetry.api.OpenTelemetry
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

class BomConsumerTest {
    @TempDir
    lateinit var directory: Path

    private val acme = SearchScope("tenant" to "acme")

    @Test
    fun anAgentUsesTheOptionalModules() = runBlocking {
        val index = InMemoryDocumentIndex().apply { put("lease", "The rent is 900.", acme) }
        val file = directory.resolve("sales.db")
        DriverManager.getConnection("jdbc:sqlite:$file").use { connection ->
            connection.createStatement().use { it.execute("CREATE TABLE sales(amount REAL)") }
        }
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("search", """{"query":"rent"}"""),
            FakeStep.toolCall("sql_list_tables"),
            FakeStep.reply("done"),
        )
        val agent = createAgent {
            this.model = model
            middleware { use(listenerMiddleware(openTelemetryListener(OpenTelemetry.noop().getTracer("consumer"), "openai", "consumer"))) }
            tools {
                searchTools(index, about = "the leases") { acme }
                sqlTools { ReadOnlyDatabase.sqlite(file) }
            }
        }

        assertEquals("done", agent.invoke("What is the rent?").text)

        val (found, tables) = model.requests.last().messages.filterIsInstance<Message.ToolOutput>().map { it.text }
        assertContains(found, "The rent is 900.")
        assertContains(tables, "sales")
    }

    @Test
    fun anMcpServerOffersKaitTools() {
        val server = Server(Implementation("consumer", "1.0.0"), ServerOptions(ServerCapabilities(tools = ServerCapabilities.Tools())))

        server.kaitTools(Unit) { searchTools(InMemoryDocumentIndex(), about = "the leases") { acme } }

        assertEquals(setOf("search", "read_passage", "find_text", "list_documents", "read_at"), server.tools.keys)
    }

    @Test
    fun aLangChain4jStoreIsSearched() = runBlocking {
        val index = LangChain4jDocumentIndex(InMemoryEmbeddingStore(), OneVector)
        index.put("lease", listOf(DocumentPart("The rent is 900.", "page 1")), acme)

        assertEquals("The rent is 900.", index.search("rent", acme, limit = 5).passages.single().text)
    }

    @Test
    fun aPdfIsReadByPage() = runBlocking {
        val pdf = readPdf("lease.pdf", Files.write(directory.resolve("lease.pdf"), onePagePdf("The rent is 900.")))

        assertEquals("The rent is 900.", pdf.parts.single().text)
    }

    @Test
    fun aSheetIsImportedWithTheDriverOfTheApplication() = runBlocking {
        val sheets = SheetFile.open(Files.writeString(directory.resolve("sales.csv"), "region,amount\nNorth,3\n"))

        assertEquals(1L, sheets.importTo(directory.resolve("upload.db")).single().rows)
    }

    @Test
    fun anAgentReadsAFileOfTheApplication() = runBlocking {
        Files.writeString(directory.resolve("notes.md"), "Sign on Monday.\n")
        val fake = FakeModel.ofSteps(FakeStep.toolCall("file_read", """{"path":"notes.md"}"""), FakeStep.reply("On Monday."))
        val agent = createAgent {
            model = fake
            tools { fileTools { directory } }
        }

        assertEquals("On Monday.", agent.invoke("When do we sign?").text)
        assertContains(fake.requests.last().messages.filterIsInstance<Message.ToolOutput>().single().text, "Sign on Monday.")
    }

    @Test
    fun severalBranchesAreAsked() = runBlocking {
        val agent = createAgent { model = FakeModel(emptyList()) }

        val answers = agent.runScope(InMemoryExecutionStore(), "contract-7") {
            readChildren<String>("reviews", 1, boundTo = "sign?", "legal" to { "yes" }, "finance" to { "no" })
        }

        assertEquals(mapOf("legal" to "yes", "finance" to "no"), answers)
    }

    // The contract starts no container, so this needs no Docker.
    @Test
    fun theCodeToolStatesItsContract() {
        assertContains(codeToolsContract().toString(), "run_python")
    }

    private fun onePagePdf(text: String): ByteArray {
        val content = "BT /F1 12 Tf 50 700 Td ($text) Tj ET"
        val objects = listOf(
            "<< /Type /Catalog /Pages 2 0 R >>",
            "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Contents 4 0 R /Resources << /Font << /F1 5 0 R >> >> >>",
            "<< /Length ${content.length} >>\nstream\n$content\nendstream",
            "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
        )
        val file = StringBuilder("%PDF-1.7\n")
        val offsets = objects.mapIndexed { index, body -> file.length.also { file.append("${index + 1} 0 obj\n$body\nendobj\n") } }
        val table = file.length
        file.append("xref\n0 ${objects.size + 1}\n0000000000 65535 f \n")
        offsets.forEach { file.append("%010d 00000 n \n".format(it)) }
        file.append("trailer\n<< /Size ${objects.size + 1} /Root 1 0 R >>\nstartxref\n$table\n%%EOF\n")
        return file.toString().toByteArray(Charsets.US_ASCII)
    }
}

/** Gives every text the same vector: the test asks whether the published classes fit together, not what is close. */
private object OneVector : EmbeddingModel {
    override fun embedAll(segments: List<TextSegment>): Response<List<Embedding>> =
        Response.from(segments.map { Embedding.from(floatArrayOf(1f, 1f)) })
}

class PublishedPassageSearchContractTest : PassageSearchContract() {
    override suspend fun searchOver(documents: List<StoredDocument>): PassageSearch =
        InMemoryDocumentIndex().apply { documents.forEach { put(it.documentId, listOf(DocumentPart(it.text, it.locator)), it.scope) } }
}
