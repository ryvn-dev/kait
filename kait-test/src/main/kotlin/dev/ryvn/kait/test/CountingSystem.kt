package dev.ryvn.kait.test

import dev.ryvn.kait.ExperimentalKaitApi
import kotlinx.coroutines.awaitCancellation
import java.io.IOException
import javax.sql.DataSource

/**
 * Stand-in for the outside system a write tool talks to, such as a payment or booking service. Call [act] from the
 * tool's handler with the idempotency key the handler got; the system counts what took effect for each key, so a test
 * can say how often a write really happened:
 *
 * `writeTool<Booking>("book", "Book a room", allow = ..., idempotencyKey = ...) { booking, _, key -> system.act(key, "booked") }`
 *
 * It does not drop a call whose key it has seen, as a real system that honours idempotency keys would: every call that
 * gets through counts, so a write that ran twice shows. The same business write under two different keys is one effect
 * of each key, which [assertNoDuplicateEffects] cannot see: check [effects] as a whole, or the keys with
 * [assertSameWriteKey].
 *
 * A write that is a row in the application's own database takes effect when its transaction commits, and not when it is made:
 * give the application the data source that [database] returns, and do not call [act] for it.
 *
 * [failNext], [hangNext] and [loseNextAnswer] each change one later call, in the order they were asked for. Safe to
 * use from concurrent calls.
 */
@ExperimentalKaitApi
public class CountingSystem {
    private sealed interface Fault {
        val key: String?

        class Fail(override val key: String?, val error: Throwable) : Fault

        class Hang(override val key: String?) : Fault

        class LoseAnswer(override val key: String?, val error: Throwable) : Fault
    }

    private val lock = Any()
    private val called = mutableListOf<String>()
    private val done = mutableListOf<Pair<String, String>>()
    private val faults = mutableListOf<Fault>()
    private val counted = HashMap<String, CountedRows>()

    /** Decides, in place of this object, what a call and a question come to; see [verifyWrites]. */
    @Volatile
    internal var watch: OutsideWatch? = null

    /** The key of every call to [act] so far, in arrival order, whether or not it took effect. */
    public val calls: List<String>
        get() = synchronized(lock) { called.toList() }

    /** The key of every effect so far, in order; a key is listed once for each time its write took effect. */
    public val effects: List<String>
        get() = synchronized(lock) { done.map { it.first } }

    /**
     * Makes one effect under [key] and returns [answer], unless a fault was asked for this call. A blank [key] throws
     * IllegalArgumentException.
     */
    public suspend fun act(key: String, answer: String = "done"): String {
        require(key.isNotBlank()) { "CountingSystem.act got a blank key. Pass the idempotency key the tool's handler received." }
        val watch = watch
        val fault = synchronized(lock) {
            called += key
            faults.firstOrNull { it.key == null || it.key == key }?.also { faults.remove(it) }
                .also { if ((it == null && watch == null) || it is Fault.LoseAnswer) done += key to answer }
        }
        return when (fault) {
            null -> watch?.act(key, answer) ?: answer
            is Fault.Fail -> throw fault.error
            is Fault.Hang -> awaitCancellation()
            is Fault.LoseAnswer -> throw fault.error
        }
    }

    /**
     * What the system says when it is asked about [key]: the answer of the first effect under it, or null when nothing
     * took effect. This is how an application settles a write whose outcome it does not know.
     */
    public fun find(key: String): String? = watch.let { if (it == null) firstAnswer(key) else it.find(key) }

    /**
     * [source], the application's own database, with each committed row counted in [effects]. Give the result to the
     * application in place of [source]. [rows] is a query that returns one key for each write, such as
     * `SELECT order_id FROM refunds`: the key that must not be there twice. A row that is rolled back is no effect.
     *
     * Inside [verifyWrites] a commit that adds such rows is the event `commit`: the process stops before or after it, it fails
     * and stores nothing, or it is carried out and its answer is lost. A step that Kait records in the same transaction
     * (`transactionStep` in kait-store-jdbc) is stored or lost with it. Elsewhere the rows are only counted.
     *
     * Call it in the app block, with the same [rows] each time, and let the application write such rows through nothing else.
     * Rows that were there before the first call are no effects. Each commit runs [rows] first, so keep the test's tables small.
     */
    public fun database(source: DataSource, rows: String): DataSource =
        CountedDatabase(source, countedRows(source, rows), commits, watch?.running, every = false).dataSource()

    /** [source] for [process], which stops before and after each commit, with the committed [rows] counted as [database] does. */
    internal fun stopping(source: DataSource, rows: String?, process: FaultyStore): DataSource {
        watch?.stopsAtEveryCommit()
        return CountedDatabase(source, rows?.let { countedRows(source, it) }, commits, process, every = true).dataSource()
    }

