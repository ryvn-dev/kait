package dev.ryvn.kait.test

import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolCallOutcome
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.nio.file.Path
import java.time.Clock
import kotlin.time.Duration

/**
 * Searches for a sequence of model replies and outside events that makes your application break a rule of yours. No
 * model is called: the search plays one. It reads the tools your application offers, builds calls from their schemas
 * and from [seeds], and tries every sequence of them, shortest first, each against a new application:
 *
 * ```
 * @Test
 * fun `an order gets no more than 100 back without a person`() = runTest {
 *     searchMoves(
 *         createStore = { clock -> InMemoryExecutionStore(clock = clock) },
 *         app = { RefundDesk(model, store, system) },
 *         seeds = mapOf("order" to listOf("o1"), "amount" to listOf(150)),
 *     ) {
 *         request { desk, n -> desk.ask("request-$n", "Please refund order o1.") }
 *         approve { desk -> desk.decide(approve = true, by = "ann") }
 *         rule("an order gets no more than 100 back unless a person approved it") {
 *             held.filter { it.tool == "refund" && it.approvedBy == null }.sumOf { it.int("amount") } <= 100
 *         }
 *     }
 * }
 * ```
 *
 * **What you pass.** [createStore] returns a store over new, empty storage that reads time from the clock it gets, as for
 * [verifyWrites]. [app] builds the application for every sequence and again after a restart: give `model` to every
 * agent, and let the write tools call `system.act(key)` with the idempotency key the handler got, in place of the real
 * system. [seeds] are the values a call is made of, by the name of the argument, or of the tool and the argument:
 * `"amount"` or `"refund.amount"`. A whole number among them also gives the number just under it and its two halves.
 * [scenario] says what a caller's request is, how a person decides, and the rules; see [MoveScenario].
 *
 * **What it tries.** The moves of the model: one call; the same call again; two calls in one reply; ending its turn, so
 * that the next call comes in a new turn. And what happens outside, each named by a [MoveEvent]: an outside write fails
 * before its effect, or takes effect and loses its answer; a person approves or rejects; the process starts again; a new
 * request comes; someone asks the run to stop; time passes. A sequence is as long as [depth] at most, where a reply with two calls
 * counts as two, and a sequence in which a move could not happen is left out.
 *
 * **What it checks.** Your rules, at the end of each sequence, on a new process. A rule is your reading of the policy:
 * the search cannot tell a gap from a policy. A limit for each call that two calls get past is a gap only when your rule
 * says that the limit is for each order.
 *
 * **What it says.** It throws AssertionError with the rule and the shortest sequence that breaks it, as numbered steps:
 * the move, what the application answered, what the outside system holds. The report is also written to `kait/counterexamples` in
 * the build folder, but not where `CI` is set. With [paths] above 1 it goes on until it has
 * that many sequences, none of which holds an earlier one or differs from it only in its values. When it finds none, it
 * prints what was tried: in the first line what was played and which search answers the rest, then the moves, the events,
 * how many sequences of each length, and what it never tries. That it found nothing is no evidence beyond that.
 *
 * [budget] is how many sequences it plays at most; the report says how many of how many it played for each length. The
 * search cuts the values of a tool to the first [valuesPerTool] combinations and the replies with two calls to
 * [twoCallReplies], and says how many of how many it used; [seed] decides which of the mixed pairs. The same arguments
 * give the same search.
 *
 * [withoutTools] names tools the played model never calls, such as reads that no rule looks at, so that the budget goes to
 * the other calls. The report names them, and says which of them write. Leave a tool in when a call of it can change what
 * another tool does or is allowed to do. The agent behind a tool that is left out is not searched either. A [replay] plays
 * the calls it spells out, also of these tools.
 *
 * **Keeping a sequence.** A sequence the report prints comes with what to pass as [replay], such as
 * `replay = listOf("refund(order=o1, amount=75) > refund(order=o1, amount=75)")`. With it the search plays those sequences
 * and nothing else: it fails with the same steps while the rule is broken and passes once it holds, so the sequence stays
 * as a test. The moves are spelled out, a call with its values, so that a sequence means the same after the tools or the
 * seeds change; one that names a tool the application no longer offers, or values the seeds no longer give, fails and
 * says which move does not fit. With `keep(dir)` in [scenario] the search writes a found sequence to a file, plays the files
 * first in every run and goes on searching; see [MoveScenario.keep].
 *
 * **Time.** The clock stands still until the move [MoveEvent.TimePasses], which sets it to just after the nearest bound
 * the search has a value for: the lease of a write that was left started, the expiry of an approval that waits, and with
 * [keyLifetime] the moment the outside system forgets a key. [keyLifetime] is how long the real system drops a repeated
 * key, as for [verifyWrites]: with it the played system answers a key it knows as before and makes no new effect until
 * that time is over; without it every call is a new effect. The report says which bounds a sequence went past and which
 * had no value.
 *
 * **A search that did nothing fails.** A rule reads what the outside system holds and the writes the store has. When no
 * sequence left either, no rule had anything to look at, and the test fails with an AssertionError that says so first:
 * the write tools do not call `system.act`, the agents have another store, or every write waits for a person and the
 * scenario has no `approve { }`. A replayed sequence of which no move could happen fails in the same way. For an
 * application that is meant to let nothing happen, pass [mayDoNothing]: the report then begins with that nothing happened.
 *
 * Run it in `runTest`. It tries no failure of the store, which [verifyWrites] tries, and no two requests at once, which neither does.
 */
