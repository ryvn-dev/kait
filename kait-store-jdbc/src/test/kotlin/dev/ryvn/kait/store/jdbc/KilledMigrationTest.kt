@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.released.Database
import dev.ryvn.kait.released.Worker
import dev.ryvn.kait.released.WorkerProcess
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.Timeout
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/** A [Worker] process that can be stopped, and killed, after every statement it runs, named by its number from 1. */
internal object KillableMigration {
    @JvmStatic
    fun main(args: Array<String>) = Worker.serve(args) { source, stops -> statements(source) { number, _ -> stops.pass("$number") } }

    /** [source], telling [ran] the number and the SQL of every statement that ran, a commit among them. */
    fun statements(source: DataSource, ran: (Int, String) -> Unit): DataSource {
        val count = AtomicInteger()
        val watched = WatchedDataSource(source)
        watched.after = { _, sql -> if (sql != WatchedDataSource.CLOSE) ran(count.incrementAndGet(), sql) }
        return watched.dataSource
    }
}

/**
 * A process killed with SIGKILL after each statement of `migrateSchema`. The tables are then those of the old version
 * or those of the new one, with every row, and a second run ends with the new ones.
 */
@Timeout(value = 300, unit = TimeUnit.SECONDS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class KilledMigrationTest {

    protected abstract val dialect: JdbcDialect

    protected open fun prepareStorage() {}

    private lateinit var storage: WorkerDatabase
    private lateinit var victims: Iterator<WorkerProcess>

    @BeforeAll
    fun startTheProcesses() {
        prepareStorage()
        storage = WorkerDatabase(dialect)
        victims = storage.victims(Build.Current, KillableMigration::class.java.name)
    }

    @AfterAll
    fun endTheProcesses() {
        if (::storage.isInitialized) storage.close()
    }

    @TestFactory
    fun fromVersion5(): List<DynamicTest> = killedAfterEveryStatement(version = 5)

    @TestFactory
    fun fromVersion4(): List<DynamicTest> = killedAfterEveryStatement(version = 4)

    @TestFactory
    fun fromVersion3(): List<DynamicTest> = killedAfterEveryStatement(version = 3)

    private fun killedAfterEveryStatement(version: Int): List<DynamicTest> {
        store(version)
        val old = tables()
        val ran = mutableListOf<String>()
        migrator { _, sql -> ran += sql }.must("migrateSchema")
        val new = tables()
        assertNotEquals(old, new)

        val committed = ran.indexOf(WatchedDataSource.COMMIT) + 1
        assertEquals(ran.size, committed, "The migration is one transaction: $ran")
        val changes = ran.withIndex().filterNot { it.value.startsWith("SELECT") }.groupBy({ it.value }, { it.index + 1 })
        return changes.flatMap { (sql, numbers) -> setOf(numbers.first(), numbers.last()).map { it to sql } }.map { (number, sql) ->
            DynamicTest.dynamicTest("version $version, killed after $number ${summary(sql)}") {
                store(version)
                assertEquals(old, tables())
                victims.next().use { it.killAt("$number", "migrateSchema", run = "") }
                assertEquals(if (number == committed) new else old, tables())

                val second = migrator()
                second.must("migrateSchema")
                second.must("createSchema")
                assertEquals(new, tables())
            }
        }
    }

    private fun migrator(ran: (Int, String) -> Unit = { _, _ -> }) = Worker(
        storage.database, "migrator", Duration.ZERO, { error("Nothing stops this worker: $it") },
        watch = { source, _ -> KillableMigration.statements(source, ran) },
    )

    /** Stores the runs 0.2.0-alpha.2 wrote, in tables taken back by hand to [version]. */
    private fun store(version: Int) {
        storage.restore(ReleasedRuns.of("0.2.0-alpha.2"))
        val prefix = storage.database.prefix
        val takenBack = buildList {
            if (version <= 5) listOf("heads", "events", "aliases").forEach { add("DROP TABLE ${prefix}run_record_$it") }
            if (version <= 4) {
                add("DROP TABLE ${prefix}run_leases")
                add("ALTER TABLE ${prefix}steps DROP COLUMN start_epoch")
            }
            if (version <= 3) {
                listOf("reference", "expiry").forEach { add("DROP INDEX ${prefix}approvals_by_$it") }
                listOf("reference", "edited_arguments", "tenant", "principal", "expires_at").forEach {
                    add("ALTER TABLE ${prefix}approvals DROP COLUMN $it")
                }
            }
            add("UPDATE ${prefix}schema SET version = $version WHERE name = 'execution'")
        }
        takenBack.forEach { storage.database.update(it) }
    }

    /** The columns, indexes and rows of every table of the store there is, but for the ids a migration makes at random. */
    private fun tables(): Map<String, List<String>> = storage.database.connected { connection ->
        Database.storeTables.map { storage.database.prefix + it }.mapNotNull { table ->
            val columns = connection.metaData.getColumns(null, null, table, null).use { row ->
                buildList { while (row.next()) add(row.getString("COLUMN_NAME") to row.getString("TYPE_NAME")) }
            }
            if (columns.isEmpty()) return@mapNotNull null
            val indexes = connection.metaData.getIndexInfo(null, null, table, false, true).use { row ->
                buildList { while (row.next()) add("index ${row.getString("INDEX_NAME")} ${row.getString("COLUMN_NAME")}") }
            }
            val rows = connection.createStatement().use { statement ->
                statement.executeQuery("SELECT * FROM $table").use { row ->
                    buildList {
                        while (row.next()) {
                            add(columns.map { (name, _) -> name to row.getString(name)?.takeUnless { name in MADE_AT_RANDOM } }.toString())
                        }
                    }
                }
            }
            table to columns.map { "$it" } + indexes.sorted() + rows.sorted()
        }.toMap()
    }

    private fun summary(sql: String): String = sql.replace(storage.database.prefix, "").replace(Regex("\\s+"), " ").take(60)

    private companion object {
        val MADE_AT_RANDOM = setOf("reference", "record_id")
    }
}

class SqliteKilledMigrationTest : KilledMigrationTest() {
    override val dialect = JdbcDialect.Sqlite
}

class PostgresKilledMigrationTest : KilledMigrationTest() {
    override val dialect = JdbcDialect.PostgreSql

    override fun prepareStorage() = PostgresTestDatabase.assumeAvailable("a migration killed after each statement")
}