    /** Whether rows of a database are counted here. */
    internal val countsRows: Boolean get() = synchronized(lock) { counted.isNotEmpty() }

    private fun countedRows(source: DataSource, rows: String): CountedRows =
        synchronized(lock) { counted.getOrPut(rows) { CountedRows(rows, source) } }

    private val commits = object : CommitWatch {
        override fun commit(keys: List<String>, carryOut: () -> Unit) {
            watch?.commits?.let { return it.commit(keys, carryOut) }
            carryOut()
            keys.forEach { effect(it, "committed") }
        }

        override fun stopPoint(carryOut: () -> List<String>) {
            watch?.commits?.let { return it.stopPoint(carryOut) }
            carryOut().forEach { effect(it, "committed") }
        }
    }

    internal fun firstAnswer(key: String): String? = synchronized(lock) { done.firstOrNull { it.first == key }?.second }

    /** This system as it was after its first [calls] calls and [effects] effects, without its faults and its [watch]. */
    internal fun asOf(calls: Int, effects: Int): CountingSystem = CountingSystem().also { earlier ->
        synchronized(lock) {
            earlier.called += called.take(calls)
            earlier.done += done.take(effects)
        }
    }

    /** One effect under [key], as [act] makes it when nothing goes wrong. */
    internal fun effect(key: String, answer: String): Unit = synchronized(lock) { done += key to answer }

    /**
     * The next call, or the next one with [key] when given, throws [error] and nothing takes effect. Pass a
     * `ToolException` for a refusal, such as a sold-out room: from a write handler it says that nothing happened, and any
     * other exception leaves the write's outcome unknown to Kait.
     */
    public fun failNext(error: Throwable, key: String? = null): Unit = add(Fault.Fail(key, error))

    /** The next call, or the next one with [key] when given, never answers, and nothing takes effect; it ends when it is cancelled. */
    public fun hangNext(key: String? = null): Unit = add(Fault.Hang(key))

    /**
     * The next call, or the next one with [key] when given, takes effect and then throws [error] instead of answering,
     * as a connection that drops after the request went through does.
     */
    public fun loseNextAnswer(
        error: Throwable = IOException("The connection dropped before the answer came."),
        key: String? = null,
    ): Unit = add(Fault.LoseAnswer(key, error))

    /** Throws AssertionError unless exactly [times] effects were made under [key]; 0 says the write never happened. */
    public fun assertEffects(key: String, times: Int) {
        require(times >= 0) { "assertEffects(\"$key\", $times): the number of effects cannot be negative." }
        val made = effects
        val found = made.count { it == key }
        if (found != times) {
            throw AssertionError(
                "Expected $times ${effectWord(times)} for key \"$key\", but there ${if (found == 1) "was" else "were"} $found. ${listed(made)}",
            )
        }
    }

    /**
     * Throws AssertionError when some key has more than one effect. It passes when nothing took effect at all: say how
     * often a write must happen with [assertEffects].
     */
    public fun assertNoDuplicateEffects() {
        val made = effects
        val twice = made.groupingBy { it }.eachCount().filterValues { it > 1 }
        if (twice.isNotEmpty()) {
            throw AssertionError(
                "Expected at most 1 effect for each key, but " +
                    twice.entries.joinToString { (key, count) -> "\"$key\" has $count" } + ". ${listed(made)}",
            )
        }
    }

    private fun add(fault: Fault) {
        synchronized(lock) { faults += fault }
    }

    private fun effectWord(count: Int): String = if (count == 1) "effect" else "effects"

    private fun listed(made: List<String>): String =
        if (made.isEmpty()) "Nothing took effect; the system was called ${calls.size} times." else "Effects in order: ${made.map { "\"$it\"" }}."
}

/** What a search over whole runs makes of the calls to a [CountingSystem]. */
@OptIn(ExperimentalKaitApi::class)
internal interface OutsideWatch {
    /** Decides what a commit in the application's own database comes to; null when each one goes through. */
    val commits: CommitWatch? get() = null

    /** The process that builds the application now, whose stop ends the connections it opened; null when none stops. */
    val running: FaultyStore? get() = null

    /** Told when the application gets a database at each commit of which its process stops. */
    fun stopsAtEveryCommit() {}

    /** What a call of [CountingSystem.act] comes to: the answer the caller gets, or what it throws. */
    suspend fun act(key: String, answer: String): String

    /** What a question about [key] is answered. */
    fun find(key: String): String?
}
