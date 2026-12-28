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
import dev.ryvn.kait.released.Database
import dev.ryvn.kait.runScope
import dev.ryvn.kait.store.jdbc.undertest.ALSO_WITH_CODEC
import dev.ryvn.kait.store.jdbc.undertest.CODEC_PROPERTY
import dev.ryvn.kait.store.jdbc.undertest.JdbcExecutionStore
import dev.ryvn.kait.store.jdbc.undertest.codecUnderTest
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.postgresql.ds.PGSimpleDataSource
import org.sqlite.SQLiteDataSource
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

/** Two JVMs share one database; each child runs [TwoProcessChild] with the classpath of this test. */
@Timeout(value = 300, unit = TimeUnit.SECONDS)
@Tag(ALSO_WITH_CODEC)
abstract class TwoProcessTest {

    protected abstract val dialect: JdbcDialect

    protected open fun prepareStorage() {}

    private val directory: File = Files.createTempDirectory("kait-two-process").toFile()
    protected val sqliteFile: String = File(directory, "shared.db").path
    private val prefix = PostgresTestDatabase.uniqueName("kait_p") + "_"
    internal val tables by lazy { TwoProcessTables.of(dialect, sqliteFile, prefix) }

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
            PostgresTestDatabase.dropTables(*Database.storeTables.map { prefix + it }.toTypedArray())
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
    fun `two processes calling a NewWrite write tool in a store-backed run scope are both refused before it runs`() {
        race(TwoProcessMode.Tool).forEach { (runId, effects, outcomes) ->
            assertEquals(emptyList<String>(), effects, "effects of $runId")
            assertEquals(listOf("KAIT-E218", "KAIT-E218"), outcomes, "outcomes of $runId")
        }
    }

