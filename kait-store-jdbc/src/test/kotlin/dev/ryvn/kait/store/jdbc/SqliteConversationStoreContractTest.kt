@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ConversationStore
import dev.ryvn.kait.ExperimentalKaitApi
import kotlinx.coroutines.runBlocking
import org.sqlite.SQLiteDataSource
import java.io.File
import java.nio.file.Files

class SqliteConversationStoreContractTest : ConversationStoreContract() {
    private val directory: File = Files.createTempDirectory("kait-sqlite-store").toFile()

    override fun createStore(): ConversationStore {
        val dataSource = SQLiteDataSource().apply { url = "jdbc:sqlite:${File(directory, "store.db").path}" }
        val store = JdbcConversationStore(dataSource, JdbcDialect.Sqlite)
        runBlocking { store.createSchema() }
        return store
    }

    override fun disposeStore() {
        directory.deleteRecursively()
    }
}
