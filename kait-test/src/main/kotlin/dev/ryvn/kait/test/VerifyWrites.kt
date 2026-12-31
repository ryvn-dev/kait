package dev.ryvn.kait.test

import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import java.nio.file.Path
import java.time.Clock
import kotlin.time.Duration

/**
 * Searches for a history that makes your application write twice, drop a write, or report one wrongly. You say how to
 * build the application and what its callers do; the search stops, breaks and delays things by itself:
 *
 * ```
 * @Test
 * fun `no payout is made twice`() = runTest {
 *     verifyWrites(createStore = { clock -> InMemoryExecutionStore(clock = clock) }, app = { Payouts(store, system) }) {
 *         call("request") { it.request("p1", amount = 100) }
 *         call("approve") { it.approve("p1", by = "ann") }
 *         recover { it.recover() }
 *     }
 * }
 * ```
 *
 * **What you pass.** [createStore] returns a store over new, empty storage that reads time from the clock it gets. It is
 * called once for each history: make there too what else survives a stop, or in the app block with `kept { ... }`.
 * [app] builds the application, or only its agent, on `store`, `system` and `clock` of its block. It is called for every
 * history and again after every stop, so make in it all that the application keeps in memory. Its write tools
 * call `system.act(key)` with the idempotency key the handler got, in place of the real system, and it settles an unknown
 * write with `system.find(key)`. Script the model with [FakeModel.byRound] or [FakeModel.byPrompt]. [scenario] names what
 * callers do, in order, and what the application does when it comes up; see [WriteScenario].
 *
 * A service that keeps nothing in a store of Kait has its own search, [verifyEffects]. An application with both an agent and
 * a database of its own is given `stopping(kept { newDatabase() })` as that database here: it stops before and after each
 * commit it makes there too, and loses its connection at each. See [CrashTest.Process.stopping].
 *
 * **What it tries.** First the scenario without a fault, which must succeed. Then every history with one fault: the
 * process stops before or after each stored change and starts again; the store is lost; an outside call loses its answer,
 * never arrives, takes effect after the caller was told it failed, or is never answered; the process stops during an
 * outside call; a question to the outside system fails; a commit in the application's own database
 * ([CountingSystem.database]) fails, or loses its answer, or the process stops before or after it; the same at any commit
 * through [CrashTest.Process.stopping], and the process stops after a call was answered; the clock passes a lease,
 * an approval's expiry or [keyLifetime]; a caller repeats an answered call; a [FakeModel] asks once more for a write whose
 * result it just got, and then goes on with its script. Then histories with two of these. After the last call time passes, up
 * to eight days: `recover` runs and callers who got an exception try again.
 *
 * **What it checks**, besides your own invariants:
 * - one idempotency key takes effect once;
 * - the same business write is not made under two keys: in a history with more effects than the one without a fault, no
 *   tool or durable step takes effect again with the same arguments where the history without a fault does not ask for
 *   it, and no call that is made again after its writes took effect writes again in another run;
 * - a write stored as failed took no effect, and one stored as completed took effect;
 * - a started write ends as completed or failed, or is reported as unknown: the last call or `recover` throws, and not
 *   with a conflict about something else, such as a stale version;
 * - a call does not give the answer it gives when all is done while the end of its write is not stored; an answer given
 *   while a run waits for a person is none, nor is one about another run that the call started and whose writes it made;
 * - a call ends although the outside system never answers;
 * - with [CrashTest.Process.stopping], the first answer of a call is the one it gives without a stop, or one that
 *   [WriteScenario.sameAnswer] accepts, when stops are all that went wrong. A call that is still refused after the eight days
 *   breaks this too. The same holds after a connection broke at such a commit, but for a call whose commit did not arrive:
 *   it may say so, and the answers after that are not compared.
 *
 * **What it says.** It throws AssertionError with each broken rule, what to do, and its shortest history as numbered steps.
 * A rule of your own that breaks in more ways than one has a finding for each, see [WriteScenario.invariant].
 * The first line of the message has the first rule, whether it is one of Kait or yours, and the replay. The same report is
 * written to `kait/counterexamples` in the build folder, in a file with the name of the test, but not where `CI` is set.
 * Without a counterexample it prints what was played, in the first line, and how many histories of which kinds ran.
 * Both name what was not searched: a pass is no evidence about that.
 *
 * With `keep(dir)` in [scenario] a found history is written to a file, and every run plays the files before it searches;
 * see [WriteScenario.keep]. [replay] takes histories from a report, `replay = listOf("late@act#1")`, and runs them before the
 * search, which goes on after them. The report names each of them that breaks a rule, unless one before it shows that the test
 * cannot search at all, which ends the run. A kept or replayed history that cannot begin any more fails the test.
 *
 * To run one alone, change no code: set the environment variable `KAIT_VERIFY_REPLAY` to it, or to several with commas
 * between them, for one run of the test. Then only these run, whatever [replay] and [budget] say, what happened in them is
 * printed also when they pass, and the first line of the report says that nothing was searched. A `budget = 0` does the
 * same for [replay], and the test searches nothing until somebody takes it out.
 *
 * [budget] is how many histories the search may run, those with one fault first; what it leaves out is reported. [seed]
 * decides which pairs of faults come first; the same arguments give the same search. [keyLifetime] is how long the real
 * outside system drops a repeated idempotency key; leave it null when it does not, and every repeated call counts. Pass
 * `Duration.INFINITE` when it keeps a key for ever: then no history lets the clock pass the lifetime. When it is null and a
 * model that asks once more writes again under the same key, the search fails and asks for it: that is no broken rule.
 *
 * Run it in `runTest`, where delays take no time. In `runBlocking`, which an application that works on real threads or a
 * real database needs, every retry really waits: no pair of faults is begun after 60 seconds, no call that is never
 * answered is tried, and the report says both.
 * Waiting in a call does not move the store's clock, so the application must not wait there for a lease to end.
 */
