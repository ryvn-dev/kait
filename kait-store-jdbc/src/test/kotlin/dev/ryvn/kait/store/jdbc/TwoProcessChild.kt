@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.WriteRepeat
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.runScope
import dev.ryvn.kait.store.jdbc.undertest.JdbcExecutionStore
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.sqlite.SQLiteDataSource
import java.sql.SQLException
import java.time.Clock
import java.time.Duration
import javax.sql.DataSource
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@Serializable
internal data class Booking(val room: String)

/**
 * What each process does per run; the hanging modes record their effect and then block until they are killed. The
 * leased modes run under a short run lease; [cut] names the point a leased hanging mode blocks at, after recording a
 * `mark:<cut>` row.
 */
internal enum class TwoProcessMode(
    val toolName: String?,
    val hangs: Boolean,
    val createsRuns: Boolean,
    val leased: Boolean = false,
    val cut: String? = null,
) {
    Durable(toolName = null, hangs = false, createsRuns = false),
    Create(toolName = null, hangs = false, createsRuns = true),
    Tool(toolName = "book", hangs = false, createsRuns = true),
    HangDurable(toolName = null, hangs = true, createsRuns = true),
    HangKeyedTool(toolName = "book_keyed", hangs = true, createsRuns = true),
    LeasedRace(toolName = null, hangs = false, createsRuns = true, leased = true),
    CutAfterAcquire(toolName = null, hangs = true, createsRuns = true, leased = true, cut = "acquired"),
    CutAfterStart(toolName = null, hangs = true, createsRuns = true, leased = true, cut = "started"),
    CutAfterEffect(toolName = null, hangs = true, createsRuns = true, leased = true, cut = "effect"),
    CutAfterOutcome(toolName = null, hangs = true, createsRuns = true, leased = true, cut = "outcome"),
    HangPlan(toolName = null, hangs = true, createsRuns = true),
}

/** The lease timing of the leased modes: half the default, so a killed process's lease ends soon and a slow disk sync does not end one. */
internal val twoProcessLeaseTiming = LeaseTiming(15_000, 5.seconds, 14_500.milliseconds)

/** The test's own tables next to the store's: one row per effect, per process at the barrier, and per outcome. */
internal class TwoProcessTables private constructor(private val source: DataSource, private val prefix: String) {

    fun create() = execute(
        "CREATE TABLE ${prefix}effects (run_id TEXT NOT NULL, proc TEXT NOT NULL, idempotency_key TEXT NOT NULL)",
        "CREATE TABLE ${prefix}barrier (run_id TEXT NOT NULL, proc TEXT NOT NULL)",
        "CREATE TABLE ${prefix}outcomes (run_id TEXT NOT NULL, proc TEXT NOT NULL, outcome TEXT NOT NULL)",
    )

    fun drop() = execute(*listOf("effects", "barrier", "outcomes").map { "DROP TABLE IF EXISTS $prefix$it" }.toTypedArray())

    fun effect(runId: String, proc: String, key: String) = insert("effects", runId, proc, key)

    fun outcome(runId: String, proc: String, outcome: String) = insert("outcomes", runId, proc, outcome)

    fun effects(runId: String): List<String> = strings("SELECT idempotency_key FROM ${prefix}effects WHERE run_id = ?", runId)

    fun outcomes(runId: String): List<String> = strings("SELECT outcome FROM ${prefix}outcomes WHERE run_id = ?", runId)

    fun leaseNumber(runId: String): String = strings("SELECT epoch FROM ${prefix}run_leases WHERE run_id = ?", runId).single()

    /** Arrives at the barrier of [runId] and returns once both processes did, or fails after a minute. */
    fun barrier(runId: String, proc: String) {
        insert("barrier", runId, proc)
        await("both processes at the barrier of $runId") { strings("SELECT proc FROM ${prefix}barrier WHERE run_id = ?", runId).size >= 2 }
    }

    fun await(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + WAIT_NANOS
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Timed out after 60 s waiting for $what." }
            Thread.sleep(5)
        }
    }

    private fun insert(table: String, vararg values: String) {
        source.connection.use { connection ->
            val marks = values.joinToString { "?" }
            connection.prepareStatement("INSERT INTO $prefix$table VALUES ($marks)").use { statement ->
                values.forEachIndexed { index, value -> statement.setString(index + 1, value) }
                statement.executeUpdate()
            }
        }
    }

    private fun strings(sql: String, runId: String): List<String> =
        source.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                statement.setString(1, runId)
                statement.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
            }
        }

    private fun execute(vararg statements: String) {
        source.connection.use { connection -> connection.createStatement().use { statement -> statements.forEach { statement.execute(it) } } }
    }

    companion object {
        private const val WAIT_NANOS = 60_000_000_000L
        private const val BUSY_TIMEOUT_MILLIS = 60_000

        /** Waits for a SQLite lock as long as [await] does: the store runs a statement that got SQLITE_BUSY again, these tables do not. */
        fun of(dialect: JdbcDialect, sqliteFile: String, prefix: String): TwoProcessTables {
            val source = twoProcessSource(dialect, sqliteFile)
            if (source is SQLiteDataSource) source.setBusyTimeout(BUSY_TIMEOUT_MILLIS)
            return TwoProcessTables(source, prefix)
        }
    }
}

/** The store's database with the driver's defaults, as an application opens it. */
internal fun twoProcessSource(dialect: JdbcDialect, sqliteFile: String): DataSource = when (dialect) {
    JdbcDialect.Sqlite -> SQLiteDataSource().apply { url = "jdbc:sqlite:$sqliteFile" }
    JdbcDialect.PostgreSql -> PostgresTestDatabase.dataSource()
}

