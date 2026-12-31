package dev.ryvn.kait.test

import dev.ryvn.kait.ExperimentalKaitApi
import kotlinx.coroutines.runBlocking
import java.nio.file.Path
import java.util.function.BiPredicate
import kotlin.time.Duration
import kotlin.time.toKotlinDuration

/**
 * Searches for a history in which your service writes twice, or tells a caller something wrong because it was stopped or a
 * commit failed. It goes by what takes effect and what callers are told, and reads no record: the service has a database of
 * its own, or calls other systems, on any framework.
 *
 * ```
 * @Test
 * fun `a guest who cancels is told so wherever the desk stops`() = runTest {
 *     verifyEffects(app = { BookingDesk(stopping(kept { newDatabase() })) }) {
 *         call("cancel") { it.cancel("b1") }
 *         call("look") { it.status("b1") }
 *     }
 * }
 * ```
 *
 * **What you pass.** [app] builds the service. It is called for every history and again after every stop, so make in it all
 * that the service keeps in memory. Two things in it are points where the search can stop the service; one is enough:
 * - its database, as `stopping(kept { newDatabase() })`: before and after each commit. See [HostProcess.stopping];
 * - a call that leaves the database, such as a payment or a mail, in `system.actBlocking(key) { ... }`: before and after
 *   the call. See [CountingSystem.actBlocking], and [CountingSystem.act] for a call that suspends.
 *
 * [scenario] says what callers do, in order; see [EffectScenario].
 *
 * **What it tries.** First the scenario without a fault, which must succeed. Then every history with one fault: the process
 * stops at one of those points, or after a call was answered, and starts again; or it goes on, and the connection breaks at a
 * commit, which the database has carried out or never got, and the service gets the same SQLException for both; or a wrapped
 * call takes effect and its caller gets an IOException in place of the answer. Then histories with two of these. A caller whose
 * call was cut by a stop makes it again, and one that got an exception tries again for up to eight days. A stop is known from
 * the search's own flag: a framework that catches it, wraps it, or makes a text for a model of it changes nothing.
 *
 * **What it checks**, besides your own invariants:
 * - one key takes effect once, unless [keyLifetime] says that the outside system drops a repeat;
 * - a call that is made again after its writes took effect does not write again under another key;
 * - the first answer of a call is the one it gives without a stop, or one that [EffectScenario.sameAnswer] accepts, when stops
 *   are all that went wrong, and a call is not refused to the end because of one;
 * - the same after a connection broke at a commit: a call whose change is stored does not say that it failed, as its service
 *   can read its own row again. A call whose commit did not arrive may say so, and the answers after that are not compared;
 * - a call that is refused to the end, after the answer of a wrapped call was lost, took no effect. A call that answers, in
 *   whatever words, that it could not do it, or does not know, breaks no rule then.
 *
 * **What it says.** What [verifyWrites] says, in the same form: an AssertionError with the broken rules, what to do and the
 * shortest history of each, also as a file in `kait/counterexamples` of the build folder, or, without a counterexample, what was played and what was not. A pass is no evidence about what
 * was not. For a service with an agent of Kait and its store use [verifyWrites]: it reads the record of each write, and plays
 * more faults.
 *
 * [keyLifetime] is how long the real outside system drops a repeated idempotency key. Leave it null when the calls send none,
 * or it drops none. [replay], [budget], [seed] and the environment variable `KAIT_VERIFY_REPLAY` are those of [verifyWrites].
 * Run it in `runTest`, or in `runBlocking` when the service works on threads of its own. From Java, use [VerifyEffects].
 */
@ExperimentalKaitApi
public suspend fun <A> verifyEffects(
    app: suspend HostProcess.() -> A,
    keyLifetime: Duration? = null,
    replay: List<String> = emptyList(),
    budget: Int = 1000,
    seed: Long = 0,
    scenario: EffectScenario<A>.() -> Unit,
) {
    verifyEffectsIn(app, keyLifetime, replay, budget, seed, scenario = scenario)
}

