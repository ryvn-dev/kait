@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import org.sqlite.SQLiteDataSource
import java.io.File
import java.nio.file.Files
import javax.sql.DataSource

class SqliteConcurrentConversationTurnsTest : ConcurrentConversationTurns() {
    private val directory: File = Files.createTempDirectory("kait-sqlite-turns").toFile()

    override val dialect: JdbcDialect = JdbcDialect.Sqlite

    override val tableName: String = "kait_conversations"

    override fun newDataSource(): DataSource =
        SQLiteDataSource().apply { url = "jdbc:sqlite:${File(directory, "conversations.db").path}" }

    override fun disposeStorage() {
        directory.deleteRecursively()
    }
}
