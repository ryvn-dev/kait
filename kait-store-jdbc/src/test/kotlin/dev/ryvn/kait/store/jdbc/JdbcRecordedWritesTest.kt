@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.records.RecordedWritesOnAStore
import dev.ryvn.kait.released.Database
import dev.ryvn.kait.store.jdbc.undertest.ALSO_WITH_CODEC
import dev.ryvn.kait.store.jdbc.undertest.JdbcExecutionStore
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.sqlite.SQLiteDataSource
import java.io.File
import java.nio.file.Files
import java.time.Clock

/** [RecordedWritesOnAStore] over SQLite, where each process opens the file again. */
@Tag(ALSO_WITH_CODEC)
class SqliteRecordedWritesTest : RecordedWritesOnAStore() {
    private val directory: File = Files.createTempDirectory("kait-recorded-writes").toFile()
    private var databases = 0

    override fun newStorage(clock: Clock): Storage {
        val file = File(directory, "${databases++}.db")
        val storage = Storage {
            JdbcExecutionStore(SQLiteDataSource().apply { url = "jdbc:sqlite:${file.path}" }, JdbcDialect.Sqlite, clock = clock)
        }
        runBlocking { (storage.process() as JdbcExecutionStore).createSchema() }
        return storage
    }

    @AfterEach
    fun deleteDatabases() {
        directory.deleteRecursively()
    }
}

/** [RecordedWritesOnAStore] over PostgreSQL, where each storage has tables of its own. */
@Tag(ALSO_WITH_CODEC)
class PostgresRecordedWritesTest : RecordedWritesOnAStore() {
    private val prefixes = mutableListOf<String>()

    @BeforeEach
    fun needsPostgres(): Unit = PostgresTestDatabase.assumeAvailable("the PostgreSQL recorded write tests")

    override fun newStorage(clock: Clock): Storage {
        val prefix = PostgresTestDatabase.uniqueName("kait_rw") + "_"
        prefixes += prefix
        val storage = Storage { JdbcExecutionStore(PostgresTestDatabase.dataSource(), JdbcDialect.PostgreSql, tablePrefix = prefix, clock = clock) }
        runBlocking { (storage.process() as JdbcExecutionStore).createSchema() }
        return storage
    }

    @AfterEach
    fun dropTables() {
        prefixes.forEach { prefix -> PostgresTestDatabase.dropTables(*Database.storeTables.map { prefix + it }.toTypedArray()) }
    }
}
