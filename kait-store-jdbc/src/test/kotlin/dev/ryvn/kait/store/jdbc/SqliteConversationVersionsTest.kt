@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import org.sqlite.SQLiteDataSource
import java.io.File
import java.nio.file.Files
import javax.sql.DataSource

class SqliteConversationVersionsTest : JdbcConversationVersionsTest() {
    private val directory: File = Files.createTempDirectory("kait-sqlite-versions").toFile()

    override val dialect: JdbcDialect = JdbcDialect.Sqlite

    override val tableName: String = "main.kait_conversations"

    override fun newDataSource(): DataSource =
        SQLiteDataSource().apply { url = "jdbc:sqlite:${File(directory, "versions.db").path}" }

    override fun disposeStorage() {
        directory.deleteRecursively()
    }
}
