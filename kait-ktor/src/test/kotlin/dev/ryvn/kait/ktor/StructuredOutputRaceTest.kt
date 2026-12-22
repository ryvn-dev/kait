@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.StructuredOutput
import dev.ryvn.kait.Usage
import dev.ryvn.kait.core.ConversationStoreCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.store.jdbc.JdbcConversationStore
import dev.ryvn.kait.store.jdbc.JdbcDialect
import dev.ryvn.kait.test.FakeModel
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.postgresql.ds.PGSimpleDataSource
import org.sqlite.SQLiteDataSource
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

@Serializable
private data class Seat(val seat: String)

/** Two agents, each with its own JDBC store over one database, answer one conversation version over HTTP at once. */
abstract class StructuredOutputRace {
    protected abstract val dialect: JdbcDialect

    protected abstract val tableName: String

    protected abstract fun newDataSource(): DataSource

    protected open fun prepareStorage() {}

    protected open fun disposeStorage() {}

    @BeforeEach
    fun createTable() {
        prepareStorage()
        runBlocking { newStore().createSchema() }
    }

    @AfterEach
    fun dropTable() {
        disposeStorage()
    }

    private fun newStore() = JdbcConversationStore(newDataSource(), dialect, tableName)

    @Test
    fun `two agents racing on one stored conversation save once and answer the other with a version conflict, not re-run`() = testApplication {
        val modelCalls = AtomicInteger()
        val arrived = AtomicInteger()
        val bothLoaded = CompletableDeferred<Unit>()
        fun racer() = createAgent {
            model = FakeModel {
                modelCalls.incrementAndGet()
                if (arrived.incrementAndGet() == 2) bothLoaded.complete(Unit)
                bothLoaded.await()
                ModelResponse(Message.Assistant("""{"seat":"7A"}"""), Usage(1, 1), FinishReason.Stop)
            }
            maxRetries = 0
            checkpointer = ConversationStoreCheckpointer(newStore())
        }
        val seats = StructuredOutput(Seat.serializer())
        application {
            install(Kait) { principalId = { call -> call.request.headers["X-User"] } }
            routing {
                kaitStructuredOutput(racer(), seats, path = "/first")
                kaitStructuredOutput(racer(), seats, path = "/second")
            }
        }

        val answers = withTimeout(10_000) {
            coroutineScope {
                listOf("first", "second").map { turn ->
                    async {
                        val response = client.post("/$turn") {
                            contentType(ContentType.Application.Json)
                            header("X-User", "alice")
                            setBody("""{"message":"$turn","conversationId":"c1"}""")
                        }
                        Triple(turn, response.status, response.bodyAsText())
                    }
                }.awaitAll()
            }
        }

        assertEquals(listOf(HttpStatusCode.OK, HttpStatusCode.Conflict), answers.map { it.second }.sortedBy { it.value }, answers.toString())
        val conflict = Json.parseToJsonElement(answers.single { it.second == HttpStatusCode.Conflict }.third).jsonObject.getValue("error").jsonObject
        assertEquals("conversation_version_conflict", conflict.getValue("type").jsonPrimitive.content)
        assertEquals("KAIT-E124", conflict.getValue("code").jsonPrimitive.content)
        assertFalse(conflict.getValue("retryable").jsonPrimitive.boolean)
        assertEquals(2, modelCalls.get(), "one model call per request, none replayed")
        val winner = answers.single { it.second == HttpStatusCode.OK }.first
        val stored = newStore().load(conversationIdFor("alice", "c1")!!)
        assertEquals(listOf(winner), stored.messages.filterIsInstance<Message.User>().map { it.text })
    }
}

class SqliteStructuredOutputRaceTest : StructuredOutputRace() {
    private val directory: File = Files.createTempDirectory("kait-ktor-race").toFile()

    override val dialect: JdbcDialect = JdbcDialect.Sqlite

    override val tableName: String = "kait_conversations"

    override fun newDataSource(): DataSource =
        SQLiteDataSource().apply { url = "jdbc:sqlite:${File(directory, "conversations.db").path}" }

    override fun disposeStorage() {
        directory.deleteRecursively()
    }
}

class PostgresStructuredOutputRaceTest : StructuredOutputRace() {
    private val databaseUrl: String? = System.getenv("KAIT_TEST_POSTGRES_URL")?.takeIf { it.isNotBlank() }

    override val dialect: JdbcDialect = JdbcDialect.PostgreSql

    override val tableName: String = "kait_ktor_race_" + UUID.randomUUID().toString().replace("-", "").take(12)

    override fun prepareStorage() {
        assumeTrue(databaseUrl != null, "KAIT_TEST_POSTGRES_URL is not set, so the PostgreSQL structured output race was not run.")
    }

    override fun newDataSource(): DataSource = PGSimpleDataSource().apply { setURL(databaseUrl) }

    override fun disposeStorage() {
        if (databaseUrl == null) return
        newDataSource().connection.use { connection ->
            connection.createStatement().use { statement ->
                listOf(tableName, "${tableName}_hwm", "${tableName}_schema").forEach { statement.execute("DROP TABLE IF EXISTS $it") }
            }
        }
    }
}