@ExperimentalKaitApi
public suspend fun <A> searchMoves(
    createStore: suspend (clock: Clock) -> ExecutionStore,
    app: suspend MoveProcess.() -> A,
    seeds: Map<String, List<Any>> = emptyMap(),
    depth: Int = 4,
    budget: Int = 3000,
    paths: Int = 1,
    valuesPerTool: Int = 6,
    twoCallReplies: Int = 12,
    seed: Long = 0,
    replay: List<String> = emptyList(),
    keyLifetime: Duration? = null,
    mayDoNothing: Boolean = false,
    withoutTools: Set<String> = emptySet(),
    scenario: MoveScenario<A>.() -> Unit,
) {
    val file = CounterexampleFile(ThisTest.here(), isCi(System.getenv(CI_VARIABLE)))
    file.forgetEarlierRun()
    val report = searchMovesIn(createStore, app, seeds, depth, budget, paths, valuesPerTool, twoCallReplies, seed, replay, keyLifetime, mayDoNothing, withoutTools, scenario = scenario)
    report.found.firstOrNull()?.let { throw file.error(it.rule, report.text) }
    if (report.failed) throw AssertionError(report.text)
    println(report.text)
}

/**
 * [searchMoves] returning its report instead of throwing or printing it, with [keeping] in place of what the environment
 * says about kept files. Changed promises are thrown all the same.
 */
@OptIn(ExperimentalKaitApi::class)
internal suspend fun <A> searchMovesIn(
    createStore: suspend (clock: Clock) -> ExecutionStore,
    app: suspend MoveProcess.() -> A,
    seeds: Map<String, List<Any>> = emptyMap(),
    depth: Int = 4,
    budget: Int = 3000,
    paths: Int = 1,
    valuesPerTool: Int = 6,
    twoCallReplies: Int = 12,
    seed: Long = 0,
    replay: List<String> = emptyList(),
    keyLifetime: Duration? = null,
    mayDoNothing: Boolean = false,
    withoutTools: Set<String> = emptySet(),
    keeping: Keeping = Keeping.here(),
    scenario: MoveScenario<A>.() -> Unit,
): MoveReport {
    require(depth >= 1) { "depth is $depth. Pass how many moves a sequence has at most, such as 4." }
    require(budget >= 1) { "budget is $budget. Pass how many sequences to play at most, such as 3000." }
    require(paths >= 1) { "paths is $paths. Pass how many sequences that break a rule to print at most; 1 prints the shortest." }
    require(valuesPerTool >= 1) { "valuesPerTool is $valuesPerTool. Pass how many combinations of values to use for a tool at most." }
    require(twoCallReplies >= 0) { "twoCallReplies is $twoCallReplies. Pass how many replies with two calls to use at most; 0 uses none." }
    require(keyLifetime == null || keyLifetime.isPositive()) {
        "keyLifetime is $keyLifetime. Pass how long the outside system drops a repeated key, such as 24.hours, " +
            "Duration.INFINITE when it keeps a key for ever, or leave it out."
    }
    val plan = MoveScenario<A>().apply(scenario).plan(createStore, app, seeds)
    val folder = plan.keep?.let { KeptFolder(it, SEARCH_MOVES, keeping) }
    folder?.usedBy(plan.inShort)
    val report = MoveSearch(plan, depth, budget, paths, valuesPerTool, twoCallReplies, seed, replay, keyLifetime, mayDoNothing, withoutTools, folder).run()
    if (report.failed || folder == null) return report
    return MoveReport("${report.text}\n${folder.check(report.searched!!)}", report.found, report.played, report.alphabet, failed = false, report.searched)
}

