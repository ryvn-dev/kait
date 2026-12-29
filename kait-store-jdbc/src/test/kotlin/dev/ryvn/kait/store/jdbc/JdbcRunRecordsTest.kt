@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StoreConnectionException
import dev.ryvn.kait.records.RunRecordsContract
import dev.ryvn.kait.released.Database
import dev.ryvn.kait.store.jdbc.undertest.ALSO_WITH_CODEC
import dev.ryvn.kait.store.jdbc.undertest.JdbcExecutionStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.sqlite.SQLiteDataSource
import java.io.File
import java.nio.file.Files
import java.sql.SQLException
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Fills the record of [runId] in the tables under [tablePrefix] with events until [room] more fit. */
internal fun fillRunRecord(source: DataSource, tablePrefix: String, runId: String, room: Int) {
    val end = MAX_RUN_EVENTS - room
    source.connection.use { connection ->
        connection.createStatement().use { statement ->
            val next = statement.executeQuery("SELECT next_seq FROM ${tablePrefix}run_record_heads WHERE run_id = '$runId'")
                .use { rows -> check(rows.next()) { "Run '$runId' has no record to fill." }; rows.getLong(1) }
            statement.execute(
                """
                INSERT INTO ${tablePrefix}run_record_events (run_id, seq, event_id, at_ms, payload)
                WITH RECURSIVE filler(seq) AS (SELECT $next UNION ALL SELECT seq + 1 FROM filler WHERE seq < ${end - 1})
                SELECT '$runId', seq, 'filler-' || seq, 0, '{"kind":"error.raised","code":"KAIT-E104"}' FROM filler
                """.trimIndent(),
            )
            statement.execute("UPDATE ${tablePrefix}run_record_heads SET next_seq = $end WHERE run_id = '$runId'")
        }
    }
}

/** [RunRecordsContract] on a JDBC store, plus what only the SQL tables show: migration and statements cut mid-change. */
@Tag(ALSO_WITH_CODEC)
abstract class JdbcRunRecordsContract : RunRecordsContract() {
    protected abstract val dialect: JdbcDialect

    protected abstract val tablePrefix: String

    protected abstract fun newDataSource(): DataSource

    protected open fun prepareStorage() {}

    private fun store(source: DataSource = newDataSource()) = JdbcExecutionStore(source, dialect, tablePrefix)

    override fun recordStore(): RunRecords {
        prepareStorage()
        return store().also { runBlocking { it.createSchema() } }
    }

    override fun secondStore(): RunRecords = store()

    override fun expireLease(runId: String) = execute("UPDATE ${tablePrefix}run_leases SET until_ms = 0 WHERE run_id = '$runId'")

    override fun leaseNonce(runId: String): String? =
        query("SELECT nonce FROM ${tablePrefix}run_leases WHERE run_id = '$runId'").singleOrNull()

    override suspend fun fillRecord(runId: String, room: Int) = fillRunRecord(newDataSource(), tablePrefix, runId, room)

    private val state = JsonObject(emptyMap())

    @Test
    fun `oldAndMissing - migrateSchema gives version 5 runs a record with their prefix missing and invents no event`() = runBlocking {
        val current = recordStore() as JdbcExecutionStore
        var v = current.saveRun("done", RunStatus.Running, state, RunSnapshot.NO_VERSION)
        current.saveRun("done", RunStatus.Finished, state, v)
        v = current.saveRun("open", RunStatus.Running, state, RunSnapshot.NO_VERSION)
        v = current.startStep("open", StepKey("charge", 1), state, v)
        takenBack(tablePrefix, 5).forEach(::execute)
        val refused = assertFailsWith<KaitConfigurationException> { store().createSchema() }
        assertTrue(refused.message!!.contains("records schema version 5") && refused.message!!.contains("migrateSchema"), refused.message)

        store().migrateSchema()
        store().migrateSchema()
        val migrated = store().also { it.createSchema() }
        assertEquals(listOf("7"), query("SELECT version FROM ${tablePrefix}schema WHERE name = 'execution'"))
        assertEquals(listOf("0"), query("SELECT count(*) FROM ${tablePrefix}run_record_events"))
        val done = migrated.runRecord("done")
        assertEquals(JsonPrimitive("legacyPrefixMissing"), done["coverage"])
        assertEquals(JsonPrimitive(-1L), done["through"])
        assertEquals(emptyList(), events(done))
        assertEquals(Triple("finished", "done", emptyList<String>()), summary(done))
        assertEquals(Triple("incomplete", "inspect", emptyList<String>()), summary(migrated.runRecord("open")))
        assertEquals(2, query("SELECT record_id FROM ${tablePrefix}run_record_heads").toSet().size)

        val completed = migrated.completeStep("open", StepKey("charge", 1), state, v)
        assertEquals(listOf("step.completed"), kinds(migrated.runRecord("open")))
        assertEquals(completed, events(migrated.runRecord("open")).single()["version"]!!.let { (it as JsonPrimitive).content.toLong() })
        assertEquals(ExecutionConflictReason.RunNotFound, conflict { migrated.runRecord("never") }.reason)
    }

