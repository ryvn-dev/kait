@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ConversationStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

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

    private fun execute(sql: String) {
        newDataSource().connection.use { connection -> connection.createStatement().use { it.executeUpdate(sql) } }
    }
}