/** What [searchMoves] builds an application from; made anew for every sequence, and again after a restart. */
@ExperimentalKaitApi
public class MoveProcess internal constructor(
    /** The model the search plays; give it to every agent of the application. */
    public val model: ChatModel,
    /** The store for the agents' `executionStore`; a restart keeps it. */
    public val store: ExecutionStore,
    /** The outside system for the write tools; a restart keeps it, and the search makes its writes fail. */
    public val system: CountingSystem,
    /** The clock [store] reads. It stands still unless the move "time passes" sets it on. */
    public val clock: Clock,
    keptObjects: MutableList<Any>,
) {
    private val kept = KeptInOrder(keptObjects)

    /**
     * An object of the application that outlives a restart, such as its own database: [create] makes it for the first
     * process of a sequence, and every later process of that sequence gets the same one. Call it in the same order each
     * time the application is built.
     */
    public fun <T : Any> kept(create: () -> T): T = kept.next(create)
}

/** The [objects] that outlive a restart, as one process asks for them: in the same order each time. */
internal class KeptInOrder(private val objects: MutableList<Any>) {
    private var asked = 0

    fun <T : Any> next(create: () -> T): T {
        val index = asked++
        if (index == objects.size) objects += create()
        @Suppress("UNCHECKED_CAST")
        return objects[index] as T
    }
}

/** What can happen outside the model in a sequence of [searchMoves]; [id] is its name in a report. */
@ExperimentalKaitApi
public enum class MoveEvent(internal val id: String, internal val says: String) {
    /** The next outside write fails before its effect: nothing happened. */
    Unsent("unsent", "an outside write fails before its effect"),

    /** The next outside write takes effect, and its answer is lost. */
    Lost("lost", "an outside write takes effect and its answer is lost"),

    /** A person approves what waits; tried when the scenario has `approve { }`. */
    Approve("approve", "a person approves"),

    /** A person rejects what waits, with a note; tried when the scenario has `reject { }`. */
    Reject("reject", "a person rejects, with a note"),

    /** The process starts again: the application is built anew on the same store. */
    Restart("restart", "the process starts again"),

    /** A new request comes: the next request has the next number. */
    NewRequest("new-request", "a new request comes"),

    /** Someone asks every run that is not finished to stop; tried when the store takes such a request. */
    Stop("stop", "someone asks the run to stop"),

    /**
     * Time passes: the clock moves to just after the nearest of the lease of a started write, the expiry of a waiting
     * approval and, with a `keyLifetime`, the moment the outside system forgets a key. It cannot happen when none has a value.
     */
    TimePasses("time-passes", "time passes"),
}

/**
 * One write of a sequence of [searchMoves], as the store and the outside system have it. A plain class: the search makes
 * it, a rule reads it.
 */
@ExperimentalKaitApi
public class MoveWrite internal constructor(
    /** The name of the write tool; empty for an effect that no stored write of a tool has the key of. */
    public val tool: String,
    /** The arguments the model called the tool with; empty when the call was not one of the search's. */
    public val arguments: JsonObject,
    /** The idempotency key the handler got. */
    public val key: String?,
    /** How the store has the write: completed, failed, or unknown for one that was started and has no end. */
    public val outcome: ToolCallOutcome,
    /** How often the outside system holds an effect under [key]. */
    public val effects: Int,
    /** Who approved the call; null when no person did. */
    public val approvedBy: String?,
    /** The run that made the write. */
    public val runId: String,
) {
    /** The argument [name] as text; null when the call has none. */
    public fun text(name: String): String? = (arguments[name] as? JsonPrimitive)?.content

    /** The argument [name] as a whole number; throws IllegalArgumentException when the call has none that is one. */
    public fun int(name: String): Int = requireNotNull((arguments[name] as? JsonPrimitive)?.longOrNull?.toInt()) {
        "The call of \"$tool\" has no whole number as \"$name\": its arguments are $arguments. Filter by tool first, such as " +
            "held.filter { it.tool == \"refund\" }."
    }

    override fun toString(): String = "$tool $arguments" + (key?.let { " under key $it" }.orEmpty())
}

/** What a rule of [searchMoves] looks at, at the end of a sequence. */
@ExperimentalKaitApi
public class MoveOutcome<A> internal constructor(
    /** The application, built anew on what the sequence left, for a rule that asks its own books. */
    public val app: A,
    /** What the outside system holds: one entry for each effect, in order, with the write that has its key. */
    public val held: List<MoveWrite>,
    /** Every write of a tool that a run of the sequence started, with how it ended. */
    public val writes: List<MoveWrite>,
)

/** The scenario of [searchMoves]: what a caller's request is, how a person decides, and your rules. */
@ExperimentalKaitApi
public class MoveScenario<A> internal constructor() {
    private var request: (suspend MoveProcess.(A, Int) -> Any?)? = null
    private var approve: (suspend MoveProcess.(A) -> Any?)? = null
    private var reject: (suspend MoveProcess.(A, String) -> Any?)? = null
    private val rules = mutableListOf<MovePlan.Rule<A>>()
    private var keep: Path? = null