@ExperimentalKaitApi
public suspend fun <A> verifyWrites(
    createStore: suspend (clock: Clock) -> ExecutionStore,
    app: suspend CrashTest.Process.() -> A,
    keyLifetime: Duration? = null,
    replay: List<String> = emptyList(),
    budget: Int = 1000,
    seed: Long = 0,
    scenario: WriteScenario<A>.() -> Unit,
) {
    verifyWritesIn(null, createStore, app, keyLifetime, replay, budget, seed, scenario = scenario)
}

/**
 * [verifyWrites] with [mode], [replayVariable] and [keeping] in place of what the environment variables say, when given, and
 * [print] in place of the standard output.
 */
@OptIn(ExperimentalKaitApi::class)
internal suspend fun <A> verifyWritesIn(
    mode: BaselineMode?,
    createStore: suspend (clock: Clock) -> ExecutionStore,
    app: suspend CrashTest.Process.() -> A,
    keyLifetime: Duration? = null,
    replay: List<String> = emptyList(),
    budget: Int = 1000,
    seed: Long = 0,
    print: (String) -> Unit = ::println,
    replayVariable: String? = System.getenv(REPLAY_VARIABLE),
    keeping: Keeping = Keeping.here(),
    scenario: WriteScenario<A>.() -> Unit,
) {
    searchHistories(WriteScenario<A>().apply(scenario).plan(createStore, app, keyLifetime), mode, replay, budget, seed, print, replayVariable, keeping)
}

