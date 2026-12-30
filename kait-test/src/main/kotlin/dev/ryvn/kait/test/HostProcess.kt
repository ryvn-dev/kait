package dev.ryvn.kait.test

import dev.ryvn.kait.ExperimentalKaitApi
import java.time.Clock
import java.util.concurrent.Callable
import javax.sql.DataSource

/**
 * One process of a service that a search stops and starts again: what [verifyEffects] builds the service from, and with a
 * store besides, [CrashTest.Process], what [verifyWrites] does.
 */
@ExperimentalKaitApi
public open class HostProcess internal constructor(
    /**
     * The outside system, which every process of a history shares. A call that leaves the database goes through
     * [CountingSystem.actBlocking] or [CountingSystem.act].
     */
    public val system: CountingSystem,
    /** The clock of the search, which a store reads too; waiting does not move it. */
    public val clock: Clock,
    keptObjects: MutableList<Any>,
    private val life: ProcessLife,
) {
    private val kept = KeptInOrder(keptObjects)

    /**
     * An object that outlives a stop, such as the application's database: [create] makes it for the first process, and
     * every later process of the same history gets that one. Call it in the same order each time the application is built.
     */
    @JvmSynthetic
    public fun <T : Any> kept(create: () -> T): T = kept.next { life.preparing(create) }

    /** [kept] for a caller in Java, whose [create] may throw a checked exception. */
    public fun <T : Any> kept(create: Callable<T>): T = kept.next { life.preparing(create::call) }

    /**
     * [source], a database of the application, for this process. In [verifyEffects] and [verifyWrites] the process stops
     * before and after each commit through it, the event `commit`, and also after each call that was answered; and the
     * connection breaks at each commit while the process goes on. A statement in auto-commit mode is a commit, and so is a
     * batch. A definition that every connection begins with, such as `CREATE EXTENSION IF NOT EXISTS vector`, is none after the first
     * time. Give the result to the application in place of [source]; its own code does not change:
     *
     * `app = { BookingDesk(stopping(kept { newDatabase() })) }`
     *
     * Once the process stops, what it had open is rolled back and closed, and each statement, commit and new connection of
     * it throws an SQLException, as after a lost connection, with [ProcessStopped] as its cause: the database holds what was
     * committed and nothing else, and a pool or a transaction manager cleans up as it does then. So call this again for each
     * process, and build on the result what uses it. A commit through the driver's own connection, got with `unwrap`, is
     * not seen.
     *
     * A connection that breaks at a commit throws an SQLException with the state 08006, the same whether the database carried
     * the commit out or never got it, as the driver of PostgreSQL does. That connection is of no use after it, also for a
     * rollback, and a new one works.
     *
     * In [CrashTest.atEveryPoint] a commit is no point to stop at, and a stop of the store ends the connections too.
     */
    public fun stopping(source: DataSource): DataSource = system.stopping(source, null, null, life)

    /**
     * The same, and each new key that the query [rows] returns counts as a write in `system.effects`, as
     * [CountingSystem.database] does it. Leave [rows] out when a write is no new row, such as a changed status: what callers
     * are told is checked all the same.
     */
    public fun stopping(source: DataSource, rows: String?): DataSource = system.stopping(source, rows, null, life)

    /**
     * The same for a service with more than one database: the report puts [name] beside each commit of this one, as in
     * `commit#2 in payments (INSERT INTO refunds)`. What a commit did, by verb and table, is there without it.
     */
    public fun stopping(source: DataSource, rows: String?, name: String): DataSource {
        require(name.isNotBlank()) { "stopping got a blank name. Pass what the database is called, such as \"payments\", or leave the name out." }
        return system.stopping(source, rows, name, life)
    }
}

/**
 * Whether the process that a test plays still runs. It says so whatever the code of the process makes of the exception:
 * once it stopped, each use of what belongs to it throws [ProcessStopped], with what [saying] makes of the place.
 */
@OptIn(ExperimentalKaitApi::class)
internal class ProcessLife(private val saying: (where: String) -> String) {
    private val lock = Any()
    private val endings = mutableListOf<() -> Unit>()

    @Volatile
    private var stop: String? = null

    /** Told of each use after the stop, before it throws. */
    @Volatile
    var usedAfterStop: () -> Unit = {}

    val stopped: Boolean get() = stop != null

    /** True while the test makes what outlives a stop. What is committed then is how the history begins, and no point to stop at. */
    @Volatile
    var prepares = false
        private set

    fun <T> preparing(create: () -> T): T {
        prepares = true
        try {
            return create()
        } finally {
            prepares = false
        }
    }

    /** Stops the process here; [where] is the first half of the sentence it throws. */
    fun stopNow(where: String): Nothing {
        end(where)
        throw ProcessStopped(saying(where))
    }

    /** Stops the process without a word to the code that calls this. */
    fun end(where: String) {
        val due = synchronized(lock) {
            stop = where
            endings.toList().also { endings.clear() }
        }
        due.forEach { it() }
    }

    /** Runs [action] when the process stops, at once when it has. */
    fun whenStopped(action: () -> Unit) {
        val later = synchronized(lock) { (stop == null).also { if (it) endings += action } }
        if (!later) action()
    }

    fun checkAlive() {
        val where = stop ?: return
        usedAfterStop()
        throw ProcessStopped(saying(where))
    }
}
