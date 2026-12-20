@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ConversationStore
import dev.ryvn.kait.ExperimentalKaitApi
import kotlinx.coroutines.runBlocking
import javax.sql.DataSource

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
}
