@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import org.sqlite.SQLiteDataSource
import java.io.File
import java.nio.file.Files
import javax.sql.DataSource

class SqliteToolCallTimeoutTest : JdbcToolCallTimeoutTest() {
    private val directory: File = Files.createTempDirectory("kait-sqlite-tool-timeout").toFile()

    override val dialect: JdbcDialect = JdbcDialect.Sqlite

    override val tablePrefix: String = "kait_"

    override fun newDataSource(): DataSource =
        SQLiteDataSource().apply { url = "jdbc:sqlite:${File(directory, "execution.db").path}" }

    override fun disposeStorage() {
        directory.deleteRecursively()
    }
}
