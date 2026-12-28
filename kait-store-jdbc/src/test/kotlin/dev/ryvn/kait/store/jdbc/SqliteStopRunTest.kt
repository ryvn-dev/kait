@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.store.jdbc.undertest.JdbcExecutionStore
import org.sqlite.SQLiteDataSource
import java.io.File
import java.nio.file.Files

class SqliteStopRunTest : JdbcStopRunTest() {
    private val directory: File = Files.createTempDirectory("kait-sqlite-stops").toFile()

    override fun store(): JdbcExecutionStore =
        JdbcExecutionStore(SQLiteDataSource().apply { url = "jdbc:sqlite:${File(directory, "execution.db").path}" }, JdbcDialect.Sqlite)

    override fun disposeStorage() {
        directory.deleteRecursively()
    }
}
