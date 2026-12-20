@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.postgresql.ds.PGSimpleDataSource
import org.sqlite.SQLiteDataSource
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Two JVMs share one database; each child runs [TwoProcessChild] with the classpath of this test. */
@Timeout(value = 300, unit = TimeUnit.SECONDS)
abstract class TwoProcessTest {

    protected abstract val dialect: JdbcDialect

    protected open fun prepareStorage() {}

    private val directory: File = Files.createTempDirectory("kait-two-process").toFile()
    private val sqliteFile = File(directory, "shared.db").path
    private val prefix = PostgresTestDatabase.uniqueName("kait_p") + "_"
    private val tables by lazy { TwoProcessTables(twoProcessSource(dialect, sqliteFile), prefix) }

    @BeforeEach
    fun createTables() {
        prepareStorage()
        runBlocking { newStore().createSchema() }
        tables.create()
    }

    @AfterEach
    fun dropTables() {
        if (dialect == JdbcDialect.PostgreSql && PostgresTestDatabase.databaseUrl != null) {
            tables.drop()
            PostgresTestDatabase.dropTables(*listOf("runs", "steps", "approvals", "schema").map { prefix + it }.toTypedArray())
        }
        directory.deleteRecursively()
    }

    @Test
    fun `two processes racing on one durable step per run run its effect once and the loser gets a conflict or the recorded result`() {
        runBlocking {
            val store = newStore()
            repeat(RUNS) { store.saveRun("${TwoProcessMode.Durable.name}-$it", RunStatus.Running, JsonObject(emptyMap()), RunSnapshot.NO_VERSION) }
        }

        race(TwoProcessMode.Durable).forEach { (runId, effects, outcomes) ->
            assertEquals(listOf("durable"), effects, "effects of $runId")
            assertOnlyConflictsBesideOneSuccess(runId, outcomes)
        }
    }

    @Test
    fun `two processes creating the same run at once run its durable step once and the loser gets a conflict or the recorded result`() {
        race(TwoProcessMode.Create).forEach { (runId, effects, outcomes) ->
            assertEquals(listOf("durable"), effects, "effects of $runId")
            assertOnlyConflictsBesideOneSuccess(runId, outcomes)
        }
    }

    @Test
    fun `current behaviour - two processes calling a write tool in a store-backed run scope both run it with one key`() {
        race(TwoProcessMode.Tool).forEach { (runId, effects, outcomes) ->
            assertEquals(2, effects.size, "effects of $runId")
            assertEquals(1, effects.distinct().size, "keys of $runId: $effects")
            assertEquals(listOf("ok", "ok"), outcomes, "outcomes of $runId")
        }
    }

    @Test
    fun `a process killed inside a durable step leaves it started and a resuming process gets a conflict without running it again`() {
        val runId = killAfterEffect(TwoProcessMode.HangDurable)
        val step = runBlocking { newStore().loadRun(runId) }!!.stepRecord(StepKey("book", 1))
        assertIs<StepRecord.Started>(step)

        val resumed = assertFailsWith<ExecutionConflictException> {
            runBlocking { bookOnce(resumingAgent(), newStore(), runId, toolCall = false) { tables.effect(runId, "resumer", "durable") } }
        }

        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, resumed.reason)
        assertEquals(listOf("durable"), tables.effects(runId))
    }

    @Test
    fun `current behaviour - a process killed after a plain write tool call leaves no record and a resuming process runs the tool again`() {
        val runId = killAfterEffect(TwoProcessMode.HangTool)

        runBlocking { bookOnce(resumingAgent(), newStore(), runId, toolCall = true) {} }

        val effects = tables.effects(runId)
        assertEquals(2, effects.size, "effects: $effects")
        assertEquals(1, effects.distinct().size, "keys: $effects")
    }

    private data class RunResult(val runId: String, val effects: List<String>, val outcomes: List<String>)

    private fun race(mode: TwoProcessMode): List<RunResult> {
        val children = listOf("p1", "p2").map { child(it, RUNS, mode) }
        children.forEach { (process, log) -> awaitExit(process, log) }
        return (0 until RUNS).map { index ->
            val runId = "${mode.name}-$index"
            RunResult(runId, tables.effects(runId), tables.outcomes(runId).sorted())
        }
    }

    private fun killAfterEffect(mode: TwoProcessMode): String {
        val runId = "${mode.name}-0"
        val (process, log) = child("p1", 1, mode)
        try {
            tables.await("the effect of $runId in the child (log: ${log.path})") { tables.effects(runId).isNotEmpty() || !process.isAlive }
            assertTrue(process.isAlive, "the child exited before it was killed: ${log.readText().takeLast(LOG_TAIL)}")
            process.destroyForcibly()
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "the killed child did not exit within 30 s")
        } finally {
            process.destroyForcibly()
        }
        assertEquals(1, tables.effects(runId).size)
        return runId
    }

    private fun assertOnlyConflictsBesideOneSuccess(runId: String, outcomes: List<String>) {
        assertEquals(2, outcomes.size, "outcomes of $runId: $outcomes")
        assertTrue("ok" in outcomes, "no process finished $runId: $outcomes")
        assertTrue(outcomes.all { it == "ok" || it == "KAIT-E126" }, "outcomes of $runId: $outcomes")
    }

    private fun child(proc: String, runs: Int, mode: TwoProcessMode): Pair<Process, File> {
        val log = File(directory, "$proc-${mode.name}.log")
        val java = File(System.getProperty("java.home"), "bin/java").path
        val process = ProcessBuilder(
            java, "-cp", childClasspath(), TwoProcessChild::class.java.name,
            dialect.name, sqliteFile, prefix, proc, runs.toString(), mode.name,
        ).redirectErrorStream(true).redirectOutput(log).start()
        return process to log
    }

    private fun awaitExit(process: Process, log: File) {
        try {
            assertTrue(process.waitFor(240, TimeUnit.SECONDS), "a child did not finish within 240 s: ${log.readText().takeLast(LOG_TAIL)}")
            assertEquals(0, process.exitValue(), "a child failed: ${log.readText().takeLast(LOG_TAIL)}")
        } finally {
            process.destroyForcibly()
        }
    }

    private fun resumingAgent() = bookingAgent { room, key -> tables.effect(room, "resumer", key) }

    private fun newStore(): JdbcExecutionStore = JdbcExecutionStore(twoProcessSource(dialect, sqliteFile), dialect, prefix)

    private fun childClasspath(): String {
        val entries = LinkedHashSet<String>()
        System.getProperty("java.class.path").split(File.pathSeparator).filter { it.isNotBlank() }.forEach { entries += it }
        listOf(
            TwoProcessChild::class.java, JdbcExecutionStore::class.java, ExecutionStore::class.java, FakeModel::class.java,
            Unit::class.java, Dispatchers::class.java, Json::class.java, KSerializer::class.java,
            PGSimpleDataSource::class.java, SQLiteDataSource::class.java, InMemoryExecutionStore::class.java,
        ).forEach { entries += File(it.protectionDomain.codeSource.location.toURI()).path }
        return entries.joinToString(File.pathSeparator)
    }

    private companion object {
        const val RUNS = 20
        const val LOG_TAIL = 2_000
    }
}

class SqliteTwoProcessTest : TwoProcessTest() {
    override val dialect: JdbcDialect = JdbcDialect.Sqlite
}

class PostgresTwoProcessTest : TwoProcessTest() {
    override val dialect: JdbcDialect = JdbcDialect.PostgreSql

    override fun prepareStorage() {
        PostgresTestDatabase.assumeAvailable("the two-process test on PostgreSQL")
    }
}