    @Test
    fun `a process killed inside a durable step leaves it started and a resuming process gets a conflict without running it again`() {
        val runId = killAfterEffect(TwoProcessMode.HangDurable)
        val step = runBlocking { newStore().loadRun(runId) }!!.stepRecord(StepKey("book", 1))
        assertIs<StepRecord.Started>(step)

        val resumed = assertFailsWith<ExecutionConflictException> {
            runBlocking { bookOnce(resumingAgent(), newStore(), runId, toolName = null) { tables.effect(runId, "resumer", "durable") } }
        }

        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, resumed.reason)
        assertEquals(listOf("durable"), tables.effects(runId))
    }

    @Test
    fun `a process killed in the approved write of a plan leaves a plan that another process ends without that write again`() = runBlocking<Unit> {
        val runId = killAfterEffect(TwoProcessMode.HangPlan)
        assertEquals(PlanThatWrites.writes.take(1), tables.effects(runId))
        // It worked half an hour ago by its own clock, so the lease of its write is over; the leases of its runs are ended here.
        val url = if (dialect == JdbcDialect.Sqlite) "jdbc:sqlite:$sqliteFile" else PostgresTestDatabase.databaseUrl!!
        Database(dialect, url, prefix).endLeases()
        val store = newStore()

        PlanThatWrites(store, tables.shop(runId, "resumer"), runId).approveAndFinish()

        assertEquals(PlanThatWrites.writes, tables.effects(runId))
        assertEquals(RunStatus.Finished, store.loadRun(runId)!!.run.status)
    }

    @Test
    fun `current behaviour - a process killed after a plain keyed write tool call leaves no record and a resuming process runs the tool again`() {
        val runId = killAfterEffect(TwoProcessMode.HangKeyedTool)

        runBlocking { bookOnce(resumingAgent(), newStore(), runId, toolName = "book_keyed") {} }

        val effects = tables.effects(runId)
        assertEquals(2, effects.size, "effects: $effects")
        assertEquals(listOf("booking:$runId"), effects.distinct(), "keys: $effects")
    }

    @Test
    fun `two processes leasing the same run at once run its step once, the other finds the lease held or the result recorded`() {
        race(TwoProcessMode.LeasedRace).forEach { (runId, effects, outcomes, children) ->
            assertEquals(listOf("durable"), effects, "effects of $runId; outcomes: $outcomes; $children")
            assertEquals(2, outcomes.size, "outcomes of $runId: $outcomes; $children")
            assertTrue("ok" in outcomes, "no process finished $runId: $outcomes; $children")
            assertTrue(outcomes.all { it == "ok" || it == "KAIT-E126 StepRunning" }, "outcomes of $runId: $outcomes; $children")
            val leases = outcomes.count { it == "ok" }.toLong()
            assertEquals(leases.toString(), tables.leaseNumber(runId), "lease numbers of $runId after $outcomes")
        }
    }

    @Test
    fun `a leased process killed at each cut is followed by one that runs an absent step once and never a started one`() {
        // Per cut: effects before the resumer, the resumer's outcome, effects after it.
        val expected = mapOf(
            TwoProcessMode.CutAfterAcquire to Triple(0, "ok", 1),
            TwoProcessMode.CutAfterStart to Triple(0, "KAIT-E126 StepOutcomeUnknown", 0),
            TwoProcessMode.CutAfterEffect to Triple(1, "KAIT-E126 StepOutcomeUnknown", 1),
            TwoProcessMode.CutAfterOutcome to Triple(1, "ok", 1),
        )
        val killed = expected.keys.associateWith { killAtMark(it) }
        expected.forEach { (mode, expectation) ->
            val (before, outcome, after) = expectation
            val runId = killed.getValue(mode)
            assertEquals(before, tables.effects(runId).count { it == "durable" }, "effects of $runId before the resumer")
            assertEquals(outcome, resumeUnderLease(runId), "resumer of $runId")
            assertEquals(after, tables.effects(runId).count { it == "durable" }, "effects of $runId after the resumer")
            assertEquals("2", tables.leaseNumber(runId), "lease number of $runId")
        }
    }

    /** Runs the durable step of [runId] in a new lease once the killed process's lease ended; its outcome label. */
    private fun resumeUnderLease(runId: String): String = runBlocking {
        val store = newStore().also { it.leaseTiming = twoProcessLeaseTiming }
        val agent = resumingAgent()
        val deadline = System.nanoTime() + 60_000_000_000L
        var outcome: String? = null
        while (outcome == null) {
            outcome = try {
                store.withRunLease(runId) {
                    agent.runScope(store, runId) { durableStep<String>("book", 1, boundTo = "book") { tables.effect(runId, "resumer", "durable"); "ok" } }
                }
            } catch (e: ExecutionConflictException) {
                if (e.reason == ExecutionConflictReason.StepRunning && e.step == null && System.nanoTime() < deadline) {
                    kotlinx.coroutines.delay(200)
                    null
                } else {
                    "${e.code} ${e.reason}"
                }
            }
        }
        outcome
    }

    internal fun killAtMark(mode: TwoProcessMode): String {
        val runId = "${mode.name}-0"
        val (process, log) = child("p1", 1, mode)
        try {
            tables.await("mark ${mode.cut} of $runId in the child (log: ${log.path})") {
                "mark:${mode.cut}" in tables.effects(runId) || !process.isAlive
            }
            assertStillRunning(process, log, runId)
            process.destroyForcibly()
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "the killed child did not exit within 30 s")
        } finally {
            process.destroyForcibly()
        }
        return runId
    }

    private data class RunResult(val runId: String, val effects: List<String>, val outcomes: List<String>, val children: String)

    private fun race(mode: TwoProcessMode): List<RunResult> {
        val children = listOf("p1", "p2").map { child(it, RUNS, mode) }
        children.forEach { (process, log) -> awaitExit(process, log) }
        val exits = children.joinToString("\n") { (process, log) -> exited(process, log) }
        assertTrue(children.all { (process, _) -> process.exitValue() == 0 }, "a child failed; $exits")
        return (0 until RUNS).map { index ->
            val runId = "${mode.name}-$index"
            RunResult(runId, tables.effects(runId), tables.outcomes(runId).sorted(), exits)
        }
    }

    private fun killAfterEffect(mode: TwoProcessMode): String {
        val runId = "${mode.name}-0"
        val (process, log) = child("p1", 1, mode)
        try {
            tables.await("the effect of $runId in the child (log: ${log.path})") { tables.effects(runId).isNotEmpty() || !process.isAlive }
            assertStillRunning(process, log, runId)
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
            java, "-D$CODEC_PROPERTY=${codecUnderTest != null}", "-cp", childClasspath(), TwoProcessChild::class.java.name,
            dialect.name, sqliteFile, prefix, proc, runs.toString(), mode.name,
        ).redirectErrorStream(true).redirectOutput(log).start()
        return process to log
    }

    private fun assertStillRunning(process: Process, log: File, runId: String) {
        if (!process.isAlive) fail("the child exited before it was killed; outcomes: ${tables.outcomes(runId)}; ${exited(process, log)}")
    }

    /** The exit code of a child that ended and everything it wrote to stdout and stderr. */
    private fun exited(process: Process, log: File): String = "exit code ${process.exitValue()}, output of ${log.name}:\n${log.readText()}"

    private fun awaitExit(process: Process, log: File) {
        try {
            assertTrue(process.waitFor(240, TimeUnit.SECONDS), "a child did not finish within 240 s; its output: ${log.readText()}")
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
    }
}

class SqliteTwoProcessTest : TwoProcessTest() {
    override val dialect: JdbcDialect = JdbcDialect.Sqlite

    @Test
    fun `a lock held past the busy timeout delays a process taking a lease and the test's own reads, and fails neither`() {
        twoProcessSource(dialect, sqliteFile).connection.use { other ->
            other.createStatement().use { it.execute("BEGIN EXCLUSIVE") }
            val release = thread { Thread.sleep(LOCK_HELD_MILLIS); other.createStatement().use { it.execute("ROLLBACK") } }
            try {
                assertEquals("1", tables.leaseNumber(killAtMark(TwoProcessMode.CutAfterAcquire)))
            } finally {
                release.join()
            }
        }
    }

    private companion object {
        /** Longer than the driver's default busy timeout of 3 s. */
        const val LOCK_HELD_MILLIS = 4_000L
    }
}

class PostgresTwoProcessTest : TwoProcessTest() {
    override val dialect: JdbcDialect = JdbcDialect.PostgreSql

    override fun prepareStorage() {
        PostgresTestDatabase.assumeAvailable("the two-process test on PostgreSQL")
    }
}
