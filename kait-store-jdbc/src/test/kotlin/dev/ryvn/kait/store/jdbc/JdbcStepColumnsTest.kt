@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.records.StepColumnsContract
import dev.ryvn.kait.released.Database
import dev.ryvn.kait.store.jdbc.undertest.ALSO_WITH_CODEC
import dev.ryvn.kait.store.jdbc.undertest.JdbcExecutionStore
import dev.ryvn.kait.store.jdbc.undertest.plainText
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.sqlite.SQLiteDataSource
import java.io.File
import java.nio.file.Files
import javax.sql.DataSource
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/**
 * [StepColumnsContract] on a JDBC store, plus what only the tables show: which versions may use them, and how
 * migrateSchema fills the columns of the steps stored before, once from version 6 and again after the last process of
 * that version ended.
 */
@Tag(ALSO_WITH_CODEC)
abstract class JdbcStepColumnsTest : StepColumnsContract() {
    protected abstract val dialect: JdbcDialect

    protected abstract val tablePrefix: String

    protected abstract fun newDataSource(): DataSource

    protected open fun prepareStorage() {}

    private fun store(source: DataSource = newDataSource()) = JdbcExecutionStore(source, dialect, tablePrefix)

    override fun columnStore(): ExecutionStore {
        prepareStorage()
        return store().also { runBlocking { it.createSchema() } }
    }

    override fun stepColumns(runId: String): Map<String, List<String?>> =
        rows("SELECT step_id, tool, idempotency_key, outcome FROM ${tablePrefix}steps WHERE run_id = '$runId'").associate { it[0]!! to it.drop(1) }

    override fun stepOutputs(runId: String): Map<String, String?> {
        val stored = rows("SELECT step_id, payload, output FROM ${tablePrefix}steps WHERE run_id = '$runId' AND step_version = 1")
        return stored.associate { (step, payload, column) ->
            val output = column?.let { plainText(it, "steps", "output", runId, step!!, "1") }
            if (output != null) {
                assertFalse(output in plainText(payload!!, "steps", "payload", runId, step!!, "1"), "the payload holds the text its column has")
            }
            step!! to output
        }
    }

    @Test
    fun `migrateSchema fills the columns of every step stored before, page after page`() = runBlocking {
        val before = storedSteps(columnStore(), 250)
        takenBack(tablePrefix, 6).forEach(::execute)
        val refused = assertFailsWith<KaitConfigurationException> { store().createSchema() }
        assertContains(refused.message!!, "records schema version 6")
        assertContains(refused.message!!, "migrateSchema")

        store().migrateSchema()

        store().createSchema()
        assertEquals(listOf(listOf("execution", "7"), listOf("execution_reads", "7"), listOf("files", "1")), markers())
        assertEquals(before, stepColumns("many"))
        assertEquals(listOf(listOf("1", "1")), rows("SELECT format, move_table FROM ${tablePrefix}run_record_heads"))
        store().migrateSchema()
        assertEquals(before, stepColumns("many"))
    }

    @Test
    fun `a second migrateSchema fills what a process of version 6 left empty after the first, and changes nothing else`() = runBlocking {
        val before = storedSteps(columnStore(), 10)
        execute("UPDATE ${tablePrefix}steps SET tool = NULL, idempotency_key = NULL, outcome = NULL WHERE step_version = 1 AND step_id < '5'")
        execute("UPDATE ${tablePrefix}steps SET outcome = NULL WHERE step_id = '9'")
        execute("UPDATE ${tablePrefix}steps SET tool = 'kept as it is' WHERE step_id = '6'")

        store().migrateSchema()

        assertEquals(before + ("6" to listOf("kept as it is", "pay:6", before.getValue("6")[2])), stepColumns("many"))
    }

    @Test
    fun `the end a new process records fills the columns a process of version 6 left empty at the start`() = runBlocking {
        val store = columnStore()
        var v = store.saveRun("mixed", RunStatus.Running, JsonPrimitive("state"), RunSnapshot.NO_VERSION)
        v = store.startStep("mixed", StepKey("pay", 1), intent("pay:1"), v)
        execute("UPDATE ${tablePrefix}steps SET tool = NULL, idempotency_key = NULL")

        store.completeStep("mixed", StepKey("pay", 1), JsonPrimitive("paid"), v)

        assertEquals(mapOf("pay" to listOf("pay", "pay:1", "completed")), stepColumns("mixed"))
    }

