@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test

import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StoredRun
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.time.Clock
import java.time.Instant
import javax.sql.DataSource
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.toJavaDuration

/** Runs a scenario again and again, crashing it at another point each time, and restarts it: [atEveryPoint]. */
@ExperimentalKaitApi
public object CrashTest {
    /** How a round of [atEveryPoint] goes wrong at its change. */
    public enum class Kind {
        /** The process stops just before the change is stored; what it did in other systems until then is done. */
        StopBefore,

        /** The process stops right after the change is stored, before it does anything else. */
        StopAfter,

        /** The store refuses the change, as if another process had moved the run on, and the process goes on. */
        Refuse,
    }

    /** Where one round of [atEveryPoint] went wrong; its text names the point. */
    public class Point internal constructor(
        /** What went wrong there. */
        public val kind: Kind,
        /** The change it went wrong at. */
        public val change: StorePoint,
        /** The step the change is of; null for a change of the whole run. */
        public val step: StepKey?,
        /** Which change of the run this is, the first being 1. */
        public val number: Int,
        private val of: Int,
    ) {
        override fun toString(): String {
            val named = "$change${step?.let { " of step '${it.id}'" }.orEmpty()}"
            val happened = when (kind) {
                Kind.StopBefore -> "the process stopped before $named was stored"
                Kind.StopAfter -> "the process stopped after $named was stored"
                Kind.Refuse -> "the store refused $named"
            }
            return "$happened (change $number of $of)"
        }
    }

    /** What the scenario of [atEveryPoint] or [verifyWrites] builds its agent from. */
    public class Process internal constructor(
        /** The store for the agent's `executionStore`; the process stops at this store. */
        public val store: ExecutionStore,
        /** The outside system for the agent's write tools; the old and the new process share it. */
        public val system: CountingSystem,
        /** The clock [store] reads; waiting does not move it. */
        public val clock: Clock,
        keptObjects: MutableList<Any>,
    ) {
        private val kept = KeptInOrder(keptObjects)

        /**
         * An object that outlives a stop, such as the application's database: [create] makes it for the first process, and
         * every later process of the same history gets that one. Call it in the same order each time the application is built.
         */
        public fun <T : Any> kept(create: () -> T): T = kept.next(create)

        /**
         * [source], a database of the application, for this process. In [verifyWrites] the process stops before and after each
         * commit through it, the event `commit`, and also after each call that was answered. A statement in auto-commit mode is a
         * commit, and so is a batch. Give the result to the application in place of [source]; its own code does not change:
         *
         * `app = { BookingDesk(stopping(kept { newDatabase() })) }`
         *
         * Once the process stops, what it had open is rolled back and closed, and each statement, commit and new connection of
         * it throws [ProcessStopped]: the database holds what was committed and nothing else. So call this again for each
         * process, and build on the result what uses it. A commit through the driver's own connection, got with `unwrap`, is
         * not seen.
         *
         * [rows] is a query that returns one key for each write, to count in `system.effects` as [CountingSystem.database]
         * does. Leave it out when a write is no new row, such as a changed status: what callers are told is checked all the same.
         *
         * In [atEveryPoint] a commit is no point to stop at, and a stop of the store ends the connections too.
         */
        public fun stopping(source: DataSource, rows: String? = null): DataSource = system.stopping(source, rows, store as FaultyStore)
    }

    /** One round of [atEveryPoint], after its restart. */
    public class Crash<out R> internal constructor(
        /** Where the round went wrong. */
        public val point: Point,
        /** The outside system: what took effect in both processes together. */
        public val system: CountingSystem,
        /** What the first process returned or threw: [ProcessStopped] whenever it stopped. */
        public val returnedBeforeRestart: Result<R>,
        /** What the restarted process returned or threw. */
        public val returnedAfterRestart: Result<R>,
        /** The run as the restarted process found it; null when none was stored. */
        public val storedBeforeRestart: StoredRun?,
        /** The run as the restarted process left it; null when none was stored. */
        public val storedAfterRestart: StoredRun?,
    ) {
        override fun toString(): String =
            "Crash: $point\n" +
                "  before the restart: ${outcomeText(returnedBeforeRestart)}, stored ${storedText(storedBeforeRestart)}\n" +
                "  after the restart: ${outcomeText(returnedAfterRestart)}, stored ${storedText(storedAfterRestart)}\n" +
                "  effects: ${system.effects}"
    }

