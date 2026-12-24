@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.Message
import dev.ryvn.kait.UnknownContentPart
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.VersionedConversation
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.sqlite.SQLiteDataSource
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class JdbcStoreFormatAndSchemaTest {
    private val directory: File = Files.createTempDirectory("kait-sqlite-format").toFile()
    private val dataSource = SQLiteDataSource().apply { url = "jdbc:sqlite:${File(directory, "store.db").path}" }

    @AfterEach
    fun deleteDatabase() {
        directory.deleteRecursively()
    }

    @Test
    fun `payload is versioned json with stable message type names`() = runTest {
        val store = JdbcConversationStore(dataSource, JdbcDialect.Sqlite)
        store.createSchema()
        store.save(
            "c1",
            listOf(
                Message.System("s"),
                Message.User("u"),
                Message.Assistant("", listOf(ToolCall("call_1", "lookup", buildJsonObject { }))),
                Message.ToolOutput("call_1", "r"),
            ),
            VersionedConversation.NO_VERSION,
        )

        val payload = Json.parseToJsonElement(rawPayload("kait_conversations", "c1")).jsonObject

        assertEquals(1, payload.getValue("format").jsonPrimitive.int)
        assertEquals(
            listOf("system", "user", "assistant", "tool_result"),
            payload.getValue("messages").jsonArray.map { it.jsonObject.getValue("type").jsonPrimitive.content },
        )
    }

    @Test
    fun `a tool result without a name is stored byte for byte as before and old rows still load`() {
        val stored = """{"format":1,"messages":[{"type":"tool_result","toolCallId":"c1","text":"ok","isError":false}]}"""

        assertEquals(stored, encodePayload(listOf(Message.ToolOutput("c1", "ok"))))
        assertEquals(listOf<Message>(Message.ToolOutput("c1", "ok")), decodePayload("c1", stored))
    }

    @Test
    fun `a tool result name round trips through the stored payload`() {
        val named = listOf<Message>(Message.ToolOutput("c1", "ok", toolName = "lookup"))
        val stored = encodePayload(named)

        assertEquals(
            """{"format":1,"messages":[{"type":"tool_result","toolCallId":"c1","text":"ok","isError":false,"toolName":"lookup"}]}""",
            stored,
        )
        assertEquals(named, decodePayload("c1", stored))
    }

    @Test
    fun `parts of a tool result are stored in format 2, which a version without them refuses`() {
        val part = UnknownContentPart("file", buildJsonObject { put("id", "0f") })
        val withParts = listOf<Message>(Message.User("u"), Message.ToolOutput("c1", "ok", toolName = "chart").withParts(listOf(part)))
        val stored = encodePayload(withParts)

        assertEquals(
            """{"format":2,"messages":[{"type":"user","text":"u","parts":[]},{"type":"tool_result","toolCallId":"c1","text":"ok",""" +
                """"isError":false,"toolName":"chart","parts":[{"type":"file","payload":{"id":"0f"}}]}]}""",
            stored,
        )
        assertEquals(withParts, decodePayload("c1", stored))
        assertEquals("1", Json.parseToJsonElement(encodePayload(withParts.take(1))).jsonObject.getValue("format").toString())
    }

    @Test
    fun `payload of an unknown format is refused rather than misread`() = runTest {
        val store = JdbcConversationStore(dataSource, JdbcDialect.Sqlite)
        store.createSchema()
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "INSERT INTO kait_conversations (conversation_id, version, payload) VALUES (?, ?, ?)",
            ).use { statement ->
                statement.setString(1, "future")
                statement.setLong(2, 1)
                statement.setString(3, """{"format":3,"messages":[]}""")
                statement.executeUpdate()
            }
        }

        val failure = assertFailsWith<KaitConfigurationException> { store.load("future") }

        assertTrue(failure.message!!.contains("payload format 3"), failure.message)
    }

    @Test
    fun `schema creation is idempotent and schema-qualified table names work`() = runTest {
        val store = JdbcConversationStore(dataSource, JdbcDialect.Sqlite, tableName = "main.chat_history")
        store.createSchema()
        store.createSchema()

        val version = store.save("c1", listOf(Message.User("hi")), VersionedConversation.NO_VERSION)

        assertEquals(VersionedConversation(listOf(Message.User("hi")), version), store.load("c1"))
        assertTrue(rawPayload("chat_history", "c1").contains("\"hi\""))
    }

    @Test
    fun `table name that is not a plain identifier is rejected`() {
        val failure = assertFailsWith<IllegalArgumentException> {
            JdbcConversationStore(dataSource, JdbcDialect.Sqlite, tableName = "history; DROP TABLE users")
        }

        assertTrue(failure.message!!.contains("plain SQL identifier"), failure.message)
    }

    @Test
    fun `unknown content part round trips through the stored payload`() = runTest {
        val store = JdbcConversationStore(dataSource, JdbcDialect.Sqlite)
        store.createSchema()
        val messages = listOf(
            Message.User(
                "see chart",
                listOf(UnknownContentPart("acme.chart", buildJsonObject { put("title", "sales") })),
            ),
        )

        store.save("c1", messages, VersionedConversation.NO_VERSION)

        assertEquals(messages, store.load("c1")?.messages)
        assertTrue(rawPayload("kait_conversations", "c1").contains("acme.chart"))
    }

    private fun rawPayload(table: String, conversationId: String): String =
        dataSource.connection.use { connection ->
            connection.prepareStatement("SELECT payload FROM $table WHERE conversation_id = ?").use { statement ->
                statement.setString(1, conversationId)
                statement.executeQuery().use { row ->
                    check(row.next()) { "no row for $conversationId" }
                    row.getString(1)
                }
            }
        }
}