    @Test
    fun `migrateSchema refuses a step it cannot read, or a table it did not make, and changes nothing`() = runBlocking {
        storedSteps(columnStore(), 3)
        takenBack(tablePrefix, 6).forEach(::execute)
        execute("UPDATE ${tablePrefix}steps SET payload = '{\"format\":9}' WHERE step_id = '1'")
        val unread = assertFailsWith<KaitConfigurationException> { store().migrateSchema() }
        assertContains(unread.message!!, "payload format 9")
        execute("UPDATE ${tablePrefix}steps SET payload = '{\"format\":1,\"intent\":{},\"result\":1,\"error\":1}' WHERE step_id = '1'")

        for (table in listOf("run_configs", "limit_totals")) {
            execute("CREATE TABLE $tablePrefix$table (mine TEXT)")
            val refused = assertFailsWith<KaitConfigurationException> { store().migrateSchema() }
            assertEquals("KAIT-E217", refused.code)
            assertContains(refused.message!!, "$tablePrefix$table already exists")
            assertEquals(listOf(listOf("execution", "6"), listOf("files", "1")), markers())
            execute("DROP TABLE $tablePrefix$table")
        }

        store().migrateSchema()
        store().createSchema()
    }

    @Test
    fun `tables a later version made are used when it says this one may, and only then`() = runBlocking {
        columnStore()
        execute("ALTER TABLE ${tablePrefix}runs ADD COLUMN later TEXT")
        execute("UPDATE ${tablePrefix}schema SET version = 9 WHERE name = 'execution'")

        store().createSchema()
        store().migrateSchema()
        storedSteps(store(), 2)
        assertEquals(listOf(listOf("execution", "9"), listOf("execution_reads", "7"), listOf("files", "1")), markers())

        execute("UPDATE ${tablePrefix}schema SET version = 8 WHERE name = 'execution_reads'")
        for (call in listOf<suspend () -> Unit>({ store().createSchema() }, { store().migrateSchema() })) {
            val refused = assertFailsWith<KaitConfigurationException> { call() }
            assertEquals("KAIT-E217", refused.code)
            assertContains(refused.message!!, "schema version 9")
            assertContains(refused.message!!, "version 8 or later")
        }

        execute("DELETE FROM ${tablePrefix}schema WHERE name = 'execution_reads'")
        assertEquals("KAIT-E217", assertFailsWith<KaitConfigurationException> { store().createSchema() }.code)
        execute("UPDATE ${tablePrefix}schema SET version = 7 WHERE name = 'execution'")
        assertEquals("KAIT-E217", assertFailsWith<KaitConfigurationException> { store().createSchema() }.code)
        assertEquals(listOf(listOf("execution", "7"), listOf("files", "1")), markers())
    }

    @Test
    fun `a key too long for an index, and one no database keeps as text, are stored before version 7 and moved to it`() = runBlocking {
        val long = List(400) { java.util.UUID.randomUUID() }.joinToString("-")
        val store = columnStore()
        var v = store.saveRun("keys", RunStatus.Running, JsonPrimitive("state"), RunSnapshot.NO_VERSION)
        for (key in listOf(long, "a\u0000b", "short")) v = store.startStep("keys", StepKey(key.take(5).filter(Char::isLetterOrDigit), 1), intent(key), v)
        val before = stepColumns("keys")
        assertEquals(setOf(long, null, "short"), before.values.map { it[1] }.toSet())
        takenBack(tablePrefix, 6).forEach(::execute)

        store().migrateSchema()

        store().createSchema()
        assertEquals(before, stepColumns("keys"))
    }

    @Test
    fun `the runs of a key are read from the index of keys, and those of a key longer than it holds from every step`() = runBlocking {
        storedSteps(columnStore(), 5)
        fun plan(vararg filters: Pair<String, Any?>): String = newDataSource().connection.use { connection ->
            val given = filters.toMap()
            val (query, values) = store().listRunsQuery(10, given["after"] as String?, given["status"] as RunStatus?, given["key"] as String?)
            if (dialect == JdbcDialect.PostgreSql) connection.createStatement().use { it.execute("SET enable_seqscan = off") }
            connection.prepareStatement(if (dialect == JdbcDialect.Sqlite) "EXPLAIN QUERY PLAN $query" else "EXPLAIN $query").use { statement ->
                values.forEachIndexed { at, value -> statement.setObject(at + 1, value) }
                statement.executeQuery().use { row ->
                    buildList { while (row.next()) add(row.getString(row.metaData.columnCount)) }.joinToString("\n")
                }
            }
        }
        val index = "${tablePrefix}steps_by_key"
        val everyFilter = arrayOf("key" to "pay:1", "after" to "a", "status" to RunStatus.Running)
        val pig = "\uD83D\uDC37"

        for (key in listOf("pay:1", "k".repeat(512), pig.repeat(512))) assertContains(plan("key" to key), index)
        assertContains(plan(*everyFilter), index)
        for (asked in listOf(arrayOf("key" to "k".repeat(513)), arrayOf("key" to pig.repeat(513)), arrayOf("after" to "a"), emptyArray())) assertFalse(index in plan(*asked))
        assertEquals(listOf("many"), store().listRuns(10, "a", RunStatus.Running, "pay:1").map { it.runId })
    }