/** Searches the histories of [plan] for [verifyWritesIn] and [verifyEffectsIn]. */
@OptIn(ExperimentalKaitApi::class)
internal suspend fun <A> searchHistories(
    plan: WritePlan<A>,
    mode: BaselineMode?,
    replay: List<String>,
    budget: Int,
    seed: Long,
    print: (String) -> Unit,
    replayVariable: String?,
    keeping: Keeping,
) {
    val keyLifetime = plan.keyLifetime
    require(keyLifetime == null || keyLifetime.isPositive()) {
        "keyLifetime is $keyLifetime. Pass how long the outside system drops a repeated key, such as ${plan.code.lifetimes}, or leave it out."
    }
    require(budget >= 0) { "budget is $budget. Pass how many histories to run at most; 0 runs only those of replay." }
    val alone = historiesIn(replayVariable)
    val folder = plan.keep?.let { KeptFolder(it, plan.entry, keeping) }
    folder?.usedBy(plan.inShort)
    val test = ThisTest.here()
    val file = CounterexampleFile(test, keeping.ci)
    file.forgetEarlierRun()
    val report = WriteSearch(plan, alone ?: replay, budget, seed, alone = alone != null, folder = folder, test = test).run()
    report.rule?.let { throw file.error(it, report.text, report.cause) }
    if (report.failed) throw AssertionError(report.text, report.cause)
    print(report.text)
    plan.baseline?.let { print(checkBaseline(it, mode ?: baselineMode(System.getenv(BASELINE_VARIABLE)), report.searched!!)) }
    folder?.let { print(it.check(report.searched!!)) }
}

/** The scenario of [verifyWrites]: what callers do, what the application does when it comes up, and rules of your own. */
@ExperimentalKaitApi
public class WriteScenario<A> internal constructor() {
    private val parts = ScenarioParts<A>(VERIFY_WRITES)
    private val repeatable = mutableSetOf<String>()
    private var baseline: Path? = null

    /**
     * One thing a caller, or an approver, asks of the application, such as an HTTP request. Calls are made in order. One
     * that throws tells its caller "not done, or not known", and one that returns tells it "done". Only a throw, here or in
     * [recover], reports an open write. When the application says so in a value it returns, let [block] throw on that value.
     * A caller whose call was cut by a stop makes it again, and one that got an exception tries again later, so pass the
     * same business id each time.
     *
     * Put one request into each call: the search goes on with the next call when this one throws. [name] stands in the
     * report and in a history; it is made of letters, digits, spaces, `-` and `_`, and is used once.
     */
    public fun call(name: String, block: suspend CrashTest.Process.(app: A) -> Any?) {
        parts.call(name, onStore(block))
    }

    /**
     * What the application does when a new process comes up, and on a timer: it finds the runs that were left open and
     * settles their writes. Leave it out when the application has no such code. Let it throw while a write stays
     * open whose outcome is unknown; when it returns, nothing is left to report.
     */
    public fun recover(block: suspend CrashTest.Process.(app: A) -> Any?) {
        parts.recover(onStore(block))
    }

    /**
     * How the application is built again after a stop, when that is not what the app block does: [block] is called in its place
     * for each process but the first, such as to close a framework's context and open another. It builds on what outlives
     * a stop: the store, and the database that `stopping(kept { ... })` gives. What it leaves out has outlived the stop
     * too, such as a static field; the first line of a pass says so.
     */
    public fun restart(block: suspend CrashTest.Process.() -> A) {
        parts.restart { block(this as CrashTest.Process) }
    }

    /**
     * A rule of your own: [check] runs at the end of every history, on a new process without faults (with
     * [CrashTest.Process.stopping] on the one that runs, so that what it has only in memory counts), and throws when the rule
     * is broken, as `assertEquals` does. [rule] is the sentence the report prints. It prints the message of what
     * [check] throws too, so put the numbers there: `assertTrue(paid <= 100, "$paid was paid")`. Two histories in which
     * that message differs are two ways to break the rule, and each has its own finding, three at most.
     *
     * A check that failed runs again on the effects up to each write, to name the write that broke the rule; so it reads
     * and changes nothing.
     */
    public fun invariant(rule: String, check: suspend CrashTest.Process.(app: A) -> Unit) {
        parts.invariant(rule, onStore(check))
    }

