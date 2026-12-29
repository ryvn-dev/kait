@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.store.jdbc.undertest.JdbcConversationStore
import dev.ryvn.kait.store.jdbc.undertest.JdbcExecutionStore
import org.sqlite.SQLiteDataSource
import java.io.File
import java.nio.file.Files
import javax.sql.DataSource

class SqliteChildAgentTakeoverTest : JdbcChildAgentTakeoverTest() {
    private val directory: File = Files.createTempDirectory("kait-sqlite-takeover").toFile()

    private fun newDataSource(): DataSource = SQLiteDataSource().apply { url = "jdbc:sqlite:${File(directory, "execution.db").path}" }

    override fun process(): JdbcExecutionStore = JdbcExecutionStore(newDataSource(), JdbcDialect.Sqlite)

    override fun conversations(): JdbcConversationStore = JdbcConversationStore(newDataSource(), JdbcDialect.Sqlite)

    override fun disposeStorage() {
        directory.deleteRecursively()
    }
}