    /**
     * Crashes a scenario at every point where its run is stored, restarts it, and hands each round to [check]:
     *
     * ```
     * CrashTest.atEveryPoint(
     *     createStore = { clock -> InMemoryExecutionStore(clock = clock) },
     *     run = { bookingAgent(store, system).start("Book a room", runId = "r1", owner = null) },
     *     restart = {
     *         val agent = bookingAgent(store, system)
     *         if (store.loadRun("r1") == null) agent.start("Book a room", runId = "r1", owner = null) else agent.resume("r1", owner = null)
     *     },
     * ) { crash ->
     *     crash.system.assertNoDuplicateEffects()
     * }
     * ```
     *
     * [run] is first run without a crash, which must succeed, and its changes are noted. Then, for each change and each
     * [Kind], one round runs on a new store and a new [CountingSystem]: [run] until the point, [downtime] on the clock,
     * [restart] on the same storage without faults, then [check]. So the rounds hold, among others: a stop between two
     * calls of one reply, a write that took effect and whose end was not stored, a store that refuses the end of a
     * write or the finish of the run, and the same run id used again after the finish. The events of the run's record
     * ([StorePoint.RunEvent]) are no points of their own, as the run is stored alike before and after one.
     *
     * Both blocks build a new agent every time, from the store and the system they get. Script its model with
     * [FakeModel.byRound] or [FakeModel.byPrompt]: a resumed run asks on from where it was, and [FakeModel.ofSteps]
     * would begin again. Put into [restart] what the application does when it comes back. A write that was left started
     * is refused there as `StepOutcomeUnknown` until the application asked the other system, `system.find(key)`, and
     * recorded what it says.
     *
     * [downtime], 10 minutes by default, must be longer than the lease of a write, the agent's run timeout plus 30
     * seconds by default, or the write is still reported as running; an approval that expires within it has expired.
     * [createStore] returns a store over new, empty storage that reads time from the clock it gets.
     *
     * What [run] and [restart] throw is handed to [check], except an AssertionError, which ends the test. A failure of
     * [check] is thrown as an AssertionError that names the point. A scenario that makes other changes from one round
     * to the next, or none, fails too. The stop is the one [FaultyStore] simulates, with what it cannot show.
     *
     * Returns the points it went through, in order.
     */
    public suspend fun <R> atEveryPoint(
        createStore: suspend (clock: Clock) -> ExecutionStore,
        run: suspend Process.() -> R,
        restart: suspend Process.() -> R,
        downtime: Duration = 10.minutes,
        check: suspend (crash: Crash<R>) -> Unit,
    ): List<Point> {
        require(downtime.isFinite() && !downtime.isNegative()) { "downtime is $downtime. Pass a finite time that is not negative." }
        val whole = newRound(createStore)
        outcomeOf("without a crash") { whole.process().run() }.onFailure {
            throw AssertionError("CrashTest.atEveryPoint: the run fails without any crash. Make it succeed first. It threw $it", it)
        }
        val changes = whole.changes()
        if (changes.isEmpty()) {
            throw AssertionError(
                "CrashTest.atEveryPoint: the run asked its store for no change, so there is no point to crash at. Give the agent " +
                    "the store of the block, executionStore = store, and start a turn with agent.start(...).",
            )
        }
        val points = changes.flatMapIndexed { index, change ->
            Kind.entries.map { Point(it, change.point, change.step, index + 1, changes.size) }
        }
        for (point in points) {
            val round = newRound(createStore)
            if (round.storage.loadRun(changes.first().runId) != null) {
                throw AssertionError(
                    "CrashTest.atEveryPoint: createStore returned a store that already holds run '${changes.first().runId}'. Return a " +
                        "store over new, empty storage each time it is called.",
                )
            }
            val crash = crashAt(point, round, run, restart, downtime)
            try {
                check(crash)
            } catch (e: Throwable) {
                currentCoroutineContext().ensureActive()
                if (e !is Exception && e !is AssertionError) throw e
                throw AssertionError("CrashTest.atEveryPoint, when $point: ${e.message ?: e}\n$crash", e)
            }
        }
        return points
    }

