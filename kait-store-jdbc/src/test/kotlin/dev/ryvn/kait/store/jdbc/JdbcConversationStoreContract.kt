@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ConversationStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.VersionedConversation
import dev.ryvn.kait.core.InMemoryConversationStore
import dev.ryvn.kait.store.jdbc.undertest.ALSO_WITH_CODEC
import dev.ryvn.kait.store.jdbc.undertest.JdbcConversationStore
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Tag
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@Tag(ALSO_WITH_CODEC)
abstract class JdbcConversationStoreContract : ConversationStoreContract() {

    protected abstract val dialect: JdbcDialect

    protected abstract val tableName: String

    /** A new data source over the same database on every call, so each store instance has its own connections. */
    protected abstract fun newDataSource(): DataSource

    protected open fun prepareStorage() {}

    override fun createStore(): ConversationStore {
        prepareStorage()
        val store = JdbcConversationStore(newDataSource(), dialect, tableName)
        runBlocking { store.createSchema() }
        return store
    }

    @Test
    fun `createSchema refuses a conversation table that lacks a column this store writes`() = runTest {
        execute("DROP TABLE $tableName")
        execute("CREATE TABLE $tableName (conversation_id TEXT NOT NULL PRIMARY KEY, version BIGINT NOT NULL, payload TEXT NOT NULL)")

        val failure = assertFailsWith<KaitConfigurationException> {
            JdbcConversationStore(newDataSource(), dialect, tableName).createSchema()
        }

        assertEquals("KAIT-E217", failure.code)
        assertTrue(failure.message!!.contains(tableName) && failure.message!!.contains("updated_at"), failure.message)
    }

    @Test
    fun `maxMessages keeps the newest messages the in-memory store would, and the default keeps every one`() = runTest {
        val turn = listOf(
            Message.User("book it"),
            Message.Assistant("", listOf(ToolCall("c1", "book", JsonObject(emptyMap())), ToolCall("c2", "book", JsonObject(emptyMap())))),
            Message.ToolOutput("c1", "booked", toolName = "book"),
            Message.ToolOutput("c2", "booked", toolName = "book"),
            Message.Assistant("Booked."),
        )
        val history = List(40) { turn }.flatten()
        for (limit in listOf(1, 2, 3, 4, 5, 7, 199, 200, 201)) {
            val store = JdbcConversationStore(newDataSource(), dialect, tableName, maxMessages = limit)
            val memory = InMemoryConversationStore(maxMessages = limit)
            store.save("c-$limit", history, VersionedConversation.NO_VERSION)
            memory.save("c-$limit", history, VersionedConversation.NO_VERSION)
            assertEquals(memory.load("c-$limit").messages, store.load("c-$limit").messages, "maxMessages = $limit")
        }
        val unbounded = createStore()
        unbounded.save("all", history, VersionedConversation.NO_VERSION)
        assertEquals(history, unbounded.load("all").messages)
        assertFailsWith<IllegalArgumentException> { JdbcConversationStore(newDataSource(), dialect, tableName, maxMessages = 0) }
    }

    private fun execute(sql: String) {
        newDataSource().connection.use { connection -> connection.createStatement().use { it.executeUpdate(sql) } }
    }
}
