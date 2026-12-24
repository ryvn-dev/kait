@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.mcp.kaitTools
import dev.ryvn.kait.middleware.listenerMiddleware
import dev.ryvn.kait.otel.openTelemetryListener
import dev.ryvn.kait.rag.DocumentPart
import dev.ryvn.kait.rag.InMemoryDocumentIndex
import dev.ryvn.kait.rag.PassageSearch
import dev.ryvn.kait.rag.SearchScope
import dev.ryvn.kait.rag.searchTools
import dev.ryvn.kait.rag.test.PassageSearchContract
import dev.ryvn.kait.rag.test.StoredDocument
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.tools.sql.ReadOnlyDatabase
import dev.ryvn.kait.tools.sql.sqlTools
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.opentelemetry.api.OpenTelemetry
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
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

        assertEquals(setOf("search", "read_passage"), server.tools.keys)
    }
}

class PublishedPassageSearchContractTest : PassageSearchContract() {
    override suspend fun searchOver(documents: List<StoredDocument>): PassageSearch =
        InMemoryDocumentIndex().apply { documents.forEach { put(it.documentId, listOf(DocumentPart(it.text, it.locator)), it.scope) } }
}