    private suspend fun <R> crashAt(
        point: Point,
        round: Round,
        run: suspend Process.() -> R,
        restart: suspend Process.() -> R,
        downtime: Duration,
    ): Crash<R> {
        round.store.addAtChange(
            point.number,
            when (point.kind) {
                Kind.StopBefore -> FaultyStore.Effect.StopBefore
                Kind.StopAfter -> FaultyStore.Effect.StopAfter
                Kind.Refuse -> FaultyStore.Effect.Refuse
            },
        )
        val ended = outcomeOf("when $point") { round.process().run() }
        val changes = round.changes()
        val reached = changes.getOrNull(point.number - 1)
        if (reached?.point != point.change || reached.step != point.step) {
            throw AssertionError(
                "CrashTest.atEveryPoint: the run does not make the same changes each time. Change ${point.number} was ${point.change} at " +
                    "first and is ${reached?.point ?: "missing"} now. Script the model with FakeModel.byRound or byPrompt, and " +
                    "run the calls of one reply one after another.",
            )
        }
        val returned = if (round.store.stopped) Result.failure(stoppedWith(ended.exceptionOrNull(), point)) else ended
        val runId = changes.first().runId
        val found = round.storage.loadRun(runId)
        round.clock.advance(downtime.toJavaDuration())
        val again = round.store.restart { reopened ->
            outcomeOf("after a restart when $point") { round.process(reopened).restart() }
        }
        return Crash(point, round.system, returned, again, found, round.storage.loadRun(runId))
    }

    /** What a process that stopped ends with, whatever its code made of the stop: nothing it returned is ever read. */
    private fun stoppedWith(thrown: Throwable?, point: Point): ProcessStopped =
        thrown as? ProcessStopped ?: ProcessStopped("CrashTest: $point").apply { if (thrown != null) initCause(thrown) }

    /** What [block] returned or threw; an error that is no [ProcessStopped], such as a failed assertion, ends the test. */
    private suspend fun <R> outcomeOf(round: String, block: suspend () -> R): Result<R> =
        try {
            Result.success(block())
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            Result.failure(e)
        } catch (e: ProcessStopped) {
            Result.failure(e)
        } catch (e: AssertionError) {
            throw AssertionError("CrashTest.atEveryPoint, $round: ${e.message}", e)
        }

    private fun outcomeText(outcome: Result<*>): String =
        outcome.fold({ "returned ${it?.let { value -> value::class.simpleName } ?: "null"}" }, { if (it is ProcessStopped) "stopped" else "threw $it" })

    private fun storedText(run: StoredRun?): String =
        run?.let { stored -> "${stored.run.status} with steps ${stored.steps.map { "${it.step.id} ${it::class.simpleName}" }}" } ?: "nothing"

    /** The storage, clock and outside system of one round, and the store its first process gets. */
    private class Round(val storage: ExecutionStore, val clock: SettableClock) {
        val system = CountingSystem()
        val store = FaultyStore(storage)
        private val kept = mutableListOf<Any>()

        fun process(on: FaultyStore = store): Process = Process(on, system, clock, kept)

        fun changes(): List<StoreChange> = store.changes.filter { it.point != StorePoint.RunEvent }
    }

    private suspend fun newRound(createStore: suspend (Clock) -> ExecutionStore): Round {
        val clock = SettableClock(Instant.parse("2026-01-05T09:00:00Z"))
        return Round(createStore(clock), clock)
    }
}
