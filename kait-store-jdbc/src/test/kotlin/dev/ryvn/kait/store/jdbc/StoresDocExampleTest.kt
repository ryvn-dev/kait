@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.core.ConversationStoreCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.sqlite.SQLiteDataSource
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StoresDocExampleTest {
    private val directory: File = Files.createTempDirectory("kait-stores-doc").toFile()
    private val doc = File("../docs/stores.md").readText()

    @AfterEach
    fun deleteDatabase() {
        directory.deleteRecursively()
    }

    @Test
    fun `stores doc agent example keeps history in SQLite`() = runBlocking {
        val chatModel = FakeModel.scripted("Hi there.")
        val databaseUrl = "jdbc:sqlite:${File(directory, "kait.db").path}"

        val dataSource = SQLiteDataSource().apply { url = databaseUrl }
        val store = JdbcConversationStore(dataSource, JdbcDialect.Sqlite)
        store.createSchema()

        val agent = createAgent {
            model = chatModel
            checkpointer = ConversationStoreCheckpointer(store)
        }
        agent.invoke("Hello", conversationId = "user-42")

        assertTrue(doc.contains("val dataSource = SQLiteDataSource().apply { url = \"jdbc:sqlite:kait.db\" }"))
        assertTrue(doc.contains("checkpointer = ConversationStoreCheckpointer(store)"))
        val stored = store.load("user-42")
        assertEquals(listOf<Message>(Message.User("Hello"), Message.Assistant("Hi there.")), stored.messages)
    }

    @Test
    fun `the stores doc's statements for totals of limits run, and leave a total that still holds something`() = runBlocking {
        fun documented(start: String): String =
            Regex("`(\\Q$start\\E[^`]*)`").findAll(doc).single().groupValues[1].replace("\n", " ")
        val dataSource = SQLiteDataSource().apply { url = "jdbc:sqlite:${File(directory, "kait.db").path}" }
        val store = JdbcExecutionStore(dataSource, JdbcDialect.Sqlite)
        store.createSchema()
        fun run(sql: String) = dataSource.connection.use { connection -> connection.createStatement().use { it.executeUpdate(sql) } }
        val old = "refund-cents/customer-7/2026-11-30"
        val open = "refund-cents/customer-8/2026-11-30"
        val today = "refund-cents/customer-7/2026-12-24"
        for (key in listOf(old, open, today)) store.addToLimitTotal(key, 5)
        run("UPDATE kait_limit_totals SET held = 60 WHERE limit_key IN ('$open', '$today')")

        assertEquals(1, run(documented("DELETE FROM kait_limit_totals")))
        assertEquals(listOf(0L to 0L, 5L to 60L, 5L to 60L), listOf(old, open, today).map { store.limitTotal(it) }.map { it.used to it.held })
        assertEquals(1, run(documented("UPDATE kait_limit_totals")))
        assertEquals(6000L to 0L, store.limitTotal(today).let { it.used to it.held })
    }

    @Test
    fun `stores doc shows the exact schema and the migrations of both dialects`() {
        val dataSource = SQLiteDataSource()
        val documented = Regex("```sql\n(.*?)\n```", RegexOption.DOT_MATCHES_ALL).findAll(doc).map { it.groupValues[1] }.toList()

        assertEquals(
            listOf(
                JdbcConversationStore(dataSource, JdbcDialect.Sqlite).schema.joinToString(";\n\n", postfix = ";"),
                JdbcConversationStore(dataSource, JdbcDialect.PostgreSql).schema.joinToString(";\n\n", postfix = ";"),
                JdbcConversationStore(dataSource, JdbcDialect.Sqlite).migrationFromVersion1.joinToString(";\n\n", postfix = ";"),
                JdbcConversationStore(dataSource, JdbcDialect.PostgreSql).migrationFromVersion1.joinToString(";\n\n", postfix = ";"),
                JdbcExecutionStore(dataSource, JdbcDialect.Sqlite).schema.joinToString(";\n\n", postfix = ";"),
                JdbcExecutionStore(dataSource, JdbcDialect.PostgreSql).schema.joinToString(";\n\n", postfix = ";"),
                JdbcExecutionStore(dataSource, JdbcDialect.Sqlite).migrationFromVersion4.joinToString(";\n\n", postfix = ";"),
                JdbcExecutionStore(dataSource, JdbcDialect.PostgreSql).migrationFromVersion4.joinToString(";\n\n", postfix = ";"),
                JdbcExecutionStore(dataSource, JdbcDialect.Sqlite).migrationFromVersion5.joinToString(";\n\n", postfix = ";"),
                JdbcExecutionStore(dataSource, JdbcDialect.PostgreSql).migrationFromVersion5.joinToString(";\n\n", postfix = ";"),
                JdbcExecutionStore(dataSource, JdbcDialect.Sqlite).migrationFromVersion6.joinToString(";\n\n", postfix = ";"),
                JdbcExecutionStore(dataSource, JdbcDialect.PostgreSql).migrationFromVersion6.joinToString(";\n\n", postfix = ";"),
                JdbcFileStore(dataSource, JdbcDialect.Sqlite).schema.joinToString(";\n\n", postfix = ";"),
                JdbcFileStore(dataSource, JdbcDialect.PostgreSql).schema.joinToString(";\n\n", postfix = ";"),
            ),
            documented,
        )
    }

    @Test
    fun `stores doc execution example leaves a completed step that a new store reads back`() = runBlocking {
        val databaseUrl = "jdbc:sqlite:${File(directory, "kait.db").path}"
        val state = JsonObject(mapOf("hotel" to JsonPrimitive("hotel-1")))
        val intent = JsonObject(mapOf("idempotencyKey" to JsonPrimitive("run-7/book-room/1")))
        val hotel = object {
            fun book(request: String): JsonElement = JsonObject(mapOf("confirmation" to JsonPrimitive("C-$request")))
        }
        val request = "42"
        val dataSource = SQLiteDataSource().apply { url = databaseUrl }

        val store = JdbcExecutionStore(dataSource, JdbcDialect.Sqlite)
        store.createSchema()

        val book = StepKey("book-room", 1)
        var version = store.saveRun("run-7", RunStatus.Running, state, RunSnapshot.NO_VERSION)
        version = store.startStep("run-7", book, intent, version)
        val confirmation = hotel.book(request) // the external call
        version = store.completeStep("run-7", book, confirmation, version)

        listOf(
            "val store = JdbcExecutionStore(dataSource, JdbcDialect.Sqlite)",
            "var version = store.saveRun(\"run-7\", RunStatus.Running, state, RunSnapshot.NO_VERSION)",
            "version = store.startStep(\"run-7\", book, intent, version)",
            "version = store.completeStep(\"run-7\", book, confirmation, version)",
        ).forEach { assertTrue(doc.contains(it), it) }
        val reopened = JdbcExecutionStore(SQLiteDataSource().apply { url = databaseUrl }, JdbcDialect.Sqlite).loadRun("run-7")!!
        assertEquals(StepRecord.Completed(book, intent, confirmation, version), reopened.stepRecord(book))
        assertEquals(version, reopened.run.version)
    }
}