    /**
     * Says that a write changes nothing when it is made again with the same arguments under another key, such as setting
     * the same address: no built-in rule reports that then. [name] is the tool's, or the id of a durable step. Leave it
     * out for a payment, a message or a booking, where the second one counts. A key that takes effect twice is reported
     * all the same.
     */
    public fun repeatable(name: String) {
        require(name.isNotBlank()) { "repeatable got a blank name. Pass the name of the write tool, such as \"change_address\"." }
        repeatable += name
    }

    /**
     * Says when two answers of the call named [call] tell its caller the same. Without it only equal ones do, and a caller who is
     * told "was already cancelled" after a stop, in place of "is cancelled", is a finding. [same] is asked about answers that are
     * not equal: `first` is the one without a stop, `repeat` the one after it, both as text; a value that is no string comes
     * as its `toString()`.
     *
     * `sameAnswer("cancel") { _, repeat -> repeat == "Booking b1 was already cancelled." }`
     *
     * Accept only what is as true as the first answer: the search finds nothing in an answer that [same] accepts.
     */
    public fun sameAnswer(call: String, same: (first: String, repeat: String) -> Boolean): Unit = parts.sameAnswer(call, same)

    /**
     * Keeps what this test finds, and what the application promises, as text files in the folder [dir], such as
     * `Path.of("src/test/resources/kait/payouts")`. Commit the folder, and give each test one of its own. A relative path is
     * taken from the directory the test runs in, with Gradle the project's.
     *
     * **Histories.** The history that a report begins with is written to `histories`, a file for each. Every run plays these
     * first and searches after them, so a repaired fault stays a test. While some of them break a rule nothing is searched, and
     * the report names each with its file. One that cannot begin any more fails the test and names the event it misses.
     *
     * **Promises.** `promises.txt` has a line for each setting of the agent, such as an approval or a limit, and for each
     * rule and fault that was searched. The first search without a counterexample writes it. From then on the test fails
     * when a setting changed or something is no longer searched, and says in words what, in which line, and whether the
     * promise got looser. It never changes a line by itself. To accept a change, run the test once with the environment
     * variable `KAIT_VERIFY_ACCEPT`: for a looser promise its value is the reason, which the file keeps for the review.
     *
     * Where the environment variable `CI` is set nothing is written: a found history is printed, and a missing
     * `promises.txt`, or a run that searched nothing, fails the test. A file that cannot be read, and a folder that two
     * tests use, throw KaitConfigurationException KAIT-E258. The code of a handler, a rule or a key function is in no file.
     */
    public fun keep(dir: Path) {
        parts.keep(dir)
    }

    /**
     * Keeps what this search covers in the file [file], such as `Path.of("kait-verify.json")`, for a later run to compare
     * with: the configuration that the runs of the scenario recorded, the rules that were searched with their faults, and
     * what was not searched. Commit the file. A relative path is taken from the directory the test runs in.
     *
     * The file is written only when the environment variable `KAIT_VERIFY_BASELINE` is `write`. Otherwise a search
     * without a counterexample compares with it and throws AssertionError when a rule or a fault of a rule is no longer
     * searched, or the configuration changed: each change is named by its kind and its place, such as
     * `execution policy: tools[pay].approval`, with what to do. A file that is not there is no failure, and neither is a
     * run that searched nothing, as with `budget = 0`, unless the variable is `require`: then both fail. Another order of
     * the tools is no change, and neither is another version of Kait.
     *
     * It compares what the configuration says: names and settings. The code of a handler, a rule or a key function is
     * not in it, so a change there passes. A file of a newer version than this library reads, or one that is no baseline,
     * throws KaitConfigurationException KAIT-E256 and is left as it is.
     */
    @Deprecated("Use keep(dir). It also keeps the histories that were found, says which promise got looser, and asks for a reason then.")
    public fun baseline(file: Path) {
        require(baseline == null) { "baseline(...) is there twice. Keep one file for one verifyWrites call." }
        baseline = file
    }