    @Test
    fun `a run whose step a process of version 6 wrote is found by its key once migrateSchema ran again`() = runBlocking {
        val store = columnStore()
        for (run in listOf("old", "new")) {
            store.startStep(run, StepKey("pay", 1), intent("pay:1"), store.saveRun(run, RunStatus.Running, JsonPrimitive("state"), RunSnapshot.NO_VERSION))
        }
        execute("UPDATE ${tablePrefix}steps SET tool = NULL, idempotency_key = NULL WHERE run_id = 'old'")
        assertEquals(listOf("new"), store.listRuns(limit = 10, idempotencyKey = "pay:1").map { it.runId })

        store().migrateSchema()

        assertEquals(listOf("new", "old"), store.listRuns(limit = 10, idempotencyKey = "pay:1").map { it.runId })
    }

    @Test
    fun `a total of a limit is never negative`() = runBlocking {
        columnStore()
        execute("INSERT INTO ${tablePrefix}limit_totals (limit_key, used, held) VALUES ('day', 0, 0)")
        for (column in listOf("used", "held")) {
            assertFailsWith<java.sql.SQLException> { execute("UPDATE ${tablePrefix}limit_totals SET $column = $column - 1") }
        }
    }

    /** Stores a run with [count] steps of each kind and state, and returns the columns kept for them. */
    private suspend fun storedSteps(store: ExecutionStore, count: Int): Map<String, List<String?>> {
        var v = store.saveRun("many", RunStatus.Running, JsonPrimitive("state"), RunSnapshot.NO_VERSION)
        for (number in 0 until count) {
            val step = StepKey("$number", 1)
            v = when (number % 5) {
                4 -> store.completeStep("many", step, JsonPrimitive("read"), v)
                3 -> store.completeStep("many", step, JsonPrimitive("reserved"), store.startStep("many", step, JsonPrimitive("bound"), v))
                else -> store.startStep("many", step, intent("pay:$number"), v)
            }
            if (number % 5 == 1) v = store.completeStep("many", step, end("completed"), v)
            if (number % 5 == 2) v = store.failStep("many", step, end("rejected"), v)
        }
        return stepColumns("many").also { assertEquals(count, it.size) }
    }

    private fun intent(key: String) = buildJsonObject { put("v", 1); put("tool", "pay"); put("idempotencyKey", key) }

    private fun end(outcome: String) = buildJsonObject { put("v", 1); put("outcome", outcome); put("text", "said") }

    private fun markers() = rows("SELECT name, version FROM ${tablePrefix}schema ORDER BY name")

    protected fun execute(sql: String) {
        newDataSource().connection.use { connection -> connection.createStatement().use { it.executeUpdate(sql) } }
    }

    protected fun rows(sql: String): List<List<String?>> = newDataSource().connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery(sql).use { row -> buildList { while (row.next()) add((1..row.metaData.columnCount).map(row::getString)) } }
        }
    }
}

class SqliteStepColumnsTest : JdbcStepColumnsTest() {
    private val directory: File = Files.createTempDirectory("kait-sqlite-columns").toFile()

    override val dialect = JdbcDialect.Sqlite

    override val tablePrefix = "kait_"

    override fun newDataSource(): DataSource = SQLiteDataSource().apply { url = "jdbc:sqlite:${File(directory, "store.db").path}" }

    override fun disposeColumns() {
        directory.deleteRecursively()
    }
}

class PostgresStepColumnsTest : JdbcStepColumnsTest() {
    override val dialect = JdbcDialect.PostgreSql

    override val tablePrefix = PostgresTestDatabase.uniqueName("kait_sc") + "_"

    override fun newDataSource(): DataSource = PostgresTestDatabase.dataSource()

    override fun prepareStorage() = PostgresTestDatabase.assumeAvailable("the PostgreSQL step columns")

    override fun disposeColumns() = PostgresTestDatabase.dropTables(*Database.storeTables.map { tablePrefix + it }.toTypedArray())
}