/** [verifyEffects] with [print], [replayVariable] and [keeping] in place of the standard output and the environment, when given. */
@OptIn(ExperimentalKaitApi::class)
internal suspend fun <A> verifyEffectsIn(
    app: suspend HostProcess.() -> A,
    keyLifetime: Duration? = null,
    replay: List<String> = emptyList(),
    budget: Int = 1000,
    seed: Long = 0,
    print: (String) -> Unit = ::println,
    replayVariable: String? = System.getenv(REPLAY_VARIABLE),
    keeping: Keeping = Keeping.here(),
    scenario: EffectScenario<A>.() -> Unit,
) {
    searchHistories(EffectScenario<A>(KotlinTestCode).apply(scenario).plan(app, keyLifetime), null, replay, budget, seed, print, replayVariable, keeping)
}

/** The scenario of [verifyEffects]: what callers do, how the service starts again, and rules of your own. */
@ExperimentalKaitApi
public class EffectScenario<A> internal constructor(code: TestCode) {
    private val parts = ScenarioParts<A>(VERIFY_EFFECTS, code)

    /**
     * One thing a caller asks of the service, such as an HTTP request. Calls are made in order. One that returns has
     * answered its caller, and one that throws has refused. A caller whose call was cut by a stop makes it again, and one that
     * got an exception tries again later, so pass the same business id each time. [name] stands in the report and in a
     * history; it is made of letters, digits, spaces, `-` and `_`, and is used once.
     */
    public fun call(name: String, block: suspend HostProcess.(app: A) -> Any?): Unit = parts.call(name, block)

    /** What the service does when a new process comes up, and on a timer. Leave it out when it does nothing then. */
    public fun recover(block: suspend HostProcess.(app: A) -> Any?): Unit = parts.recover(block)

    /**
     * How the service is built again after a stop, when that is not what the app block does: [block] is called in its place
     * for each process but the first, such as to close a framework's context and open another. What it leaves out has
     * outlived the stop too, such as a static field; the first line of a pass says so.
     */
    public fun restart(block: suspend HostProcess.() -> A): Unit = parts.restart(block)

    /**
     * A rule of your own: [check] runs at the end of every history on the service that runs then, and throws when the rule is
     * broken, as `assertEquals` does. [rule] is the sentence the report prints. It prints the message of what [check] throws
     * too, so put the numbers there: two histories in which that message differs are two ways to break the rule, and each has
     * its own finding, three at most. It may run more than once in a history, so it reads and changes nothing.
     */
    public fun invariant(rule: String, check: suspend HostProcess.(app: A) -> Unit): Unit = parts.invariant(rule, check)

    /**
     * Says when two answers of the call named [call] tell its caller the same. Without it only equal ones do, and a caller who is
     * told "was already cancelled" after a stop, in place of "is cancelled", is a finding. [same] is asked about answers that are
     * not equal: `first` is the one without a stop, `repeat` the one after it, both as text; a value that is no string comes
     * as its `toString()`. After a commit that failed it is asked in the same way.
     *
     * `sameAnswer("cancel") { _, repeat -> repeat == "Booking b1 was already cancelled." }`
     *
     * Accept only what is as true as the first answer: the search finds nothing in an answer that [same] accepts.
     */
    public fun sameAnswer(call: String, same: (first: String, repeat: String) -> Boolean): Unit = parts.sameAnswer(call, same)

    /**
     * Keeps the histories this test finds, and which rules and faults it searched, as text files in the folder [dir], such as
     * `Path.of("src/test/resources/kait/bookings")`. Commit the folder, and give each test one of its own. Every run plays the
     * kept histories first, names each that breaks a rule, and searches once none does. It does what [WriteScenario.keep] does,
     * without the settings of an agent.
     */
    public fun keep(dir: Path): Unit = parts.keep(dir)