    internal fun plan(
        createStore: suspend (Clock) -> ExecutionStore,
        app: suspend CrashTest.Process.() -> A,
        keyLifetime: Duration?,
    ): WritePlan<A> = parts.plan(createStore, { app(this as CrashTest.Process) }, keyLifetime, repeatable.toSet(), baseline)

    /** [block] as the plan runs it: on the process of [verifyWrites], which has a store. */
    private fun <R> onStore(block: suspend CrashTest.Process.(A) -> R): suspend HostProcess.(A) -> R = { block(this as CrashTest.Process, it) }
}

/** What the scenarios of [verifyWrites] and [verifyEffects], of which [entry] is one, have in common; [code] is how their test is written. */
@OptIn(ExperimentalKaitApi::class)
internal class ScenarioParts<A>(private val entry: String, private val code: TestCode = KotlinTestCode) {
    private val calls = mutableListOf<WritePlan.Call<A>>()
    private val invariants = mutableListOf<WritePlan.Invariant<A>>()
    private var recover: WritePlan.Call<A>? = null
    private var restart: (suspend HostProcess.() -> A)? = null
    private var keep: Path? = null
    private val sameAnswers = LinkedHashMap<String, (String, String) -> Boolean>()

    fun call(name: String, block: suspend HostProcess.(A) -> Any?) {
        require(nameForm.matches(name) && name !in reserved) {
            "call(\"$name\"): pass a name of letters, digits, spaces, - and _, other than ${reserved.joinToString()}."
        }
        require(calls.none { it.name == name }) { "call(\"$name\") is there twice. Give each call its own name, such as \"$name again\"." }
        calls += WritePlan.Call(name, block)
    }

    fun recover(block: suspend HostProcess.(A) -> Any?) {
        require(recover == null) { "${code.recover} is there twice. Put everything the application does as it comes up into one block." }
        recover = WritePlan.Call("recover", block)
    }

    fun restart(block: suspend HostProcess.() -> A) {
        require(restart == null) { "${code.restart} is there twice. Say once how the application is built again after a stop." }
        restart = block
    }

    fun invariant(rule: String, check: suspend HostProcess.(A) -> Unit) {
        require(rule.isNotBlank()) { "invariant got a blank rule. Say in a sentence what must hold, such as \"at most 100 is paid\"." }
        invariants += WritePlan.Invariant(rule, check)
    }

    fun sameAnswer(call: String, same: (String, String) -> Boolean) {
        require(call !in sameAnswers) { "sameAnswer(\"$call\") is there twice. Say once which answers of a call are the same." }
        sameAnswers[call] = same
    }

    fun keep(dir: Path) {
        require(keep == null) { "keep(...) is there twice. Keep the files of one $entry call in one folder." }
        keep = dir
    }

    fun plan(
        createStore: (suspend (Clock) -> ExecutionStore)?,
        app: suspend HostProcess.() -> A,
        keyLifetime: Duration?,
        repeatable: Set<String> = emptySet(),
        baseline: Path? = null,
    ): WritePlan<A> {
        require(calls.isNotEmpty()) {
            "$entry got no call. Say what a caller does: ${code.firstCall(entry)}."
        }
        val names = calls.map { it.name }
        sameAnswers.keys.firstOrNull { it !in names }?.let {
            throw IllegalArgumentException("sameAnswer(\"$it\") names no call of this scenario. Its calls are ${names.joinToString { name -> "\"$name\"" }}.")
        }
        return WritePlan(createStore, app, keyLifetime, calls.toList(), recover, invariants.toList(), repeatable, baseline, keep, restart, code, sameAnswers.toMap())
    }

    private companion object {
        val nameForm = Regex("[\\p{L}\\p{N}][\\p{L}\\p{N} _-]*")
        val reserved = listOf("act", "commit", "find", "recover", "start-up") + StorePoint.entries.map { it.name }
    }
}