    @Test
    fun `an event added to a record of format 1 makes it format 2, and lowers no number a later version wrote`() = runBlocking {
        val store = recordStore()
        val heads = "${tablePrefix}run_record_heads"
        fun numbers() = query("SELECT format FROM $heads") + query("SELECT move_table FROM $heads")
        var v = store.saveRun("run-1", RunStatus.Running, state, RunSnapshot.NO_VERSION)
        execute("UPDATE $heads SET format = 1, move_table = 1")
        v = store.saveRun("run-1", RunStatus.Running, state, v)
        assertEquals(listOf("2", "2"), numbers())
        assertEquals(listOf("run.created", "run.checkpoint"), kinds(store.runRecord("run-1")))

        execute("UPDATE $heads SET format = 3, move_table = 3")
        store.saveRun("run-1", RunStatus.Running, state, v)
        assertEquals(listOf("3", "3"), numbers())
        execute("UPDATE $heads SET format = 2, move_table = 2")
    }

    @Test
    fun `a record in a later format or table is refused naming it, and its events and their numbers stay as stored`() = runBlocking {
        val store = recordStore()
        val v = store.saveRun("later", RunStatus.Running, state, RunSnapshot.NO_VERSION)
        store.startStep("later", StepKey("charge", 1), state, v)
        val readable = withoutTimeOfRead(store.runRecord("later"))
        val heads = "${tablePrefix}run_record_heads"
        fun rows() = query("SELECT seq || ' ' || event_id || ' ' || at_ms || ' ' || payload FROM ${tablePrefix}run_record_events ORDER BY seq") +
            query("SELECT next_seq || ' ' || record_id || ' ' || format || ' ' || move_table FROM $heads")

        for ((change, named) in listOf("format = 3, move_table = 2" to "format 3", "format = 2, move_table = 3" to "table 3")) {
            execute("UPDATE $heads SET $change")
            val stored = rows()
            assertEquals(3, stored.size)
            for (reader in listOf(store, secondStore())) {
                assertTrue(named in unreadable { reader.runRecord("later") }.message!!, named)
                assertEquals(stored, rows())
            }
        }
        execute("UPDATE $heads SET format = 2, move_table = 2")
        assertEquals(readable, withoutTimeOfRead(store.runRecord("later")))
    }

    @Test
    fun `migrateSchema refuses a run record table it did not write and changes nothing`() = runBlocking {
        recordStore()
        takenBack(tablePrefix, 5).filterNot { "run_record_heads" in it }.forEach(::execute)
        val refused = assertFailsWith<KaitConfigurationException> { store().migrateSchema() }
        assertEquals("KAIT-E217", refused.code)
        assertTrue(refused.message!!.contains("${tablePrefix}run_record_heads already exists"), refused.message)
        assertEquals(listOf("execution 5", "files 1"), query("SELECT name || ' ' || version FROM ${tablePrefix}schema ORDER BY name"))
    }

    @Test
    fun `commitCuts - a change cut between its event and the head, or between them and the commit, leaves neither`() = runBlocking {
        recordStore()
        val cuts = listOf(
            "INSERT INTO ${tablePrefix}run_record_events",
            "UPDATE ${tablePrefix}run_record_heads SET next_seq = ?, sealed = ?",
            WatchedDataSource.COMMIT,
        )
        cuts.forEachIndexed { index, cut ->
            val runId = "cut-$index"
            val plain = store()
            var v = plain.saveRun(runId, RunStatus.Running, state, RunSnapshot.NO_VERSION)
            v = plain.startStep(runId, StepKey("charge", 1), state, v)
            val watched = WatchedDataSource(newDataSource())
            var armed = true
            watched.before = { _, sql -> if (armed && sql.startsWith(cut)) { armed = false; throw SQLException("cut at $cut") } }
            val cutStore = store(watched.dataSource)
            assertFailsWith<StoreConnectionException> { cutStore.completeStep(runId, StepKey("charge", 1), state, v) }
            armed = true
            assertFailsWith<StoreConnectionException> {
                cutStore.appendRunEvent(runId, UUID.randomUUID().toString(), runEvent("model.started", buildJsonObject { put("call", UUID.randomUUID().toString()); put("step", 0) }))
            }
            armed = true
            assertFailsWith<StoreConnectionException> { cutStore.saveRun(runId, RunStatus.Finished, state, v) }

            val stored = plain.loadRun(runId)!!
            assertEquals(v, stored.run.version, "cut at $cut")
            assertEquals(listOf(StepKey("charge", 1)), stored.outcomeUnknown.map { it.step })
            val record = plain.runRecord(runId)
            assertEquals(listOf("run.created", "step.started"), kinds(record), "cut at $cut")
            assertEquals(Triple("incomplete", "reconcile", listOf("o1")), summary(record))
            assertEquals(listOf("2"), query("SELECT next_seq FROM ${tablePrefix}run_record_heads WHERE run_id = '$runId'"))
            assertEquals(listOf("2"), query("SELECT count(*) FROM ${tablePrefix}run_record_events WHERE run_id = '$runId'"))
            assertEquals(listOf("1"), query("SELECT count(*) FROM ${tablePrefix}run_record_aliases WHERE run_id = '$runId'"))
        }
    }