/**
 * An agent whose write tools record an effect under the idempotency key Kait passes them: `book` is declared with
 * WriteRepeat.NewWrite, `book_keyed` derives `booking:<room>`.
 */
internal fun bookingAgent(onBook: (room: String, key: String) -> Unit): SimpleAgent = createAgent {
    model = FakeModel(emptyList())
    maxRetries = 0
    tools {
        writeTool<Booking>("book", "Book a room", allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite) { booking: Booking, _: Unit, key: String ->
            onBook(booking.room, key)
            "booked"
        }
        writeTool<Booking>(
            "book_keyed", "Book a room under its own key",
            allow = { _, _ -> ToolDecision.Allow },
            idempotencyKey = { booking, _ -> "booking:${booking.room}" },
        ) { booking: Booking, _: Unit, key: String ->
            onBook(booking.room, key)
            "booked"
        }
    }
}

/** One booking in the run scope of [runId]: a plain call of tool [toolName], or without one an effect inside `durableStep("book", 1, boundTo = "book")`. */
internal suspend fun bookOnce(agent: SimpleAgent, store: ExecutionStore, runId: String, toolName: String?, durableEffect: () -> Unit): String =
    agent.runScope(store, runId) {
        if (toolName != null) {
            tools.call(ToolCall("c0", toolName, buildJsonObject { put("room", runId) }), 0, 0).outcome.name
        } else {
            durableStep<String>("book", 1, boundTo = "book") {
                durableEffect()
                "ok"
            }
        }
    }

/** A shop whose writes are the effects of [runId]; [written] runs once one took effect. */
internal fun TwoProcessTables.shop(runId: String, proc: String, written: () -> Unit = {}): Shop = object : Shop {
    override suspend fun write(key: String): String {
        effect(runId, proc, key)
        written()
        return "done"
    }

    override suspend fun find(key: String): String? = "done".takeIf { key in effects(runId) }
}

internal fun outcomeLabel(failure: Throwable): String =
    (failure as? KaitException)?.code
        ?: generateSequence(failure) { it.cause }.filterIsInstance<SQLException>().firstOrNull()?.let { "${it::class.simpleName} ${it.sqlState}" }
        ?: failure::class.java.name

/** Entry point of a child JVM: dialect, SQLite file (or -), table prefix, process name, number of runs, mode. */
object TwoProcessChild {
    private val startedAt = System.nanoTime()

    /** Writes [what] to the child's log with the milliseconds since it started; a failed assertion prints the log. */
    private fun trace(what: String) = System.err.println("+${(System.nanoTime() - startedAt) / 1_000_000} ms $what")

    @JvmStatic
    fun main(argv: Array<String>) {
        val dialect = JdbcDialect.valueOf(argv[0])
        val prefix = argv[2]
        val proc = argv[3]
        val runs = argv[4].toInt()
        val mode = TwoProcessMode.valueOf(argv[5])
        val tables = TwoProcessTables.of(dialect, argv[1], prefix)
        // The plan's process was killed half an hour ago: the lease of its write is over on the database's time.
        val clock = if (mode == TwoProcessMode.HangPlan) Clock.offset(Clock.systemUTC(), Duration.ofMinutes(-30)) else null
        val store = JdbcExecutionStore(twoProcessSource(dialect, argv[1]), dialect, prefix, clock)
        if (mode.leased) store.leaseTiming = twoProcessLeaseTiming
        val hang = { if (mode.hangs) Thread.sleep(HANG_MILLIS) }
        val agent = bookingAgent { room, key ->
            tables.effect(room, proc, key)
            hang()
        }
        runBlocking {
            repeat(runs) { index ->
                val runId = "${mode.name}-$index"
                if (!mode.hangs) tables.barrier(runId, proc)
                trace("$runId begins")
                val outcome = try {
                    when {
                        mode == TwoProcessMode.HangPlan -> PlanThatWrites(store, tables.shop(runId, proc) { hang() }, runId).approveAndFinish()
                        mode.leased -> leasedOnce(store, agent, tables, runId, proc, mode)
                        else -> bookOnce(agent, store, runId, mode.toolName) {
                            tables.effect(runId, proc, "durable")
                            hang()
                        }
                    }
                    "ok"
                } catch (failure: Exception) {
                    trace("$runId failed: ${failure.stackTraceToString()}")
                    if (mode.leased && failure is ExecutionConflictException) "${failure.code} ${failure.reason}" else outcomeLabel(failure)
                }
                tables.outcome(runId, proc, outcome)
            }
        }
    }

    private suspend fun leasedOnce(store: JdbcExecutionStore, agent: SimpleAgent, tables: TwoProcessTables, runId: String, proc: String, mode: TwoProcessMode) {
        fun cut(at: String) {
            if (mode.cut != at) return
            tables.effect(runId, proc, "mark:$at")
            Thread.sleep(HANG_MILLIS)
        }
        store.withRunLease(runId) {
            trace("$runId lease acquired")
            cut("acquired")
            agent.runScope(store, runId) {
                trace("$runId scope opened")
                durableStep<String>("book", 1, boundTo = "book") {
                    trace("$runId step started")
                    cut("started")
                    tables.effect(runId, proc, "durable")
                    cut("effect")
                    if (mode == TwoProcessMode.LeasedRace) Thread.sleep(RACE_HOLD_MILLIS)
                    "ok"
                }
            }
            cut("outcome")
        }
    }

    private const val HANG_MILLIS = 600_000L

    /** How long a leased race's winner holds the lease after its effect, so the other process finds it live. */
    private const val RACE_HOLD_MILLIS = 300L
}