    internal fun plan(app: suspend HostProcess.() -> A, keyLifetime: Duration?): WritePlan<A> = parts.plan(null, app, keyLifetime)
}

/**
 * [verifyEffects] for a test in Java:
 *
 * ```
 * VerifyEffects.of(process -> new BookingDesk(process.stopping(process.kept(() -> newDatabase()))))
 *     .call("cancel", desk -> desk.cancel("b1"))
 *     .call("look", desk -> desk.status("b1"))
 *     .run();
 * ```
 *
 * Each method but [run] adds to the test and returns this object. [run] searches on the thread that calls it, and what the
 * report tells you to put into the test is written in Java.
 */
@ExperimentalKaitApi
public class VerifyEffects<A> private constructor(private val app: App<A>) {
    /** Builds the service, from what the process gives it. */
    public fun interface App<A> {
        /** Returns a new service on [process]. */
        @Throws(Exception::class)
        public fun build(process: HostProcess): A
    }

    /** What a caller asks of the service. */
    public fun interface Call<A> {
        /** Returns what the caller is told; null when [service] has no answer. */
        @Throws(Exception::class)
        public fun make(service: A): Any?
    }

    /** A rule of the test. */
    public fun interface Check<A> {
        /** Throws when the rule is broken; `process.getSystem().getEffects()` has the keys that took effect. */
        @Throws(Exception::class)
        public fun check(process: HostProcess, service: A)
    }

    private val scenario = EffectScenario<A>(JavaTestCode)
    private var keyLifetime: Duration? = null
    private var replay: List<String> = emptyList()
    private var budget = 1000

    /** See [EffectScenario.call]. */
    public fun call(name: String, call: Call<A>): VerifyEffects<A> = apply { scenario.call(name) { call.make(it) } }

    /** See [EffectScenario.recover]. */
    public fun recover(call: Call<A>): VerifyEffects<A> = apply { scenario.recover { call.make(it) } }

    /** See [EffectScenario.restart]. */
    public fun restart(app: App<A>): VerifyEffects<A> = apply { scenario.restart { app.build(this) } }

    /** See [EffectScenario.invariant]. */
    public fun invariant(rule: String, check: Check<A>): VerifyEffects<A> = apply { scenario.invariant(rule) { check.check(this, it) } }

    /** See [EffectScenario.sameAnswer]: `.sameAnswer("cancel", (first, repeat) -> repeat.equals("Booking b1 was already cancelled."))`. */
    public fun sameAnswer(call: String, same: BiPredicate<String, String>): VerifyEffects<A> = apply { scenario.sameAnswer(call, same::test) }

    /** See [EffectScenario.keep]. */
    public fun keep(dir: Path): VerifyEffects<A> = apply { scenario.keep(dir) }

    /** How long the real outside system drops a repeated idempotency key; without it every repeated call counts. */
    public fun keyLifetime(time: java.time.Duration): VerifyEffects<A> = apply { keyLifetime = time.toKotlinDuration() }

    /** Histories from a report, such as `stop-after@commit#1`, to run before the search. The report names each that breaks a rule. */
    public fun replay(vararg histories: String): VerifyEffects<A> = apply { replay = histories.toList() }

    /** How many histories the search may run, 1000 without this; 0 runs only those of [replay] and [keep]. */
    public fun budget(histories: Int): VerifyEffects<A> = apply { budget = histories }

    /** Searches, and throws AssertionError with the report when it finds a counterexample; prints the report otherwise. */
    public fun run(): Unit = runBlocking {
        val plan = scenario.plan({ app.build(this) }, keyLifetime)
        searchHistories(plan, null, replay, budget, seed = 0, ::println, System.getenv(REPLAY_VARIABLE), Keeping.here())
    }

    public companion object {
        /** A test of the service that [app] builds. */
        @JvmStatic
        public fun <A> of(app: App<A>): VerifyEffects<A> = VerifyEffects(app)
    }
}