    @Test
    fun `a configuration is stored once for all runs, in the write of the event that names it`() = runBlocking {
        val store = recordStore()
        val configs = "${tablePrefix}run_configs"
        val document = configuration("a")
        for (runId in listOf("one", "two", "three")) {
            store.saveRun(runId, RunStatus.Running, state, RunSnapshot.NO_VERSION)
            store.use(runId, document)
        }
        val again = UUID.randomUUID().toString()
        repeat(2) { store.use("three", document, again) }
        assertEquals(listOf(configOf(document)), query("SELECT config_id FROM $configs"))
        assertEquals(document, Json.parseToJsonElement(query("SELECT payload FROM $configs").single()!!))
        val (created, named) = events(store.runRecord("one")).map { it["atMs"]!!.text().toLong() }
        assertTrue(query("SELECT created_ms FROM $configs").single()!!.toLong() in created..named)

        // A refused event keeps no document.
        assertEquals(ExecutionConflictReason.RunNotFound, conflict { store.use("no such run", configuration("b")) }.reason)
        unreadable { store.use("three", configuration("c"), again) }
        store.saveRun("three", RunStatus.Finished, state, 1)
        assertEquals(ExecutionConflictReason.RunFinished, conflict { store.use("three", configuration("d")) }.reason)
        assertEquals(listOf("1"), query("SELECT count(*) FROM $configs"))
    }

    @Test
    fun `a write cut before its commit keeps neither the configuration nor its event`() = runBlocking {
        recordStore()
        for (cut in listOf("INSERT INTO ${tablePrefix}run_configs", "INSERT INTO ${tablePrefix}run_record_events", WatchedDataSource.COMMIT)) {
            store().saveRun(cut, RunStatus.Running, state, RunSnapshot.NO_VERSION)
            val watched = WatchedDataSource(newDataSource())
            var armed = true
            watched.before = { _, sql -> if (armed && sql.startsWith(cut)) { armed = false; throw SQLException("cut at $cut") } }
            assertFailsWith<StoreConnectionException> { store(watched.dataSource).use(cut, configuration("a")) }
            assertEquals(listOf("run.created"), kinds(store().runRecord(cut)), cut)
            assertEquals(listOf("0"), query("SELECT count(*) FROM ${tablePrefix}run_configs"), cut)
        }
    }

    @Test
    fun `workers that name one configuration at the same time all record it`() = runBlocking {
        recordStore()
        val runs = (0 until 16).map { "run-$it" }
        runs.forEach { store().saveRun(it, RunStatus.Running, state, RunSnapshot.NO_VERSION) }
        val names = listOf("a", "b")
        coroutineScope {
            runs.forEachIndexed { index, runId ->
                launch(Dispatchers.IO) { store().use(runId, configuration(names[index % 2])) }
            }
        }
        assertEquals(listOf("2"), query("SELECT count(*) FROM ${tablePrefix}run_configs"))
        runs.forEachIndexed { index, runId ->
            assertEquals(listOf<JsonObject?>(configuration(names[index % 2])), store().runConfigurations(runId))
        }
    }

    @Test
    fun `a configuration whose stored document is missing or is another one is refused`() = runBlocking {
        val store = recordStore()
        store.saveRun("trip", RunStatus.Running, state, RunSnapshot.NO_VERSION)
        store.use("trip", configuration("a"))
        for (change in listOf("UPDATE ${tablePrefix}run_configs SET payload = '{}'", "UPDATE ${tablePrefix}run_configs SET payload = 'x'", "DELETE FROM ${tablePrefix}run_configs")) {
            execute(change)
            val refused = unreadable { store.runConfigurations("trip") }
            assertTrue(configOf(configuration("a")) in refused.message!!, refused.message)
            assertEquals(listOf("run.created", "config.used"), kinds(store.runRecord("trip")), "the record itself is readable")
        }
    }