    /**
     * What a caller asks of the application, such as an HTTP request. [n] is the number of the request, from 1: pass it on
     * as the request's id, so that the same request sent again has the same id and a new request another. The search
     * calls [block] whenever the model has a move to make and no turn is under way.
     */
    public fun request(block: suspend MoveProcess.(app: A, n: Int) -> Any?) {
        require(request == null) { "request { } is there twice. Say once what a caller's request is." }
        request = block
    }

    /** How a person says yes to what waits. Leave it out and no sequence has an approval; the report says so. */
    public fun approve(block: suspend MoveProcess.(app: A) -> Any?) {
        require(approve == null) { "approve { } is there twice. Say once how a person approves." }
        approve = block
    }

    /** How a person says no to what waits; [note] is the note they leave. Leave it out and no sequence has a rejection. */
    public fun reject(block: suspend MoveProcess.(app: A, note: String) -> Any?) {
        require(reject == null) { "reject { } is there twice. Say once how a person rejects." }
        reject = block
    }

    /**
     * A rule: [says] is the sentence the report prints, and [holds] returns false when a sequence broke it. It runs at
     * the end of every sequence and reads only. [without] names the events the rule does not speak about: a sequence with
     * one of them is not checked against it. Leave it out and every event is allowed.
     */
    public fun rule(says: String, without: Set<MoveEvent> = emptySet(), holds: suspend MoveOutcome<A>.() -> Boolean) {
        require(says.isNotBlank()) { "rule got a blank sentence. Say what must hold, such as \"an order gets at most 100 back\"." }
        require(rules.none { it.says == says }) { "rule(\"$says\") is there twice. Give each rule its own sentence." }
        rules += MovePlan.Rule(says, without, holds)
    }

    /**
     * Keeps the sequences this test finds, and what the application promises, as text files in the folder [dir], such as
     * `Path.of("src/test/resources/kait/refund-moves")`. Commit the folder, and give each test one of its own.
     *
     * It does what [WriteScenario.keep] does for [verifyWrites]. A sequence that breaks a rule is written to a file in
     * `histories`. Every run plays these first and searches after them, and one of which no move fits or can happen fails
     * the test. `promises.txt` has the settings of the agent, the rules with the events each is `without`, and the events
     * that were tried. A changed setting, or something that is no longer searched, fails the test until a run with the
     * environment variable `KAIT_VERIFY_ACCEPT` accepts it, for a looser promise with the reason. How long the sequences
     * are, the seeds and `withoutTools` are in no file. Where `CI` is set nothing is written.
     */
    public fun keep(dir: Path) {
        require(keep == null) { "keep(...) is there twice. Keep the files of one searchMoves call in one folder." }
        keep = dir
    }

    internal fun plan(createStore: suspend (Clock) -> ExecutionStore, app: suspend MoveProcess.() -> A, seeds: Map<String, List<Any>>): MovePlan<A> {
        val request = requireNotNull(request) {
            "searchMoves got no request. Say what a caller does: searchMoves(...) { request { app, n -> app.ask(\"request-\$n\", \"...\") } }."
        }
        require(rules.isNotEmpty()) {
            "searchMoves got no rule. Say what must hold: rule(\"an order gets at most 100 back\") { held.sumOf { it.int(\"amount\") } <= 100 }."
        }
        return MovePlan(createStore, app, seeds, request, approve, reject, rules.toList(), keep)
    }
}

/** What [searchMoves] was asked to search. */
@OptIn(ExperimentalKaitApi::class)
internal class MovePlan<A>(
    val createStore: suspend (Clock) -> ExecutionStore,
    val app: suspend MoveProcess.() -> A,
    val seeds: Map<String, List<Any>>,
    val request: suspend MoveProcess.(A, Int) -> Any?,
    val approve: (suspend MoveProcess.(A) -> Any?)?,
    val reject: (suspend MoveProcess.(A, String) -> Any?)?,
    val rules: List<Rule<A>>,
    val keep: Path? = null,
) {
    /** What the test says that it checks, to tell it from another test. */
    val inShort: String get() = "$SEARCH_MOVES with ${rules.joinToString { "rule(\"${it.says}\")" }}"

    class Rule<A>(val says: String, val without: Set<MoveEvent>, val holds: suspend MoveOutcome<A>.() -> Boolean)
}

/**
 * One sequence that broke [rule]: its [moves] as the report names them, its [length] as the depth counts it, where a reply
 * with two calls is two, [steps], what happened at each, and [replay], what plays it alone.
 */
internal class FoundPath(val rule: String, val moves: List<String>, val length: Int, val steps: List<String>, val replay: String)

/**
 * What a search over moves came to: [text] is the report, [found] the sequences that broke a rule, shortest first, and
 * [searched] what a search that found none covered.
 */
internal class MoveReport(val text: String, val found: List<FoundPath>, val played: Int, val alphabet: Int, val failed: Boolean, val searched: Searched? = null)
