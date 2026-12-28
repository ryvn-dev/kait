@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.store.jdbc.undertest.JdbcExecutionStore
import org.sqlite.SQLiteDataSource
import java.io.File
import java.nio.file.Files
import java.time.Clock

class SqliteStoredLimitTest : JdbcStoredLimitTest() {
    private val directory: File = Files.createTempDirectory("kait-sqlite-limits").toFile()

    override fun store(tables: String, clock: Clock?): JdbcExecutionStore =
        JdbcExecutionStore(SQLiteDataSource().apply { url = "jdbc:sqlite:${File(directory, "$tables.db").path}" }, JdbcDialect.Sqlite, clock = clock)

    override fun disposeStorage() {
        directory.deleteRecursively()
    }
}