    @Test
    fun `a run created again under the id of one deleted with SQL starts a new record`() = runBlocking {
        val store = recordStore()
        store.saveRun("again", RunStatus.Running, state, RunSnapshot.NO_VERSION)
        val first = store.runRecord("again")["recordId"]
        execute("DELETE FROM ${tablePrefix}runs WHERE run_id = 'again'")
        execute("DELETE FROM ${tablePrefix}run_leases WHERE run_id = 'again'")
        assertEquals(ExecutionConflictReason.RunNotFound, conflict { store.runRecord("again") }.reason)
        store.saveRun("again", RunStatus.Running, state, RunSnapshot.NO_VERSION)
        val second = store.runRecord("again")
        assertTrue(first != second["recordId"])
        assertEquals(listOf("run.created"), kinds(second))
    }

    @Test
    fun `a record whose stored event this version cannot read is refused naming it, and nothing is renumbered`() = runBlocking {
        val store = recordStore()
        val v = store.saveRun("broken", RunStatus.Running, state, RunSnapshot.NO_VERSION)
        store.startStep("broken", StepKey("charge", 1), state, v)
        execute("UPDATE ${tablePrefix}run_record_events SET payload = '{\"kind\":\"step.moved\"}' WHERE run_id = 'broken' AND seq = 1")
        val refused = assertFailsWith<KaitConfigurationException> { store.runRecord("broken") }
        assertEquals("KAIT-E228", refused.code)
        assertTrue(refused.message!!.contains("event 1 "), refused.message)
        execute("DELETE FROM ${tablePrefix}run_record_events WHERE run_id = 'broken' AND seq = 0")
        assertTrue(assertFailsWith<KaitConfigurationException> { store.runRecord("broken") }.message!!.contains("event 0 "))
        assertEquals(listOf("2"), query("SELECT next_seq FROM ${tablePrefix}run_record_heads WHERE run_id = 'broken'"))
    }

    @Test
    fun `a record that lost its last events is refused`() = runBlocking {
        val store = recordStore()
        val v = store.saveRun("cut", RunStatus.Running, state, RunSnapshot.NO_VERSION)
        store.startStep("cut", StepKey("charge", 1), state, v)
        assertEquals(2, kinds(store.runRecord("cut")).size)
        execute("DELETE FROM ${tablePrefix}run_record_events WHERE run_id = 'cut' AND seq = 1")
        val one = assertFailsWith<KaitConfigurationException> { store.runRecord("cut") }
        assertEquals("KAIT-E228", one.code)
        assertTrue(one.message!!.contains("next event would be 2, but its last stored one is event 0"), one.message)
        execute("DELETE FROM ${tablePrefix}run_record_events WHERE run_id = 'cut'")
        val none = assertFailsWith<KaitConfigurationException> { store.runRecord("cut") }
        assertTrue(none.message!!.contains("its last stored one is missing"), none.message)
    }

    protected fun execute(sql: String) {
        newDataSource().connection.use { connection -> connection.createStatement().use { it.executeUpdate(sql) } }
    }

    protected fun query(sql: String): List<String?> =
        newDataSource().connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(sql).use { row -> buildList { while (row.next()) add(row.getString(1)) } }
            }
        }
}

class SqliteRunRecordsTest : JdbcRunRecordsContract() {
    private val directory: File = Files.createTempDirectory("kait-sqlite-records").toFile()

    override val dialect: JdbcDialect = JdbcDialect.Sqlite

    override val tablePrefix: String = "kait_"

    override fun newDataSource(): DataSource =
        SQLiteDataSource().apply { url = "jdbc:sqlite:${File(directory, "records.db").path}" }

    override fun prepareStorage() {
        directory.listFiles()?.forEach { it.delete() }
    }

    override fun dispose() {
        directory.deleteRecursively()
    }
}

class PostgresRunRecordsTest : JdbcRunRecordsContract() {
    override val dialect: JdbcDialect = JdbcDialect.PostgreSql

    override val tablePrefix: String = PostgresTestDatabase.uniqueName("kait_r") + "_"

    override fun prepareStorage() {
        PostgresTestDatabase.assumeAvailable("the PostgreSQL run record contract")
        dispose()
    }

    override fun newDataSource(): DataSource = PostgresTestDatabase.dataSource()

    override fun dispose() {
        PostgresTestDatabase.dropTables(
            *Database.storeTables.map { tablePrefix + it }.toTypedArray(),
        )
    }
}
