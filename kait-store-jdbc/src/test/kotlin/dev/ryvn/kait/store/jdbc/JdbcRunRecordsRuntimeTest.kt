@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.records.RunRecordsRuntimeContract
import dev.ryvn.kait.released.Database
import dev.ryvn.kait.store.jdbc.undertest.ALSO_WITH_CODEC
import dev.ryvn.kait.store.jdbc.undertest.JdbcExecutionStore
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Tag
import org.sqlite.SQLiteDataSource
import java.io.File
import java.nio.file.Files
import javax.sql.DataSource

/** [RunRecordsRuntimeContract] on a JDBC store; a restart opens a new store over the same tables. */
@Tag(ALSO_WITH_CODEC)
abstract class JdbcRunRecordsRuntimeContract : RunRecordsRuntimeContract() {
    protected abstract val dialect: JdbcDialect

    protected abstract val tablePrefix: String

    protected abstract fun newDataSource(): DataSource

    protected open fun prepareStorage() {}

    private fun store() = JdbcExecutionStore(newDataSource(), dialect, tablePrefix)

    override fun runtimeStore(): RunRecords {
        prepareStorage()
        return store().also { runBlocking { it.createSchema() } }
    }

    override fun reopenedStore(): RunRecords = store()

    override suspend fun fillRecord(runId: String, room: Int) = fillRunRecord(newDataSource(), tablePrefix, runId, room)
}

class SqliteRunRecordsRuntimeTest : JdbcRunRecordsRuntimeContract() {
    private val directory: File = Files.createTempDirectory("kait-sqlite-runtime-records").toFile()

    override val dialect: JdbcDialect = JdbcDialect.Sqlite

    override val tablePrefix: String = "kait_"

    override fun newDataSource(): DataSource =
        SQLiteDataSource().apply { url = "jdbc:sqlite:${File(directory, "records.db").path}" }

    override fun prepareStorage() {
        directory.listFiles()?.forEach { it.delete() }
    }

    override fun disposeRuntime() {
        directory.deleteRecursively()
    }
}

class PostgresRunRecordsRuntimeTest : JdbcRunRecordsRuntimeContract() {
    override val dialect: JdbcDialect = JdbcDialect.PostgreSql

    override val tablePrefix: String = PostgresTestDatabase.uniqueName("kait_rt") + "_"

    override fun prepareStorage() {
        PostgresTestDatabase.assumeAvailable("the PostgreSQL runtime run record contract")
        disposeRuntime()
    }

    override fun newDataSource(): DataSource = PostgresTestDatabase.dataSource()

    override fun disposeRuntime() {
        PostgresTestDatabase.dropTables(
            *Database.storeTables.map { tablePrefix + it }.toTypedArray(),
        )
    }
}
