@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.Turn
import dev.ryvn.kait.canonicalArgumentsHash
import dev.ryvn.kait.test.HistoryResult.Answer
import dev.ryvn.kait.test.HistoryResult.RunPlace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import java.nio.file.Path
import java.sql.SQLException
import java.time.Clock
import java.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration
import kotlin.time.toKotlinDuration

/** What every history of one [verifyWrites], or of one [verifyEffects], which has no [createStore], is made of. */
internal class WritePlan<A>(
    val createStore: (suspend (Clock) -> ExecutionStore)?,
    val app: suspend HostProcess.() -> A,
    val keyLifetime: Duration?,
    val calls: List<Call<A>>,
    val recover: Call<A>?,
    val invariants: List<Invariant<A>>,
    val repeatable: Set<String> = emptySet(),
    val baseline: Path? = null,
    val keep: Path? = null,
    val restart: (suspend HostProcess.() -> A)? = null,
    val code: TestCode = KotlinTestCode,
    /** What the test says of two answers of a call that are not equal, by the name of the call. */
    val sameAnswers: Map<String, (first: String, repeat: String) -> Boolean> = emptyMap(),
) {
    /** Whether this search reads no record of the application's writes; the application may keep one. */
    val effectsOnly: Boolean get() = createStore == null

    /** The function that the test calls. */
    val entry: String get() = if (effectsOnly) VERIFY_EFFECTS else VERIFY_WRITES

    /** What the test says that it does, to tell it from another test. */
    val inShort: String get() = "$entry with ${(calls.map { "call(\"${it.name}\")" } + invariants.map { "invariant(\"${it.rule}\")" }).joinToString()}"

    /** Whether [first] and [repeat] tell a caller of [call] the same: equal answers do, and others when the test says so. */
    fun isSame(call: String, first: Answer, repeat: Answer): Boolean =
        first.said == repeat.said || sameAnswers[call]?.invoke(first.text, repeat.text) == true

    class Call<A>(val name: String, val block: suspend HostProcess.(A) -> Any?)

    class Invariant<A>(val rule: String, val check: suspend HostProcess.(A) -> Unit)
}

/**
 * Runs the scenario of [plan] once, on new storage, with [faults]: it notes every event a fault could be put at, applies
 * those of [faults], and checks the built-in rules as it goes. [clean] is the history without a fault, null for that one.
 * What the calls in [unsteady] answer differs from run to run, so it is not compared. [earlierApp] is the application of the
 * history before this one.
 */
internal class WriteHistory<A>(
    private val plan: WritePlan<A>,
    private val faults: List<PlannedFault>,
    private val clean: HistoryResult?,
    private val virtualTime: Boolean,
    private val unsteady: Set<String> = emptySet(),
    private val earlierApp: Any? = null,
) : StoreWatch, OutsideWatch, CommitWatch, RunningSearch.Told {
    private class Over : Exception()

    /** A commit of the application's database: its number, its database when it has a name, and what it did. */
    private class Commit(val number: String, private val database: String?, private val work: SqlWork) {
        override fun toString(): String = number + (if (database == null) "" else " in $database") + " ($work)"
    }

    /** A step of a run that was stored as started. */
    private class Write(
        val run: Run,
        val step: StepKey,
        val call: String,
        val callNumber: Int,
        val at: Instant,
        var lease: Instant?,
        val work: Work,
        /** The write that the model had the result of when a fault had it ask for this one; null for every other write. */
        val firstAsk: Write?,
    ) {
        val askedAgain = firstAsk != null
        val runId = run.id
        val keys = mutableSetOf<String>()
        var effects = 0
        var end: String? = null

        /** How the call ended that stored the start and no end, and how often recover had run, and had done something, by then. */
        var leftBy: String? = null
        var recoveriesBefore = 0
        var busyRecoveriesBefore = 0

        override fun toString(): String = "step \"${step.id}\" of run \"$runId\""
    }

    /** A run, and the call that stored it first, as call number [callNumber] of the history. */
    private class Run(val id: String, val place: RunPlace, val callNumber: Int)

    /** What a write does, as its start records it: the [name] of the [tool] or of the durable step, and its [arguments]. */
    private data class Work(val name: String, val arguments: String, val tool: Boolean = false)

    /**
     * Where an outside call comes from: the call that started its run, or the call that made it outside any stored write. It
     * went out in call number [sentIn], which is a later one when that call went on with a run.
     */
    private class Origin(val write: Write?, val call: String, val callNumber: Int, val sentIn: Int)

    /** The effect that step number [step] tells of, after [calls] calls to the outside system; a [row] is one that was committed. */
    private class Made(val key: String, val calls: Int, val step: Int, val from: Origin, val row: Boolean = false)

    /** The call that the first stop or broken connection cut, and which of its commits were [stored] by then; [first] when no fault came before. */
    private class Cut(val call: String, val callNumber: Int, val stored: Set<String>, val first: Boolean)

    private class Pending(val key: String, val answer: String, val from: Origin, val landsAt: Instant)

    private val lock = Any()
    private val clock = SettableClock(Instant.parse("2026-01-05T09:00:00Z"))
    private val system = CountingSystem()

    /** Null in [verifyEffects], and so is [store]. */
    private var storage: ExecutionStore? = null
    private var store: FaultyStore? = null
    private lateinit var process: HostProcess

    /** Whether [process] still runs. This alone says whether a call was cut by a stop, never what the application throws. */
    private lateinit var life: ProcessLife
    private var stoppedBefore: ProcessLife? = null

    /** Whether the code of the call that runs now used what belongs to a process that stopped before it, and on which thread it runs. */
    @Volatile
    private var oldProcessUsed = false

    /** The first place in the application that did, as far as it can be told. */
    @Volatile
    private var oldUse: String? = null

    @Volatile
    private var callThread: Thread? = null
    private val kept = mutableListOf<Any>()
    private var app: A? = null

    /** What says whether a later process has the same application: [app], or the object behind it when it is a proxy. */
    private var appItself: Any? = null

    /** Compares the object behind a proxy with the one before it, once a call has used it: before that there may be none. */
    private var compareBehind: (() -> Unit)? = null
    private var behindUnknown = false
    private var hasComeUp = false
    private var builtNothingNew = false

    /** Whether the process stops at each commit of a database, or wrapped call, and after each answer, and where it did. */
    private var stopsAtCommits = plan.effectsOnly
    private var gotDatabase = false
    private val stopsMade = mutableListOf<String>()
    private val commitsMade = LinkedHashMap<String, String>()
    private val commitWork = mutableListOf<CommitWork>()
    private val connections = OpenedConnections(clean?.ownDefinitions.orEmpty())
    private val setUps = linkedSetOf<String>()

    /** The changes of [setUps], each of which is done although no commit of a call made it. */
    private val setUpChanges = mutableSetOf<String>()

    /** What became of each commit at which the connection broke while the process went on, in the words of a finding. */
    private val commitsBroken = mutableListOf<String>()

    /** The calls, by their numbers, in which the last commit lost its answer, and in which the last one did not arrive. */
    private var answerLostIn = 0
    private var notArrivedIn = 0

    /** The step at which the connection first broke in a call, by the number of the call. */
    private val brokeAt = mutableMapOf<Int, Int>()

    /** The last call in which the connection broke a second time: it may have looked what became of the first commit, and got no answer. */
    private var brokeAgainIn = 0

    /** Whether a caller may be told something else from here on, and truly: a call or recover failed, and nothing was changed by it. */
    private var excused = false

    /** Whether a call answered as usual although a commit of it had not arrived, and whether the finding is the answer of a call that lost one. */
    private var hidFailure = false
    private var toldWhereItBroke = false

    /** What each call committed or had the outside system do, and whether the call that was cut had done any of it by then. */
    private val work = LinkedHashMap<String, MutableList<Done>>()
    private var doneAtStop = false

    /** The call that was cut, and the numbers of the calls that made it again. */
    private var cut: Cut? = null
    private val repeats = mutableSetOf<Int>()

    /** What the database said when it refused something. */
    private val refusals = mutableSetOf<String>()
    private val heard = mutableListOf<String>()
    private var waitedInVain: WaitInVain? = null

    private val steps = mutableListOf<String>()
    private val counts = HashMap<String, Int>()
    private val events = mutableListOf<String>()
    private val candidates = mutableListOf<Candidate>()
    private val fired = LinkedHashMap<PlannedFault, Int>()
    private var position = 0
    private var afterChange = false
    private val broken = mutableListOf<Broken>()
    private var misuse: String? = null
    private var misuseCause: Throwable? = null

    /** Whether the service got no connection to its database although no fault of this history broke one: from then on nothing is a finding. */
    private var poolRanOut = false
    private var refusedByPool: Throwable? = null

    private var callName = ""
    private var callNumber = 0
    private var storeDown = false
    private var stoppingAfter: StoreChange? = null
    private var stopSaid = false
    private var hanging = false

    private val runs = LinkedHashMap<String, Run>()
    private val asked = mutableSetOf<Pair<RunPlace, String>>()
    private val workedOn = HashMap<String, MutableSet<String>>()
    private var changedNow = mutableSetOf<String>()
    private val writes = mutableListOf<Write>()
    private val expiries = HashMap<StepKey, Instant>()
    private val lastEffect = HashMap<String, Instant>()
    private var modelAsks = 0
    private val secondAsks = LinkedHashMap<PlannedFault, Pair<String, String>>()
    private val askedAgain = mutableMapOf<Pair<String?, String>, Write>()
    private var lifetimeUnsaid = false
    private val pending = mutableListOf<Pending>()
    private val askedTooEarly = mutableSetOf<String>()
    private var effectsOutsideWrites = 0
    private val made = mutableListOf<Made>()

    /** What the calls gave that the code of the test carried out, by their keys, and the keys whose answer was lost. */
    private val given = HashMap<String, Any?>()
    private val answersLost = mutableSetOf<String>()
    private val answers = LinkedHashMap<String, Answer>()
    private val lastThrown = LinkedHashMap<String, Throwable?>()
    private val lastReturned = HashMap<String, String>()

    /** What calls answered after a stop, when that is not what they answer without one: as a finding, and as the test allows it. */
    private val toldOtherwise = LinkedHashMap<String, String>()
    private val calledTheSame = mutableSetOf<String>()
    private var recoveries = 0
    private var busyRecoveries = 0

    suspend fun run(): HistoryResult = try {
        play()
    } finally {
        RunningSearch.over(this)
    }

    override fun cannotGoOn(why: String) {
        misuse = misuse ?: why
    }

    private suspend fun play(): HistoryResult {
        storage = plan.createStore?.invoke(clock)
        system.watch = this
        try {
            storage?.let { checkStorage(it) }
            newProcess()
            val open = mutableListOf<WritePlan.Call<A>>()
            for (call in plan.calls) {
                if (make(call, repeatable = true)) continue
                plan.recover?.let { make(it) }
                if (!make(call, repeatable = true)) open += call
            }
            settle(open)
            checkAnswered(open)
            checkEnd()
            if (open.isEmpty()) sayHowToAccept()
        } catch (over: Over) {
            // The history ends here: the application cannot go on, or nothing can be said.
        }
        if (poolRanOut && (faults.isEmpty() || faults.any { it !in fired })) saysPoolRanOut()
        if (stopsAtCommits) life.end("This history is over")
        return HistoryResult(
            faults, steps, broken, misuse.takeIf { broken.isEmpty() }, events, candidates, fired, system.effects, effectsOutsideWrites,
            writes.map { it.step.id }.toSet(), answers, runs.values.map { it.place }.toSet(), asked,
            made.groupingBy { it.from.call }.eachCount(), writes.count { it.work.tool }, secondAsks, lifetimeUnsaid && broken.isEmpty(),
            if (clean == null) readConfigurations() else null, stopsAtCommits, system.countsRows, builtNothingNew, told(), gotDatabase, appItself,
            calledTheSame, work, commitsMade, heard, behindUnknown, misuseCause, waitedInVain,
            hidFailure && !excused && broken.isEmpty() && undone(usualWork()).isNotEmpty(), commitWork, changedByRepeat(), setUps,
            connections.ofService(), misuse != null && poolRanOut,
        )
    }

    /**
     * The configuration documents the runs of this history recorded, each once, the first run's first. The agent was given
     * a store that wraps [storage], so where a document names that wrapper it gets the name of the store it wraps.
     */
    private suspend fun readConfigurations(): Configurations {
        val storage = storage ?: return Configurations(null, "$VERIFY_EFFECTS reads none.")
        val records = storage as? RunRecords
            ?: return Configurations(null, "The store ${nameOf(storage)} keeps no run records (RunRecords), so no run recorded its configuration.")
        val documents = mutableListOf<JsonObject>()
        for (run in runs.keys) {
            try {
                records.runConfigurations(run).filterNotNull().forEach { if (it !in documents) documents += it }
            } catch (unread: KaitException) {
                return Configurations(null, "The configuration of run \"$run\" could not be read: ${unread.message}")
            }
        }
        if (documents.isEmpty()) return Configurations(null, "No run of the scenario recorded a configuration.")
        return Configurations(documents.map { renamed(it, nameOf(store!!), nameOf(storage)) }.distinct(), null)
    }

    private fun nameOf(part: Any): String = part::class.simpleName ?: "custom"

    private fun renamed(element: JsonObject, from: String, to: String): JsonObject {
        fun fix(value: JsonElement): JsonElement = when (value) {
            is JsonObject -> JsonObject(value.mapValues { fix(it.value) })
            is JsonArray -> JsonArray(value.map { fix(it) })
            is JsonPrimitive -> if (value.isString && value.content == from) JsonPrimitive(to) else value
        }
        val stores = (element["stores"] as? JsonObject)?.let { fix(it) }
        val rows = (element["notEstablished"] as? JsonArray)?.let { fix(it) }
        return JsonObject(element + listOfNotNull(stores?.let { "stores" to it }, rows?.let { "notEstablished" to it }))
    }

    private suspend fun checkStorage(storage: ExecutionStore) {
        if (storage.now() != clock.instant()) {
            misuse = "createStore returned a store that reads another clock. Build it on the clock of the block: " +
                "createStore = { clock -> InMemoryExecutionStore(clock = clock) }."
        } else if (storage.listResumableRuns(1).isNotEmpty() || storage.listApprovals(1).isNotEmpty()) {
            misuse = "createStore returned a store that already holds runs. Return a store over new, empty storage each time it is called."
        }
        endIfOver()
    }

    // ---- The process and its calls ----

    private suspend fun newProcess() {
        while (true) {
            store = storage?.let { FaultyStore(it) }?.also { it.watch = this }
            stoppedBefore?.usedAfterStop = {
                if (Thread.currentThread() === callThread) {
                    if (oldUse == null) oldUse = applicationFrame(Throwable().stackTrace)
                    oldProcessUsed = true
                }
            }
            life = store?.life ?: ProcessLife { where -> "$where: $VERIFY_EFFECTS plays a stop here, and what still uses this process gets this error." }
            stoppedBefore = life
            process = processOn(store, system)
            RunningSearch.runs(this, process)
            stopSaid = false
            begin(START_UP)
            when (val outcome = outcomeOf { (plan.restart?.takeIf { hasComeUp } ?: plan.app).invoke(process) }) {
                is Outcome.Returned -> {
                    if (outcome.value != null && outcome.value !== Unit) checkNew(outcome.value)
                    @Suppress("UNCHECKED_CAST")
                    app = outcome.value as A
                    if (!life.stopped) {
                        hasComeUp = true
                        return
                    }
                }
                is Outcome.Threw -> if (!life.stopped && (answerLostIn == callNumber || notArrivedIn == callNumber)) {
                    life.end("$thisProcess ended, as it could not start")
                    say("The application does not start on a broken connection, and its process ends")
                    stopSaid = true
                } else if (!life.stopped) {
                    if (clean == null) {
                        misuse = misuse ?: "${plan.code.app} fails without any fault: ${thrownInFull(outcome.error)}"
                        misuseCause = outcome.error
                    } else if (!usesWhatStopped(outcome)) {
                        lookForPool(outcome.error)
                        breaks(
                            "The application starts again",
                            "building it threw ${thrownInFull(outcome.error)}",
                            "What ${plan.code.app} does with the${if (plan.effectsOnly) "database" else "store"} must work on what a stopped process left there.",
                            cause = outcome.error,
                        )
                    }
                    throw Over()
                }
            }
            endIfOver()
            if (!stopsAtCommits || !stopSaid) say("The process stops while it starts")
            advance(1.seconds)
            say("A new process starts")
        }
    }

    private fun processOn(store: FaultyStore?, system: CountingSystem): HostProcess =
        if (store == null) HostProcess(system, clock, kept, life) else CrashTest.Process(store, system, clock, kept)

    /**
     * Notes when [built] is the object that the stopped process had. The scenario may say with `restart { }` that this is how the
     * application starts again. Otherwise [verifyEffects] has played no stop at all, nor when an earlier history had it.
     */
    private fun checkNew(built: Any) {
        val inThisHistory = hasComeUp
        val before = if (inThisHistory) appItself else earlierApp
        fun compare(now: Any, unknown: Boolean = false) {
            appItself = now
            if (now !== before) return
            if (inThisHistory && !unknown) builtNothingNew = true
            if (!plan.effectsOnly || inThisHistory && plan.restart != null) return
            if (unknown) behindUnknown = true else notStartedAgain(behindProxy = now !== built)
        }
        if (isProxy(built)) {
            compareBehind = { behindProxy(built)?.let { compare(it) } ?: compare(built, unknown = true) }
        } else {
            compare(built)
        }
    }

    private fun notStartedAgain(behindProxy: Boolean): Nothing {
        misuse = misuse ?: "the service does not start again after a stop: ${plan.code.app} gives back the same object each time" +
            (if (behindProxy) ", behind the proxy that its container made" else "") + ", so what it keeps in " +
            "memory outlives the stop. " +
            (if (behindProxy) "Let the container destroy that object in the block, so that it makes a new one. " else "Build the service inside the block, ${plan.code.appOnDatabase}. ") +
            "If it starts again in another way, such as by closing the context of a framework and opening a new one, say how in the scenario: " +
            "${plan.code.restartReturning}, which returns the service."
        throw Over()
    }

    private fun lookBehind() {
        val compare = compareBehind
        compareBehind = null
        compare?.invoke()
    }

    /** A new process comes up a second after the last one stopped; what it stores while it starts is listed after the line that says so. */
    private suspend fun restart() {
        if (!stopSaid) say("The process stops")
        advance(1.seconds)
        say("A new process starts")
        newProcess()
    }

    /**
     * Makes [call], again on a new process whenever one stops, until it is answered; true when it returned, false when
     * the caller got an exception. A [repeatable] call may be made once more after its answer.
     */
    private suspend fun make(call: WritePlan.Call<A>, repeatable: Boolean = false): Boolean {
        while (true) {
            val at = begin(call.name)
            offerClock(at)
            moveClock(at)
            val recovering = call === plan.recover
            say(if (recovering) "The application runs recover" else "The caller calls \"${call.name}\"" + if (at.nth > 1) " again" else "")
            val line = steps.size
            val writesBefore = writes.size
            val eventsBefore = events.size
            @Suppress("UNCHECKED_CAST")
            val outcome = outcomeOf { call.block(process, app as A) }
            lookBehind()
            storeDown = false
            val who = if (recovering) "recover" else "call \"${call.name}\""
            val leftBy = when {
                life.stopped -> "The process stopped inside $who"
                outcome is Outcome.Threw -> "${who.replaceFirstChar(Char::uppercase)} threw ${thrown(outcome.error)}"
                else -> "${who.replaceFirstChar(Char::uppercase)} returned ${brief(saying((outcome as Outcome.Returned).value))}"
            }
            writes.drop(writesBefore).filter { it.end == null }.forEach {
                it.leftBy = leftBy
                it.recoveriesBefore = recoveries
                it.busyRecoveriesBefore = busyRecoveries
            }
            if (recovering && !life.stopped) {
                recoveries++
                if (events.size > eventsBefore) busyRecoveries++
            }
            if (life.stopped && misuse == null) {
                restart()
                if (!recovering) plan.recover?.let { make(it) }
                continue
            }
            val said = when (outcome) {
                is Outcome.Returned -> "returns ${brief(saying(outcome.value))}"
                is Outcome.Threw -> "throws " + thrown(outcome.error).let { if (it == lastThrown[call.name]?.let(::thrown)) "the same" else it }
            }
            heard += "${if (recovering) "recover" else "\"${call.name}\""} " + when (outcome) {
                is Outcome.Returned -> "was told ${brief(saying(outcome.value), LONG)}"
                is Outcome.Threw -> "was refused with ${thrown(outcome.error)}"
            }
            if (steps.size == line) steps[line - 1] += ", which $said" else say("${if (recovering) "recover" else "\"${call.name}\""} $said")
            if (usesWhatStopped(outcome)) endIfOver()
            when (outcome) {
                is Outcome.Threw -> lookForPool(outcome.error)
                is Outcome.Returned -> saying(outcome.value).let { if (clean != null && it != clean.answers[call.name]?.said) lookForPool(null, it) }
            }
            if (outcome is Outcome.Threw && outcome.error is ScriptExhaustedError) {
                misuse = misuse ?: "${if (recovering) "recover" else "call(\"${call.name}\")"} asked the model for a reply its script does not have: " +
                    "${outcome.error.message} Script it with FakeModel.byRound or byPrompt, which answer a request that comes again as before."
            } else if (outcome is Outcome.Threw && outcome.error is AssertionError) {
                breaks(
                    "The check in ${if (recovering) "recover" else "call(\"${call.name}\")"} holds",
                    outcome.error.message ?: outcome.error.toString(),
                    "A check inside a call must hold in every history. Put what is true only at the end into invariant(...).",
                )
            }
            endIfOver()
            return when (outcome) {
                is Outcome.Returned -> {
                    lastThrown[call.name] = null
                    lastReturned[call.name] = brief(saying(outcome.value))
                    if (!recovering) checkAnswer(call, outcome.value)
                    endIfOver()
                    if (repeatable) {
                        stopAfterAnswer(call, at)
                        repeat(call, at)
                    }
                    true
                }
                is Outcome.Threw -> {
                    learnLease(outcome.error)
                    if (clean == null && misuse == null) {
                        misuse = "${if (recovering) "recover" else "call(\"${call.name}\")"} throws without any fault: " +
                            "${thrownInFull(outcome.error)}. Make the scenario succeed first; if this call must fail, ${plan.code.expectFailure}."
                        misuseCause = outcome.error
                    }
                    endIfOver()
                    lastThrown[call.name] = outcome.error.takeUnless { it is AssertionError || it is ProcessStopped }
                    false
                }
            }
        }
    }

    /** The process stops when it has answered [call] and before it is asked anything else, if that is the fault. */
    private suspend fun stopAfterAnswer(call: WritePlan.Call<A>, begun: Arrival) {
        if (!stopsAtCommits) return
        val now = Arrival(begun.event, begun.nth, ++position, false)
        offer(now, FaultKind.StopAfterAnswer)
        if (faultAt(now, FaultKind.StopAfterAnswer) == null) return
        afterChange = false
        stopsMade += "$AFTER_ANSWER \"${call.name}\""
        stops("The process stops after it answered \"${call.name}\"", cuts = false)
        life.end("$thisProcess stopped after a call was answered")
        restart()
        plan.recover?.let { make(it) }
    }

    /**
     * Whether the code that ended with [outcome] used a database that was given to a process that has stopped: then nothing can
     * be said. A host may have made an answer of the error that says so, so the use itself counts too.
     */
    private fun usesWhatStopped(outcome: Outcome): Boolean {
        val thrown = (outcome as? Outcome.Threw)?.error
        if (!stopsAtCommits || life.stopped || !oldProcessUsed && generateSequence(thrown) { it.cause }.take(10).none { it is ProcessStopped }) return false
        misuse = misuse ?: "after a stop the application still uses the database of the process that stopped" +
            (oldUse?.let { ", at $it" }.orEmpty()) + ". Build it again for each process: call " +
            "stopping(...) in ${plan.code.app}, or in ${plan.code.restart} when the scenario has one, and give the result to all that uses the database." +
            (if (RunningSearch.opened) " With StoppingDriver there is no stopping(...) to call: a pool outlived the stop. Turn it off in the test, or start the framework again in that block." else "")
        return true
    }

    /**
     * Notes when [error], or the answer [told], says that the service got no connection. A framework has the same words for a connection
     * that broke in this call, or that broke before and is still used: then a fault of this history is the reason, and no pool.
     */
    private fun lookForPool(error: Throwable?, told: String? = null, broke: Boolean = callNumber in brokeAt) {
        val said = generateSequence(error) { it.cause }.take(10).mapNotNull { it.message }.toList() + listOfNotNull(told)
        if (broke || said.none(noConnection::containsMatchIn) || said.any { CONNECTION_BROKE in it || CONNECTION_CLOSED in it }) return
        poolRanOut = true
        refusedByPool = refusedByPool ?: error
    }

    /** Ends the search at this history, unless it broke a rule before its pool ran out. */
    private fun saysPoolRanOut() {
        if (misuse != null) return
        val history = faults.joinToString(" + ")
        misuseCause = refusedByPool
        misuse = "the service could not get a connection to its database, so its pool ran out, in " +
            (if (faults.isEmpty()) "a run without a fault" else "the history $history") +
            ".\nThis is no finding about what the service writes: a pool that lives through the stops carries what earlier histories left in it, and a fault " +
            "that is played while it opens a connection can leave a place counted as in use.\nWhat to do, the most likely first: let kept take its " +
            "connection from the same DataSource as the service, so that what a new connection runs first is known before the first call and no fault is " +
            "played there; raise the limit of the pool in the configuration of the test, on Quarkus with quarkus.datasource.jdbc.max-size=1000; or " +
            "start the framework, with its pool, in ${plan.code.app}. If none of these helps, the service itself may not give a connection back" +
            if (faults.isEmpty()) "." else " after a failure: look for that in this history, run alone with $REPLAY_VARIABLE=\"$history\"."
    }

    /** The caller makes an answered [call] a second time, if that is the fault; whatever it is told, it has its answer. */
    private suspend fun repeat(call: WritePlan.Call<A>, begun: Arrival) {
        val now = Arrival(begun.event, begun.nth, ++position, false)
        offer(now, FaultKind.Again, FaultKind.AgainLater)
        when (faultAt(now, FaultKind.Again, FaultKind.AgainLater)) {
            FaultKind.Again -> {
                sayFault("The caller got the answer and asks once more")
                make(call)
            }
            FaultKind.AgainLater -> {
                val wait = maxOf(1.days, plan.keyLifetime?.takeIf { it.isFinite() } ?: Duration.ZERO)
                advance(wait + 1.seconds)
                sayFault("$wait pass, and the caller who got the answer asks once more")
                make(call)
            }
            else -> Unit
        }
    }

    /**
     * The time after the last call: recovery runs, and callers who got an exception try again, until nothing changes. Only
     * the end of that time says that a caller is never answered.
     */
    private suspend fun settle(open: MutableList<WritePlan.Call<A>>) {
        var before: List<String>? = null
        val rounds = mutableListOf<Round>()
        for (wait in listOf(Duration.ZERO, 10.minutes, 1.hours, 1.days, 7.days)) {
            rounds += Round(wait, steps.size)
            if (wait > Duration.ZERO) {
                say("$wait pass")
                advance(wait)
                endIfOver()
            }
            plan.recover?.let { make(it) }
            open.removeAll(open.filter { make(it) })
            val refused = open.map { "${it.name}: ${lastThrown[it.name]}" }
            if (writes.all { it.end != null } && pending.isEmpty() && (open.isEmpty() || refused == before && !stopsAtCommits)) return
            before = refused
        }
        if (stopsAtCommits) fold(rounds)
    }

    /** The calls and recoveries after [wait], from step number [from] on. */
    private class Round(val wait: Duration, val from: Int)

    /** Says in one step that the last of [rounds] went as the one before them did, when nothing took effect in them. */
    private fun fold(rounds: List<Round>) {
        val said = rounds.mapIndexed { index, round ->
            steps.subList(round.from, rounds.getOrNull(index + 1)?.from ?: steps.size)
                .filterNot { it == "${round.wait} pass" }.map { it.replace(commitNumber, "commit") }
        }
        val alike = rounds.drop(1 + said.zipWithNext().indexOfLast { (one, next) -> one != next } + 1)
        val from = alike.firstOrNull()?.from ?: return
        if (made.any { it.step > from } || broken.any { it.after > from }) return
        steps.subList(from, steps.size).clear()
        say("${alike.joinToString(", then ") { "${it.wait}" }} pass, and each time the same happens")
    }

    private sealed interface Outcome {
        class Returned(val value: Any?) : Outcome

        class Threw(val error: Throwable) : Outcome
    }

    private suspend fun outcomeOf(block: suspend () -> Any?): Outcome {
        hanging = false
        oldProcessUsed = false
        callThread = Thread.currentThread()
        val limit = if (virtualTime) 1.hours else 1.minutes
        var made: StoppedCall? = null
        val outcome = withTimeoutOrNull(limit) {
            coroutineScope {
                val answer = async(SecondAsk(::secondAsk), start = CoroutineStart.UNDISPATCHED) {
                    val call = StoppedCall(currentCoroutineContext().job).also { made = it }
                    if (this@WriteHistory::life.isInitialized) life.whenStopped(call::processStopped)
                    try {
                        Outcome.Returned(call.make(block))
                    } catch (e: Throwable) {
                        if (e is Exception) currentCoroutineContext().ensureActive()
                        Outcome.Threw(e)
                    } finally {
                        call.over()
                    }
                }
                try {
                    answer.await()
                } catch (ended: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    Outcome.Threw(ended)
                }
            }
        }
        made?.let(::sayWait)
        // A host may wrap the stop in an error of its own; the process is gone whatever it says.
        if (outcome is Outcome.Threw && !life.stopped && outcome.error !is ProcessStopped && isFatal(outcome.error)) throw outcome.error
        if (outcome != null) return outcome
        if (life.stopped && !hanging && misuse == null) return Outcome.Threw(IllegalStateException("The process stopped, and its code never ended."))
        if (hanging) {
            breaks(
                WriteRules.EVERY_CALL_ENDS,
                "\"$callName\" was still waiting after $limit",
                "The outside system did not answer and the application waits for it without a limit. Put a timeout around the outside call.",
            )
        } else if (broken.isEmpty()) {
            misuse = "\"$callName\" did not end within $limit. Waiting does not move the clock of the store; it moves on between " +
                "calls, so do not wait in a call until a lease ends: throw, or return, and let recover or the next call go on. If the " +
                "application works on threads of its own, such as Dispatchers.IO, run the test in runBlocking and not in runTest."
        }
        throw Over()
    }

    /**
     * Says that the search ended the wait of [call] for a process that had stopped on another thread, or could not. What the timer
     * of [call] noted decides, and not how long the call waited: that is measured with another clock than the one the timer reads.
     */
    private fun sayWait(call: StoppedCall) {
        val thread = call.elsewhere ?: return
        if (!call.ended) return
        // The name of the thread may differ from run to run, and a history that is kept has these steps in it.
        val waits = "\"$callName\" still waits for an answer: the process stopped on another thread than the one of the call"
        if (!call.wentOn) {
            say("$waits. Nobody answers it any more, so the search ends the wait")
        } else {
            // To the nearest second: a wait of 2.99 s is three seconds to the reader, and so to a test on a fast machine.
            val time = ((call.waited.inWholeMilliseconds + 500) / 1000).seconds
            say("$waits. The search could not end the wait")
            if (waitedInVain == null || time > waitedInVain!!.time) waitedInVain = WaitInVain(callName, time, thread)
        }
    }

    /** A broken rule ends nothing: the history goes on to show the others it breaks. */
    private fun endIfOver() {
        if (misuse != null) throw Over()
    }

    // ---- Events and faults ----

    /** The [nth] time [event] came; [sameAsBefore] when it is a stored change right after another one. */
    private class Arrival(val event: String, val nth: Int, val position: Int, val sameAsBefore: Boolean)

    private fun begin(name: String): Arrival {
        callName = name
        callNumber++
        if (name == cut?.call) repeats += callNumber
        changedNow = mutableSetOf()
        return arrive(name)
    }

    private fun arrive(event: String, change: Boolean = false): Arrival {
        val nth = (counts[event] ?: 0) + 1
        counts[event] = nth
        events += "$event#$nth"
        if (events.size > MAX_EVENTS && misuse == null) {
            misuse = "one history made more than $MAX_EVENTS store changes and outside calls. End the loop that makes them: waiting " +
                "does not move the clock of the store, so a loop that waits for a lease to end never ends."
        }
        return Arrival(event, nth, ++position, change && afterChange).also { afterChange = change }
    }

    private fun offer(at: Arrival, vararg kinds: FaultKind) {
        for (kind in kinds) {
            if (plan.effectsOnly && kind.ofEffects == null) continue
            candidates += Candidate(PlannedFault(kind, at.event, at.nth), at.position, at.sameAsBefore && kind == FaultKind.StopBefore)
        }
    }

    private fun faultAt(at: Arrival, vararg kinds: FaultKind): FaultKind? =
        faults.firstOrNull { it !in fired && it.event == at.event && it.nth == at.nth && it.kind in kinds }
            ?.also { fired[it] = at.position }?.kind

    /** The moments the clock can pass from here, each with what it ends. */
    private fun deadlines(): Map<FaultKind, Instant> {
        val now = clock.instant()
        val leases = writes.filter { it.end == null }.mapNotNull { it.lease }
        // A key that is kept for ever has no moment at which it is forgotten.
        val keys = plan.keyLifetime?.takeIf { it.isFinite() }?.let { life -> lastEffect.values.map { it.plus(life.toJavaDuration()) } }.orEmpty()
        return listOf(FaultKind.LeaseOver to leases, FaultKind.ApprovalOver to expiries.values, FaultKind.KeyOver to keys)
            .mapNotNull { (kind, ends) -> ends.maxOrNull()?.takeIf { it >= now }?.let { kind to it } }
            .toMap()
    }

    private fun offerClock(at: Arrival, ends: Map<FaultKind, Instant> = deadlines()) = offer(at, *ends.keys.toTypedArray())

    private fun moveClock(at: Arrival, ends: Map<FaultKind, Instant> = deadlines()) {
        val kind = faultAt(at, *ends.keys.toTypedArray()) ?: return
        val passed = java.time.Duration.between(clock.instant(), ends.getValue(kind)).toKotlinDuration() + 1.seconds
        val what = when (kind) {
            FaultKind.LeaseOver -> "the lease of the started write is over"
            FaultKind.ApprovalOver -> "the approval has expired"
            else -> "the outside system has forgotten the idempotency keys"
        }
        sayFault("$passed pass: $what")
        advance(passed)
    }

    /** Moves the clock on by [time]; an outside call that was still in flight takes effect on the way, at its own time. */
    private fun advance(time: Duration) {
        val end = clock.instant().plus(time.toJavaDuration())
        val landing = pending.filter { it.landsAt <= end }.sortedBy { it.landsAt }
        pending.removeAll(landing)
        for (late in landing) {
            clock.set(late.landsAt)
            say("Meanwhile the outside system carries out the earlier call with key \"${late.key}\"")
            takeEffect(late.key, late.answer, late.from)
        }
        clock.set(end)
    }

    // ---- The model ----

    /**
     * The call that a scripted model makes again for [request] of run [runId], if that is the fault: one of the reply before,
     * whose write is stored as completed and whose result is in the request. Each such call is a `model` event. While a write
     * of the run has no stored end there is none: that write is what the turn has to report. Nor is there one once keyLifetime
     * is over since the write began: the fault is a model that asks again at once.
     */
    private fun secondAsk(runId: String?, request: ModelRequest): ToolCall? = synchronized(lock) {
        val at = request.messages.indexOfLast { it is Message.Assistant }
        val reply = request.messages.getOrNull(at) as? Message.Assistant ?: return null
        if (life.stopped || misuse != null || SecondAsk.isIn(reply) || writes.any { it.runId == runId && it.end == null }) return null
        val answered = request.messages.drop(at).filterIsInstance<Message.ToolOutput>().map { it.toolCallId }
        val offered = request.tools.map { it.name }
        val lifetime = plan.keyLifetime?.takeIf { it.isFinite() }?.toJavaDuration()
        for ((index, call) in reply.toolCalls.withIndex()) {
            if (call.id !in answered || call.name !in offered) continue
            val write = writeOf(call, runId, "tool-call:${request.step - 1}:$index") ?: continue
            if (write.end != "completed") continue
            if (lifetime != null && write.at.plus(lifetime) < clock.instant()) continue
            val now = Arrival("model", ++modelAsks, ++position, false)
            events += "model#${now.nth}"
            offer(now, FaultKind.AskedAgain)
            secondAsks[candidates.last().fault] = write.runId to write.step.id
            if (faultAt(now, FaultKind.AskedAgain) == null) continue
            askedAgain[runId to "tool-call:${request.step}:0"] = write
            sayFault("The model has the result and asks for \"${call.name}\" once more, with the same arguments")
            return SecondAsk.again(call)
        }
        null
    }

    /** The last write that [call] started, by its arguments or, when an approver changed them, by its place in the run. */
    private fun writeOf(call: ToolCall, runId: String?, step: String): Write? {
        val hash = canonicalArgumentsHash(call.arguments)
        return writes.lastOrNull {
            it.work.tool && it.work.name == call.name && (it.work.arguments == hash || it.runId == runId && it.step.id == step)
        }
    }

    // ---- The store ----

    override fun due(change: StoreChange): FaultyStore.Effect? = synchronized(lock) {
        if (change.point == StorePoint.RunEvent) return if (storeDown) FaultyStore.Effect.Fail(null) else null
        val at = arrive(change.point.name, change = true)
        if (misuse != null) return FaultyStore.Effect.StopBefore
        if (storeDown) return FaultyStore.Effect.Fail(null)
        if (change.point == StorePoint.StepStart || change.point == StorePoint.StepEnd || change.point == StorePoint.ApprovalDecision) {
            // The model asks again at once, see [secondAsk], so the write it asks for starts while the key is known.
            val atOnce = change.point == StorePoint.StepStart && change.step?.let { (change.runId to it.id) in askedAgain } == true
            val ends = if (atOnce) deadlines() - FaultKind.KeyOver else deadlines()
            offerClock(at, ends)
            moveClock(at, ends)
        }
        offer(at, FaultKind.StopBefore, FaultKind.StopAfter, FaultKind.StoreDown)
        when (faultAt(at, FaultKind.StopBefore, FaultKind.StopAfter, FaultKind.StoreDown)) {
            FaultKind.StopBefore -> {
                stops("The process stops just before ${named(change)} is stored")
                FaultyStore.Effect.StopBefore
            }
            FaultKind.StopAfter -> {
                stoppingAfter = change
                FaultyStore.Effect.StopAfter
            }
            FaultKind.StoreDown -> {
                storeDown = true
                sayFault("The store loses its connection before ${named(change)} is stored, and takes no change until this call ends")
                FaultyStore.Effect.Fail(null)
            }
            else -> null
        }
    }

    override fun stored(change: StoreChange): Unit = synchronized(lock) {
        val run = runs.getOrPut(change.runId) {
            Run(change.runId, RunPlace(callName, 1 + runs.values.count { it.place.call == callName }), callNumber)
        }
        changedNow += change.runId
        workedOn.getOrPut(callName) { mutableSetOf() } += change.runId
        val step = change.step
        when (change.point) {
            StorePoint.StepStart -> if (step != null) {
                expiries -= step
                val write = Write(
                    run, step, callName, callNumber, clock.instant(), change.until, workOf(step, change.intent), firstAsk = askedAgain[change.runId to step.id],
                )
                writes += write
                asked += run.place to step.id
                say("The start of $write is stored")
            }
            StorePoint.StepEnd -> if (step != null) {
                say("${named(change)} is stored".replaceFirstChar(Char::uppercase))
                writes.lastOrNull { it.runId == change.runId && it.step == step }?.let { ended(it, change.detail.orEmpty()) }
            }
            StorePoint.ApprovalRequest -> if (step != null) {
                change.until?.let { expiries[step] = it }
                asked += run.place to step.id
                say("Run \"${change.runId}\" stores a request for a person's approval of step \"${step.id}\"")
            }
            StorePoint.ApprovalDecision, StorePoint.RunFinish ->
                say("${named(change)} is stored".replaceFirstChar(Char::uppercase))
            StorePoint.RunSave, StorePoint.RunEvent -> Unit
        }
        if (stoppingAfter === change) stops("The process stops right after ${named(change)} is stored")
    }

    private fun named(change: StoreChange): String = when (change.point) {
        StorePoint.RunSave -> "the state of run \"${change.runId}\""
        StorePoint.RunFinish -> "the finish of run \"${change.runId}\""
        StorePoint.StepStart -> "the start of step \"${change.step?.id}\" of run \"${change.runId}\""
        StorePoint.StepEnd -> "the end of step \"${change.step?.id}\" of run \"${change.runId}\", ${change.detail},"
        StorePoint.ApprovalRequest -> "the request for approval of step \"${change.step?.id}\""
        StorePoint.ApprovalDecision -> "the person's decision, ${change.detail},"
        StorePoint.RunEvent -> "an event"
    }

    private fun stops(sentence: String, cuts: Boolean = true) {
        stopSaid = true
        if (!work[callName].isNullOrEmpty()) doneAtStop = true
        if (cuts) cutsCall()
        sayFault(sentence)
    }

    /** Notes that the call which is made now does not get to its end, or not as usual. */
    private fun cutsCall() {
        if (cut != null || callName == START_UP || callName == plan.recover?.name) return
        val stored = commitWork.filter { it.callNumber == callNumber && it.stored }.map { it.number }.toSet()
        cut = Cut(callName, callNumber, stored, first = fired.size == 1)
    }

    /** What the call that was cut changed when it was made again; null when it was not. */
    private fun changedByRepeat(): String? {
        val cut = cut?.takeIf { repeats.isNotEmpty() } ?: return null
        return changedByRepeat(cut.call, repeats.size, ofRepeats(), storedBefore(cut), made.count { !it.row && it.from.sentIn in repeats })
    }

    private fun ofRepeats(): List<CommitWork> = commitWork.filter { it.callNumber in repeats && it.stored }

    private fun storedBefore(cut: Cut): List<CommitWork> = commitWork.filter { it.callNumber == cut.callNumber && it.number in cut.stored }

    private fun ended(write: Write, end: String) {
        write.end = end
        if (end == "failed" && write.effects > 0) failedButHappened(write)
        if (end == "completed" && write.keys.isNotEmpty() && write.keys.none { it in system.effects } && pending.none { it.key in write.keys }) {
            breaks(
                WriteRules.COMPLETED_TOOK_EFFECT,
                "$write is stored as completed, and the outside system made no effect for ${quoted(write.keys)}",
                "Store a write as completed only on the outside system's own answer: the one act(key) returned, or what find(key) says now.",
                rank = 1,
            )
        }
    }

    // ---- The outside system ----

    private sealed interface Reply {
        class Text(val text: String) : Reply

        class Broke(val error: IOException) : Reply

        class Stops(val where: String) : Reply

        object Never : Reply
    }

    override suspend fun act(key: String, answer: String): String {
        if (plan.effectsOnly) return outsideCall(key).let { call -> (if (call.again == null) answer else system.firstAnswer(key)!!).also(call::made) }
        return when (val reply = replyTo(key, answer)) {
            is Reply.Text -> reply.text
            is Reply.Broke -> throw reply.error
            is Reply.Stops -> life.stopNow(reply.where)
            Reply.Never -> awaitCancellation()
        }
    }

    /** The process as the error of a stop names it to the code that gets it. */
    private val thisProcess = if (plan.effectsOnly) "The process" else "The process of this FaultyStore"

    override fun outsideCall(key: String): OutsideCall {
        val call = synchronized(lock) {
            life.checkAlive()
            val at = arrive("act", change = true)
            offer(at, FaultKind.StopBefore, FaultKind.StopAfter, FaultKind.Lost)
            val write = runningWrite()
            write?.keys?.add(key)
            val fault = if (misuse == null) faultAt(at, FaultKind.StopBefore, FaultKind.StopAfter, FaultKind.Lost) else null
            if (misuse == null && fault != FaultKind.StopBefore) say("The outside system gets a call with key \"$key\"")
            Wrapped(key, originOf(write), fault)
        }
        if (misuse != null) life.stopNow("This history was given up")
        if (call.fault == FaultKind.StopBefore) {
            synchronized(lock) {
                if (stopsAtCommits) stopsMade += "just before the call with key \"$key\""
                stops("The process stops just before it calls the outside system with key \"$key\"")
            }
            life.stopNow("$thisProcess stopped before a call to the outside system")
        }
        return call
    }

    /** A call under [key] that the code of the test carries out, with what goes wrong after it. */
    private inner class Wrapped(private val key: String, private val from: Origin, val fault: FaultKind?) : OutsideCall {
        override val again: OutsideCall.Again? = if (remembers(key)) OutsideCall.Again(given[key]) else null

        override fun made(value: Any?) {
            synchronized(lock) {
                life.checkAlive()
                if (again == null) given[key] = value
                val before = system.effects.size
                takeEffect(key, value.toString(), from)
                if (system.effects.size > before) did(listOf(Done(OUTSIDE_CALL, OUTSIDE_CALL)))
                if (fault == FaultKind.StopAfter) {
                    if (stopsAtCommits) stopsMade += "right after the call with key \"$key\""
                    stops("The process stops right after that call, before it does anything with the answer")
                } else if (fault == FaultKind.Lost) {
                    answersLost += key
                    sayFault("Its answer is lost: the application sees an IOException")
                }
            }
            if (fault == FaultKind.StopAfter) life.stopNow("$thisProcess stopped after a call to the outside system")
            if (fault == FaultKind.Lost) throw IOException("The connection dropped before the answer came.")
        }

        override fun refused(error: Throwable) {
            if (!life.stopped) synchronized(lock) { say("The call throws ${thrown(error)}, so it is counted as no effect") }
        }
    }

    private fun originOf(write: Write?): Origin =
        if (write == null) Origin(null, callName, callNumber, callNumber) else Origin(write, write.run.place.call, write.run.callNumber, callNumber)

    /** Whether the outside system still drops a second call under [key]. */
    private fun remembers(key: String): Boolean = system.firstAnswer(key) != null &&
        plan.keyLifetime?.let { life -> lastEffect[key]?.let { !life.isFinite() || clock.instant() <= it.plus(life.toJavaDuration()) } } == true

    private fun replyTo(key: String, answer: String): Reply = synchronized(lock) {
        life.checkAlive()
        val at = arrive("act")
        if (misuse != null) return Reply.Stops("This history was given up")
        val write = runningWrite()
        write?.keys?.add(key)
        val from = originOf(write)
        offer(at, FaultKind.Lost, FaultKind.Unsent, FaultKind.Late, FaultKind.StopInFlight)
        if (virtualTime) offer(at, FaultKind.Hang)
        val call = "The outside system gets a call with key \"$key\""
        when (faultAt(at, FaultKind.Lost, FaultKind.Unsent, FaultKind.Late, FaultKind.StopInFlight, FaultKind.Hang)) {
            FaultKind.Lost -> {
                say(call)
                takeEffect(key, answer, from)
                sayFault("Its answer is lost: the application sees an IOException")
                Reply.Broke(IOException("The connection dropped before the answer came."))
            }
            FaultKind.Unsent -> {
                sayFault("A call to the outside system with key \"$key\" fails and never arrives: the application sees an IOException")
                Reply.Broke(IOException("The connection could not be made."))
            }
            FaultKind.Late -> {
                sayFault("$call. The connection breaks, the application sees an IOException, and the outside system goes on working")
                landLater(key, answer, from)
                Reply.Broke(IOException("The connection dropped before the answer came."))
            }
            FaultKind.Hang -> {
                sayFault("$call and does not answer; it goes on working")
                landLater(key, answer, from)
                hanging = true
                Reply.Never
            }
            FaultKind.StopInFlight -> {
                stops("$call. The process stops while it waits, and the outside system goes on working")
                landLater(key, answer, from)
                Reply.Stops("The process of this FaultyStore stopped while the outside system worked on key \"$key\"")
            }
            else -> {
                say(call)
                Reply.Text(takeEffect(key, answer, from))
            }
        }
    }

    override fun find(key: String): String? = synchronized(lock) {
        life.checkAlive()
        val at = arrive("find")
        if (misuse != null) life.stopNow("This history was given up")
        offer(at, FaultKind.FindDown)
        if (faultAt(at, FaultKind.FindDown) != null) {
            sayFault("The application asks the outside system about key \"$key\", and the question fails with an IOException")
            throw IOException("The connection could not be made.")
        }
        val answer = system.firstAnswer(key)
        if (answer == null && pending.any { it.key == key }) askedTooEarly += key
        say("The application asks the outside system about key \"$key\": ${answer?.let { "\"$it\"" } ?: "not found"}")
        answer
    }

    override val commits: CommitWatch get() = this

    override val running: ProcessLife get() = life

    override fun stopsAtEveryCommit() {
        stopsAtCommits = true
        gotDatabase = true
    }

    /** The commit runs without the lock: it can wait for another connection of the application, whose commit needs the lock. */
    override fun stopPoint(work: SqlWork, database: String?, carryOut: () -> List<String>) {
        val (commit, noted, fault) = synchronized(lock) {
            life.checkAlive()
            val at = arrive(PlannedFault.COMMIT, change = true)
            if (misuse != null) life.stopNow("This history was given up")
            // The answer to a commit that changed nothing tells nothing: to lose it is the same as a commit that did not arrive.
            if (work.changes.isEmpty()) offer(at, FaultKind.StopBefore, FaultKind.StopAfter, FaultKind.Unsent) else offer(at, *atCommit)
            val commit = Commit("${PlannedFault.COMMIT}#${at.nth}", database, work)
            commitsMade[commit.number] = "$commit"
            val made = CommitWork(commit.number, database, callName.takeIf { it != START_UP }, callNumber, work)
            commitWork += made
            Triple(commit, made, faultAt(at, *atCommit))
        }
        if (fault == FaultKind.StopBefore) {
            synchronized(lock) {
                stopsMade += "just before $commit"
                stops("The process stops just before $commit, and what it had not committed is rolled back")
            }
            life.stopNow("$thisProcess stopped before a commit in the application's database")
        }
        if (fault == FaultKind.Unsent) {
            synchronized(lock) {
                sayFault("The connection breaks before $commit arrives, which rolls it back: the application sees an SQLException, and the process goes on")
                breaksAt("The connection broke before $commit arrived", arrived = false)
            }
            throw brokenConnection()
        }
        val keys = try {
            carryOut()
        } catch (refused: SQLException) {
            synchronized(lock) { sayRefused("$commit", refused) }
            throw refused
        }
        synchronized(lock) {
            commitsMade[commit.number] = "$commit"
            noted.stored = true
            did(work.changes.map { Done(it, "$commit") })
            say("The database carries out $commit" + if (keys.isEmpty()) "" else ", which adds ${quoted(keys)}")
            val write = runningWrite()
            keys.forEach { rowTakesEffect(it, write) }
            if (fault == FaultKind.StopAfter) {
                stopsMade += "right after $commit"
                stops("The process stops right after ${commit.number}")
            } else if (fault == FaultKind.Lost) {
                sayFault("The answer to ${commit.number} is lost: the application sees an SQLException, and the process goes on")
                breaksAt("The answer to $commit was lost", arrived = work.changes.isNotEmpty())
            }
        }
        if (fault == FaultKind.StopAfter) life.stopNow("$thisProcess stopped after a commit in the application's database")
        if (fault == FaultKind.Lost) throw brokenConnection()
    }

    /** Notes that the connection broke at a commit, with [what] became of it; [arrived] when it had changed something by then. */
    private fun breaksAt(what: String, arrived: Boolean) {
        commitsBroken += what
        if (brokeAt.putIfAbsent(callNumber, steps.size) != null) brokeAgainIn = callNumber
        if (arrived) answerLostIn = callNumber else notArrivedIn = callNumber
        if (callName == plan.recover?.name) excused = true
        if (!work[callName].isNullOrEmpty()) doneAtStop = true
        cutsCall()
        refusals += CONNECTION_BROKE.take(QUOTED)
    }

    override fun refused(sql: String?, error: SQLException): Unit = synchronized(lock) {
        sayRefused(sql?.let { changesIn(it).joinToString().ifEmpty { "a statement that reads" } } ?: "a statement", error)
    }

    override fun opened(database: Any): OpenedConnections.Opened = connections.open(database)

    override fun setsUp(work: SqlWork): Unit = synchronized(lock) {
        setUps += "$work"
        setUpChanges += work.changes
    }

    private fun sayRefused(what: String, error: SQLException) {
        error.message?.lineSequence()?.map { it.trim() }?.firstOrNull { it.isNotEmpty() }?.let { refusals += it.take(QUOTED) }
        say("The database refuses $what: ${thrown(error)}")
    }

    /** Notes [done] as work of the call that is made now. */
    private fun did(done: List<Done>) {
        work.getOrPut(callName) { mutableListOf() } += done
    }

    override fun commit(keys: List<String>, carryOut: () -> Unit): Unit = synchronized(lock) {
        life.checkAlive()
        val at = arrive("commit")
        if (misuse != null) life.stopNow("This history was given up")
        val write = runningWrite()
        val what = "the transaction with ${quoted(keys)}"
        fun carriedOut() {
            carryOut()
            say("The application's database commits $what")
            keys.forEach { rowTakesEffect(it, write) }
        }
        offer(at, FaultKind.Lost, FaultKind.Unsent, FaultKind.StopBefore, FaultKind.StopAfter)
        when (faultAt(at, FaultKind.Lost, FaultKind.Unsent, FaultKind.StopBefore, FaultKind.StopAfter)) {
            FaultKind.Lost -> {
                carriedOut()
                sayFault("The answer to the commit is lost: the application sees an SQLException")
                throw SQLException("The connection dropped before the answer to the commit came.", "08007")
            }
            FaultKind.Unsent -> {
                sayFault("The connection to the application's database breaks before $what is committed, which rolls it back: the application sees an SQLException")
                throw SQLException("The connection dropped before the commit was sent.", "08006")
            }
            FaultKind.StopBefore -> {
                stops("The process stops just before the application's database commits $what, which rolls it back")
                life.stopNow("$thisProcess stopped before a commit in the application's database")
            }
            FaultKind.StopAfter -> {
                carriedOut()
                stops("The process stops right after that commit")
                life.stopNow("$thisProcess stopped after a commit in the application's database")
            }
            else -> carriedOut()
        }
    }

    /** A committed row with [key], made by [write] when a handler did it: no database drops the second one by its key. */
    private fun rowTakesEffect(key: String, write: Write?) {
        system.effect(key, "committed")
        if (write == null) {
            effectsOutsideWrites++
        } else {
            write.effects++
            write.keys += key
        }
        made += Made(key, system.calls.size, steps.size, originOf(write), row = true)
        val times = system.effects.count { it == key }
        if (times > 1) {
            breaks(
                WriteRules.KEY_ONCE,
                "a row with key \"$key\" was committed $times times" + if (write == null) "" else ", at last by $write",
                inOneTransaction(which = true)?.let { "$it " }.orEmpty() +
                    (if (commitsBroken.isEmpty()) "" else "$READ_AGAIN ") +
                    "The change was made again after a commit that had gone through, which an exception or a stop hid. Record it in the same " +
                    "transaction as the change, and look there first: transactionStep of kait-store-jdbc does both. A unique constraint on " +
                    "the key refuses the second row too." + otherCallHint(),
                rank = 0,
            )
        }
        if (write?.end == "failed") failedButHappened(write)
    }

    /** The write whose handler makes the outside call that comes now: one this call started and that has made none yet. */
    private fun runningWrite(): Write? {
        val here = writes.filter { it.callNumber == callNumber && it.end == null }
        return here.singleOrNull { it.keys.isEmpty() } ?: here.singleOrNull()
    }

    private fun landLater(key: String, answer: String, from: Origin) {
        val left = from.write?.lease?.let { java.time.Duration.between(clock.instant(), it).toKotlinDuration() / 2 } ?: LATE_AFTER
        val wait = if (left > Duration.ZERO) minOf(left, LATE_AFTER) else LATE_AFTER
        pending += Pending(key, answer, from, clock.instant().plus(wait.toJavaDuration()))
    }

    private fun takeEffect(key: String, answer: String, from: Origin): String {
        val write = from.write
        val now = clock.instant()
        val first = system.firstAnswer(key)
        if (first != null && remembers(key)) {
            say("It knows the key and answers as before: no new effect")
            return first
        }
        system.effect(key, answer)
        lastEffect[key] = now
        if (write == null) effectsOutsideWrites++ else write.effects++
        val times = system.effects.count { it == key }
        say("The write with key \"$key\" takes effect" + if (times > 1) ", for the ${if (times == 2) "second" else "${times}th"} time" else "")
        made += Made(key, system.calls.size, steps.size, from)
        val sameKeyAsked = write != null && write.effects == 1 && key in write.firstAsk?.keys.orEmpty()
        if (times > 1 && sameKeyAsked && plan.keyLifetime == null) {
            lifetimeIsUnsaid(write!!.work.name, key)
        } else if (times > 1) {
            breaks(
                WriteRules.KEY_ONCE,
                "key \"$key\" took effect $times times" + if (write == null) "" else ", at last by $write",
                if (sameKeyAsked) {
                    "The model asked for this write twice, and the key was the same both times, as it should be. The outside system had forgotten " +
                        "the key by then: refuse a second call that comes so late in the allow check of the tool."
                } else if (plan.effectsOnly) {
                    CALLED_AGAIN + if (plan.keyLifetime == null) " If the real system drops a repeated key, say for how long: ${plan.code.keyLifetime}." else ""
                } else {
                    (if (key in askedTooEarly) TOO_EARLY else "The write was sent again although its first call may have gone through. Before a second " +
                        "attempt ask the outside system about the key, once the lease of the first is over.") +
                        (if (plan.keyLifetime == null) " If the real system drops a repeated key, say for how long: keyLifetime = 24.hours." else "") +
                        (if (write == null) " If it is a row in the application's own database, which a rollback takes back, count it with system.database(...)." else "") +
                        otherCallHint()
                },
                rank = 0,
            )
        }
        if (write?.end == "failed") failedButHappened(write)
        return answer
    }

    /** Ends the history: only what the test leaves out decides whether the second ask of [tool] under [key] writes again. */
    private fun lifetimeIsUnsaid(tool: String, key: String) {
        if (broken.isNotEmpty() || misuse != null) return
        lifetimeUnsaid = true
        misuse = "the model asked for \"$tool\" once more, as a model may, and the key was the same both times, \"$key\". The search cannot tell " +
            "whether the outside system still drops the repeated key. Pass for how long it does, such as keyLifetime = 24.hours, or " +
            "keyLifetime = Duration.INFINITE when it keeps a key for ever. If it drops none, refuse the second call in the allow check of \"$tool\"."
    }

    private fun failedButHappened(write: Write) = breaks(
        WriteRules.FAILED_TOOK_NO_EFFECT,
        "$write is stored as failed, and ${quoted(write.keys)} took effect",
        if (write.keys.any { it in askedTooEarly }) {
            TOO_EARLY
        } else {
            "An exception from the outside call does not say that nothing happened. Let it pass through the handler, so the write stays " +
                "started, and settle it by what the outside system says about the key. Throw a ToolException only for a refusal."
        },
        rank = 1,
    )

    // ---- What the caller is told, and the end ----

    /**
     * Whether an answer of [call] that is as usual tells its caller "done" of [write], which has no stored end. Not when
     * the usual answer was given while a run waited for a person, as it says that the work is not over; and not when this
     * call left the run of [write] alone and made the writes of a run it started itself, as the answer is about those.
     */
    private fun saysDone(usual: Answer, write: Write): Boolean = usual.writesEnded && !usual.paused &&
        (write.runId in changedNow || writes.none { it.end != null && it.run.callNumber == callNumber })

    /** Whether a run that [call] worked on waits for a person's approval. */
    private suspend fun waitsForPerson(call: String): Boolean =
        workedOn[call].orEmpty().any { storage?.loadRun(it)?.run?.status == RunStatus.Waiting }

    /**
     * Whether stops, at commits and after answers, and connections that broke at a commit are all that went wrong. Then nothing
     * excuses another answer: the service has its own database to look at.
     */
    private fun onlyCut(): Boolean = fired.isNotEmpty() && stopsMade.size + commitsBroken.size == fired.size

    /** The rule that another answer breaks then. */
    private val cutRule: String get() = if (commitsBroken.isEmpty()) WriteRules.STOP_CHANGES_NO_ANSWER else WriteRules.FAILED_COMMIT_MISLEADS_NOBODY

    private val withoutIt: String get() = if (commitsBroken.isEmpty()) "Without a stop" else "Without a fault"

    private fun stopsSaid(): String = "The process stopped ${stopsMade.joinToString(" and ")}"

    /** What the calls do without a fault. */
    private fun usualWork(): List<Done> = clean?.work.orEmpty().filterKeys { it != START_UP }.values.flatten()

    private fun shown(done: List<Done>): String = done.map { it.shown }.distinct().joinToString(" and ")

    /** What of [usual], which the calls do without a stop, nothing has done in this history. */
    private fun undone(usual: List<Done>): List<Done> {
        val here = work.filterKeys { it != START_UP }.values.flatten().map { it.change }.toMutableList()
        return usual.filterNot { here.remove(it.change) || it.change in setUpChanges }
    }

    /**
     * What to do first when the call was cut between two of its own commits, up to the place where a report says which. Null when
     * it was not, and when one transaction cannot hold all of it: a call to the outside system is part of the work, or another
     * database. The commits of the history without a fault say what the call does; up to the first fault both have the same ones.
     */
    private fun inOneTransaction(which: Boolean): String? {
        val cut = cut?.takeIf { it.first } ?: return null
        if (clean?.work?.get(cut.call).orEmpty().any { it.change == OUTSIDE_CALL }) return null
        val commits = clean?.commitWork.orEmpty().filter { it.call == cut.call && it.work.changedRows && !it.work.onlyKait }
        val (stored, missing) = commits.partition { it.number in cut.stored }
        if (stored.isEmpty() || missing.isEmpty() || commits.distinctBy { it.database }.size > 1) return null
        val before = stored.flatMap { it.work.changes }.distinct()
        val after = missing.flatMap { it.work.changes }.distinct().joinToString(" and ") { if (it in before) "another $it" else it }
        return "Make all changes of \"${cut.call}\" in one transaction, with one commit. They belong to one call, and it was cut between two commits" +
            if (which) ": ${stored.joinToString(" and ") { "${it.number} (${it.work})" }} was stored, and $after was not. A repeat then finds all of the work or none of it." else "."
    }

    /** What to do about a repeat that made a change again which the call had stored when it was cut; null when none did. */
    private fun lookFirst(): String? =
        cut?.let { committedAgain(ofRepeats(), storedBefore(it)) }?.ifEmpty { null }?.let { "$DONE_AND_NOT_KNOWN ${whereToFindIt(it)}" }

    /** Where a repeat can see that the changes [done] were made: in the row that was written, unless one was deleted or no row was. */
    private fun whereToFindIt(done: List<String>): String = when {
        done.any { it.startsWith("DELETE FROM ") } ->
            "Store what was done where the repeat finds it, such as a status in place of a deleted row, in the same transaction as the change, and answer from there."
        done.any(rowWritten::containsMatchIn) ->
            "The row it wrote is the record: look for it before writing again, by the values that each repeat sends, and answer from it. " +
                (if (done.none { it.startsWith("INSERT INTO ") }) "" else "When the call takes no id of the request, these are the values of the row " +
                    "itself: a unique constraint on them refuses a second row, and also a second request that is meant, so decide whether there can be one. ") +
                "When that row does not show that the work was done, store that in the same transaction."
        else -> "Store what was done where the repeat finds it, in the same transaction as the change, and answer from there."
    }

    /**
     * What to do about a call that a stop or a broken connection made answer something else, or refuse. What was committed
     * decides: nothing before it, or by now all that the calls up to [last] do without a fault, or only a part of it, such as a mark.
     * [call] is the one that answered otherwise or was refused.
     */
    private fun whatWasLost(call: String, last: String, refused: Boolean, error: Throwable? = null): String {
        val usual = plan.calls.map { it.name }.takeWhile { it != last }.plus(last).flatMap { clean?.work?.get(it).orEmpty() }
        val undone = undone(usual)
        val done = usual - undone.toSet()
        val part = done.filterNot { isDefinition(it.change) }.ifEmpty { done }
        val missing = undone.map { if (part.any { done -> done.change == it.change }) "another ${it.change}" else it.change }.distinct().joinToString(" and ")
        val broke = commitsBroken.isNotEmpty()
        val itself = !refused && answerLostIn == callNumber
        var together: String? = null
        val cut = when {
            !broke && stopsMade.all { it.startsWith(AFTER_ANSWER) } -> null
            broke && generateSequence(error) { it.cause }.take(10).any { it.message == CONNECTION_CLOSED } ->
                "The service goes on with the connection that broke. Take a new one for each piece of work, from a pool that drops a broken one."
            hidFailure && undone.isNotEmpty() ->
                "A call answered as if all was done, although its commit had failed and never arrived. Still missing: $missing. Something kept the exception to " +
                    "itself, such as a catch block. Let it pass, or make the change again on a new connection before the call answers."
            !doneAtStop && broke ->
                "Nothing that the call does was committed when the connection broke, and still a repeat did not go as the first call does. Look for what the " +
                    "failed commit left in the process: the broken connection, which was never closed, a transaction that is still open on the thread, or a " +
                    "note in memory that the work has begun."
            !doneAtStop ->
                "Nothing that the call does was committed when the process stopped, and still a repeat did not go as the first call does. Look for what " +
                    "outlived the stop: a static field, a file, an object of kept that is no database, or a system that no actBlocking wraps."
            undone.isEmpty() && itself -> null
            undone.isEmpty() -> {
                together = inOneTransaction(which = true)
                (if (together == null) "$DONE_AND_NOT_KNOWN " else "") +
                    whereToFindIt(clean?.work?.get(call).orEmpty().ifEmpty { usual }.map { it.change }) +
                    if (together == null) "" else " If something outside the database comes between the commits, wrap it in actBlocking, so that the search sees it."
            }
            else -> {
                together = inOneTransaction(which = false)
                val both = if (together == null) "Commit both in one transaction" else null
                "The work is not done. Only a part of it was committed: ${shown(part)}. Still missing: $missing. " + if (itself) {
                    "${both?.let { "$it, or go" } ?: "Or go"} on with the rest."
                } else {
                    "The first part, which may be no more than a mark that the work has begun, ${if (refused) "refuses" else "turns away"} the repeat. " +
                        both?.let { "$it. " }.orEmpty() + "If something outside the database comes between them, let the start of the application or a time " +
                        "limit take the mark back: a stop cuts off the catch block that would" + if (broke) ", and a broken connection stops it from doing so." else "."
                }
            }
        }
        val answered = "What the answer said was only in the memory of the stopped process. Store it in the database before the call answers, and read it from there."
        return listOfNotNull(
            together,
            READ_AGAIN.takeIf { answerLostIn > 0 },
            cut,
            answered.takeIf { stopsMade.any { it.startsWith(AFTER_ANSWER) } },
        ).joinToString(" ")
    }

    /**
     * Compares the first answer of a call after a stop, or after a connection broke at a commit, with the one it gives without.
     * A call whose own commit did not arrive may say that it failed, and one that lost its connection twice that it does not know.
     * What later calls are told follows from that, as it does from a call that is refused so far.
     */
    private fun checkTold(call: String, answer: Answer) {
        val usual = clean?.answers?.get(call) ?: return
        if (notArrivedIn == callNumber || brokeAgainIn == callNumber) {
            if (call in unsteady || !plan.isSame(call, usual, answer)) excused = true else if (notArrivedIn == callNumber) hidFailure = true
        }
        if (commitsBroken.isNotEmpty() && plan.calls.any { it.name != call && lastThrown[it.name] != null }) return
        if (excused || !onlyCut() || call in answers || call in unsteady || usual.said == answer.said) return
        if (plan.isSame(call, usual, answer)) {
            calledTheSame += call
            return
        }
        toldOtherwise[call] = answer.text
        if (answerLostIn == callNumber) toldWhereItBroke = true
        breaks(
            cutRule,
            "After that \"$call\" was told ${brief(answer.said, LONG)}. $withoutIt it is told ${brief(usual.said, LONG)}",
            whatWasLost(call, call, refused = false),
            rank = 1,
            hidden = hiddenCommit(call, answer.said),
        )
    }

    /**
     * Adds to the finding how the test accepts it, when what callers were told is all that a stop changed: both answers may be true.
     * They are not when the work was not done, nor when an answer passes on what the database said as it refused the repeat. And
     * a call that only deletes leaves nothing by which a repeat could know that it was done.
     */
    private fun sayHowToAccept() {
        val only = broken.singleOrNull() ?: return
        if (toldOtherwise.isEmpty() || system.effects.sorted() != clean?.effects?.sorted()) return
        val partly = undone(usualWork()).isNotEmpty()
        if (partly && !toldWhereItBroke || toldOtherwise.values.any { told -> refusals.any { it in told } }) return
        val deletes = toldOtherwise.keys.any { call -> clean?.work?.get(call).orEmpty().let { done -> done.isNotEmpty() && done.all { it.change.startsWith("DELETE FROM ") } } }
        if (deletes && !toldWhereItBroke) return
        val condition = if (toldWhereItBroke) {
            "Only if that answer is true although ${if (partly) "a part of " else ""}the change was stored, because it says no more than that the outcome is " +
                "not known, or because the service took the change back, say so in the scenario: "
        } else {
            "Only if both answers are true, say so in the scenario, and the search takes them for the same: "
        }
        only.accept = condition + toldOtherwise.entries.joinToString(" and ") { (call, repeat) -> plan.code.sameAnswer(call, repeat) }
    }

    /** The calls that are still [open] at the end were refused each time, although all that went wrong is a stop or a broken connection. */
    private fun checkAnswered(open: List<WritePlan.Call<A>>) {
        if (!onlyCut()) {
            if (plan.effectsOnly) checkRefused(open)
            return
        }
        for (call in open) {
            val error = lastThrown[call.name] ?: continue
            breaks(
                cutRule,
                "After that \"${call.name}\" was refused to the end, 8 days later, with ${thrown(error)}. $withoutIt it is " +
                    "told ${clean?.answers?.get(call.name)?.said?.let { brief(it, LONG) }}",
                whatWasLost(call.name, plan.calls.last().name, refused = true, error),
                rank = 1,
                cause = error,
                hidden = hiddenCommit(call.name, thrown(error)),
            )
        }
    }

    /** What [call] was [told] when it was made again, if all that went wrong is that the answer of a commit of it did not get out. */
    private fun hiddenCommit(call: String, told: String): HiddenCommit? {
        val fault = fired.keys.singleOrNull()?.takeIf { it.event == PlannedFault.COMMIT && (it.kind == FaultKind.StopAfter || it.kind == FaultKind.Lost) }
        if (fault == null || cut?.call != call || repeats.isEmpty()) return null
        return HiddenCommit("${fault.event}#${fault.nth}", call, told, work.values.flatten().map { it.change }.toSet(), system.effects.toSet())
    }

    /** The calls that are still [open] at the end after an answer was lost: a caller who only gets errors takes the write for not done. */
    private fun checkRefused(open: List<WritePlan.Call<A>>) {
        for (call in open) {
            val error = lastThrown[call.name] ?: continue
            val done = made.filter { it.from.call == call.name }.map { it.key }.distinct()
            if (done.isEmpty()) continue
            breaks(
                WriteRules.REFUSED_TOOK_NO_EFFECT,
                (if (answersLost.isEmpty()) "" else "The answer to the call with key ${quoted(answersLost)} was lost. After that ") +
                    "\"${call.name}\" was refused to the end, 8 days later, with ${thrown(error)}, although ${quoted(done)} took effect",
                "The caller was told that it failed, and it happened. Let the repeat find out what became of the first call before it refuses: " +
                    "send it again under the same idempotency key, or ask the outside system about the key. When nobody can find out, " +
                    "answer that it is not known: an answer after a lost call is not compared.",
                rank = 1,
                cause = error,
            )
        }
    }

    private suspend fun checkAnswer(call: WritePlan.Call<A>, value: Any?) {
        val said = saying(value)
        val left = writes.filter { it.call == call.name && it.end == null }
        val answer = Answer(said, value as? String ?: said, left.isEmpty(), call.name !in answers && waitsForPerson(call.name))
        checkTold(call.name, answer)
        answers.putIfAbsent(call.name, answer)
        val usual = clean?.answers?.get(call.name)
        val open = left.firstOrNull { usual != null && plan.isSame(call.name, usual, answer) && saysDone(usual, it) }
        if (open != null) {
            breaks(
                WriteRules.DONE_ONLY_WHEN_STORED,
                "\"${call.name}\" returned ${brief(said)}, as it does without a fault, while $open has no stored end",
                "The caller cannot tell this answer from a success. Let the exception of the turn pass, or return another value for a write " +
                    "whose outcome is unknown.",
            )
        }
        if (value is Turn.Completed) {
            val run = storage?.loadRun(value.runId)?.run
            if (run != null && run.status != RunStatus.Finished) {
                breaks(
                    WriteRules.COMPLETED_ONLY_WHEN_FINISHED,
                    "\"${call.name}\" returned Turn.Completed and run \"${value.runId}\" is stored as ${run.status}",
                    "This looks like a fault of the store or of Kait, not of the application.",
                )
            }
        }
    }

    private suspend fun checkEnd() {
        val left = runs.keys.flatMap { id -> storage?.loadRun(id)?.steps.orEmpty().filterIsInstance<StepRecord.Started>().map { it.step.id to id } }
        if (left.isNotEmpty() && lastThrown.values.none { it != null && reports(it) }) {
            val (step, run) = left.first()
            val write = writes.lastOrNull { it.runId == run && it.step.id == step }
            val stopped = write?.leftBy.orEmpty().startsWith("The process stopped")
            breaks(
                WriteRules.STARTED_WRITE_ENDS,
                "${(write?.leftBy ?: "The start of step \"$step\" was stored and no end").trimEnd('.')}. It left run \"$run\" stored as " +
                    "${storage?.loadRun(run)?.run?.status}, with step \"$step\" still started. ${recoverDid(write)}. At the end nothing told " +
                    "a caller that this write is open${write?.let { ": ${lastAnswer(it.call)}" }.orEmpty()}",
                "Check two things, in this order. 1. Is the recover { } of this scenario complete? It must do all that the application " +
                    "does when a process comes up and on its timer, and reach what ${write?.let { "call \"${it.call}\"" } ?: "a call"} " +
                    "began, also when that call threw or was cut by a stop and so gave the scenario no answer to go by. If the " +
                    "application has code that settles run \"$run\" and recover does not get to it, the scenario is incomplete, not the " +
                    "application: let recover get to it, and let it throw while a write is left: " +
                    "check(left.isEmpty()) { \"outcome unknown: \$left\" }. 2. Only then: is the application's own recovery complete? If " +
                    "recover does all that the application does, nothing in the application settles a run that " +
                    "${if (stopped) "a stop" else "such a call"} left, and that is the fault to mend.",
            )
        }
        if (clean != null && system.effects.size > clean.effects.size) checkKeys(clean)
        system.watch = null
        for (invariant in plan.invariants) failureOf(invariant, system)?.let { breaksInvariant(invariant, it) }
    }

    /** What the scenario's recover step did after [write] was left. */
    private fun recoverDid(write: Write?): String {
        val ran = recoveries - (write?.recoveriesBefore ?: 0)
        val busy = busyRecoveries - (write?.busyRecoveriesBefore ?: 0)
        return when {
            plan.recover == null -> "This scenario has no recover { }"
            ran == 0 -> "The recover { } of this scenario did not run after that"
            else -> "The recover { } of this scenario ran ${if (ran == 1) "once" else "$ran times"} after that and " +
                if (busy == 0) "did nothing: it stored no change and asked the outside system nothing" else "did not settle it"
        }
    }

    /** What the caller of [call] heard last. */
    private fun lastAnswer(call: String): String {
        val error = lastThrown[call]
        return when {
            error != null -> "the last \"$call\" threw ${error::class.simpleName}" + conflictIn(error)?.let { " (${it.reason})" }.orEmpty() +
                ", and that reason does not say that a write is open, as ${ExecutionConflictReason.StepOutcomeUnknown} or " +
                "${ExecutionConflictReason.StepRunning} would"
            call in lastReturned -> "the last \"$call\" returned ${lastReturned.getValue(call)}"
            else -> "\"$call\" was not answered"
        }
    }

    /** Reports a business write that went out under two keys; this history made more effects than [clean]. */
    private fun checkKeys(clean: HistoryResult) {
        val effects = made.filter { it.from.write?.work?.name !in plan.repeatable }
        for ((index, second) in effects.withIndex()) {
            val first = effects.take(index).filter { it.key != second.key }
            val same = first.firstOrNull { sameWork(it.from.write, second.from.write, clean) }
            val again = if (same == null && !afterFailedCommit(second)) first.lastOrNull { madeAgain(it.from, second.from, clean) } else null
            val other = same ?: again ?: continue
            val name = second.from.write?.work?.name
            breaks(
                WriteRules.NOT_UNDER_TWO_KEYS,
                (if (same != null) "\"$name\" took effect twice with the same arguments" else "call \"${second.from.call}\" was made again after its writes had taken effect, and wrote again") +
                    ", under the keys ${quoted(listOf(other.key, second.key))}. ${system.effects.size} effects in all, ${clean.effects.size} without a fault",
                (if (same != null && (same.from.write?.askedAgain == true || second.from.write?.askedAgain == true)) {
                    "The model asked for \"$name\" twice, as a model may. Give \"$name\" an idempotencyKey that is the same for the same request: " +
                        "made from the business id, such as the order or invoice, and not from the run, the attempt or a random value." +
                        if (plan.keyLifetime == null) " Then say in the test for how long the outside system drops a repeated key: keyLifetime = 24.hours." else ""
                } else {
                    "Make the key from the business id, such as the order or invoice, and not from the run, the attempt or a random value: then a " +
                        "request that is made again finds the first write."
                }) +
                    (if (name == null) "" else " If making this write again changes nothing, as setting the same address does, say so in the scenario: repeatable(\"$name\").") +
                    otherCallHint(),
                rank = 0,
            )
            return
        }
    }

    /** Whether [one] and [other] do the same with the same arguments, and are not two writes that [clean] asks for as well. */
    private fun sameWork(one: Write?, other: Write?, clean: HistoryResult): Boolean {
        if (one == null || other == null || one.work != other.work) return false
        if (one.askedAgain || other.askedAgain) return true
        return listOf(one, other).any { if (one.run === other.run) it.run.place to it.step.id !in clean.asked else it.run.place !in clean.runs }
    }

    /**
     * Whether [later] is the write of [earlier] made by the same call, made again: it had made as many effects as in
     * [clean] before that, and the same step of another run writes now. The arguments may differ, as a new id does.
     */
    private fun madeAgain(earlier: Origin, later: Origin, clean: HistoryResult): Boolean {
        if (earlier.call != later.call || earlier.callNumber >= later.callNumber) return false
        if (earlier.write?.step != later.write?.step || earlier.write?.work?.name != later.write?.work?.name) return false
        val usual = clean.effectsOfCall[later.call] ?: return false
        return made.count { it.from.call == later.call && it.from.callNumber < later.callNumber } >= usual
    }

    /** Whether [effect] followed a commit that failed in the same call: it may take back what the call did, and is no repeat of it. */
    private fun afterFailedCommit(effect: Made): Boolean = brokeAt[effect.from.callNumber]?.let { effect.step > it } == true

    /**
     * What [invariant] throws on a new process that sees the outside system as [seen]; null when it holds. Where the process
     * stops after each answer it is asked on the one that runs, so that a stop is what shows that something was kept in memory.
     */
    private suspend fun failureOf(invariant: WritePlan.Invariant<A>, seen: CountingSystem): Throwable? {
        val last = processOn(if (stopsAtCommits) store else storage?.let { FaultyStore(it) }, seen)
        return try {
            @Suppress("UNCHECKED_CAST")
            invariant.check.invoke(last, if (stopsAtCommits) app as A else plan.app.invoke(last))
            null
        } catch (e: Throwable) {
            currentCoroutineContext().ensureActive()
            if (isFatal(e)) throw e
            e
        }
    }

    /** Reports [invariant] as a built-in rule is reported: what was made, the effect that broke it, and the history up to there. */
    private suspend fun breaksInvariant(invariant: WritePlan.Invariant<A>, error: Throwable) {
        val before = poolRanOut
        lookForPool(error, broke = false)
        if (poolRanOut) {
            if (!before) say("The check of \"${invariant.rule}\" throws ${thrown(error)}")
            return saysPoolRanOut()
        }
        val said = if (error is AssertionError) error.message.orEmpty().trim().replace(Regex("\\s+"), " ").trimEnd('.') else thrown(error)
        val effects = system.effects
        val usual = clean?.effects ?: effects
        val turn = effectThatBroke(invariant)
        val found = listOfNotNull(
            said.ifEmpty { "the check failed without a message" },
            turn?.let { "The rule held until the write with key \"${it.key}\" took effect" },
            if (effects.isNotEmpty()) "Effects at the end: ${quoted(effects)}" else "Nothing took effect".takeIf { !stopsAtCommits || system.countsRows },
            if (effects.sorted() == usual.sorted()) null else "Without a fault: ${quoted(usual)}",
        ).joinToString(". ")
        val advice = "This is a rule of your own test. " + when {
            clean == null -> "It breaks without a stop or a lost call, so the application allowed these writes. " +
                (if (turn != null && turn !== made.first()) "A check made for each call does not see the writes before it. " else "") +
                "Correct the application, or the rule if it is wrong."
            effects.size < usual.size -> answeredOtherwise() + "A call can fail to arrive and an approval can expire. Let the application " +
                "make the write later, or let the rule allow a write that is missing when the caller was told so."
            else -> (inOneTransaction(which = true) ?: lookFirst())?.let { "$it " }.orEmpty() +
                "Read in the history what the fault changed. Correct the application, or the rule if it may break then."
        }
        broken += Broken(invariant.rule, afterCuts(found), advice, turn?.step ?: steps.size, rank = 2, said = said)
    }

    /** Names the first call that returned something else at the end of this history than without a fault; empty when none did. */
    private fun answeredOtherwise(): String {
        val call = plan.calls.firstOrNull { call ->
            val usual = clean?.answers?.get(call.name)?.said?.let { brief(it) }
            lastThrown[call.name] == null && usual != null && call.name in lastReturned && lastReturned[call.name] != usual
        } ?: return ""
        return "Call \"${call.name}\" returned ${lastReturned[call.name]} in this history and ${clean?.answers?.get(call.name)?.said?.let { brief(it) }} without a " +
            "fault. A call that returns is taken as answered and is not made again: let it throw while its work is not done. "
    }

    /**
     * The effect that broke [invariant] for the rest of the history: the check holds on the outside system as it was
     * just before it and on none after. Null when no single effect did, such as for a write that is missing.
     */
    private suspend fun effectThatBroke(invariant: WritePlan.Invariant<A>): Made? {
        for ((index, effect) in made.withIndex().reversed()) {
            if (failureOf(invariant, system.asOf(effect.calls, index + 1)) == null) return null
            if (failureOf(invariant, system.asOf(effect.calls, index)) == null) return effect
        }
        return null
    }

    /** A model scripted by arrival order asks for its first call again after a restart; the advice of a double write says so. */
    private fun otherCallHint(): String {
        if (askedAgain.isNotEmpty()) return ""
        val other = clean?.let { usual -> writes.firstOrNull { it.step.id !in usual.stepIds } } ?: return ""
        return " The model asked for a call here that it does not ask for without a fault (step \"${other.step.id}\"). If it is scripted with " +
            "FakeModel.ofSteps, the test is wrong and not the application: that script begins again after a restart. Use FakeModel.byRound."
    }

    /** Whether [error] tells a caller that a write is open: any exception but a conflict that is about something else. */
    private fun reports(error: Throwable): Boolean = conflictIn(error)
        ?.let { it.reason == ExecutionConflictReason.StepOutcomeUnknown || it.reason == ExecutionConflictReason.StepRunning } ?: true

    /** From here on the lease end of a write is what Kait says of it in [error], not what was read from its intent. */
    private fun learnLease(error: Throwable) {
        val conflict = conflictIn(error) ?: return
        val until = conflict.leaseUntil ?: return
        writes.lastOrNull { it.runId == conflict.runId && it.step == conflict.step }?.lease = until
    }

    private fun breaks(rule: String, found: String, advice: String, rank: Int = 2, cause: Throwable? = null, hidden: HiddenCommit? = null) {
        if (poolRanOut) return saysPoolRanOut()
        if (misuse == null && broken.none { it.rule == rule }) broken += Broken(rule, afterCuts(found), advice, steps.size, rank, cause, hidden)
    }

    /** [found] with the commit or answer at which the process stopped, or the connection broke, before it. */
    private fun afterCuts(found: String): String {
        val cuts = listOfNotNull(stopsSaid().takeIf { stopsMade.isNotEmpty() }) + commitsBroken
        return if (cuts.isEmpty()) found else "${cuts.joinToString(". ")}. ${found.replaceFirstChar(Char::uppercase)}"
    }

    /** What the caller of each call heard last. */
    private fun told(): String = plan.calls.mapNotNull { call ->
        val said = lastThrown[call.name]?.let { "was refused with ${thrown(it)}" } ?: lastReturned[call.name]?.let { "was told $it" } ?: return@mapNotNull null
        "\"${call.name}\" $said"
    }.joinToString("; ")

    private fun say(sentence: String) {
        steps += sentence
    }

    /** [say] for the sentence that tells of the fault that happened last. */
    private fun sayFault(sentence: String): Unit = say("$sentence [${fired.keys.last()}]")

    private companion object {
        const val MAX_EVENTS = 3000
        val LATE_AFTER = 60.seconds
        const val TOO_EARLY = "The application took \"not found\" for \"did not happen\" while the first call was still in flight. Look at " +
            "startedHere of the ExecutionConflictException: when it is true, this start or resume sent the call itself, so leave the write " +
            "started and report it as unknown. A later resume throws StepRunning until the lease is over, at leaseUntil, and then " +
            "StepOutcomeUnknown with startedHere false: ask again there."

        /** What a stop at a commit and a broken connection at one can be. */
        val atCommit = arrayOf(FaultKind.StopBefore, FaultKind.StopAfter, FaultKind.Lost, FaultKind.Unsent)

        const val READ_AGAIN = "A commit that fails may have been carried out all the same, and the driver does not say which. Read your own row, or the " +
            "mark that the work was done, again on a new connection before anyone is told that it failed, and before anything is taken back or made again."

        const val DONE_AND_NOT_KNOWN = "What the call did was committed before its answer got out, and the repeat does not know that it was done."

        const val CALLED_AGAIN = "The call was made again after a stop, a lost answer or a failed commit had hidden that it went through. Send the same idempotency key " +
            "each time, one made from the business id, or look at what is stored before the call: whether it was made, or was begun and " +
            "has to be asked about."

        const val START_UP = "start-up"
        const val OUTSIDE_CALL = "a call to the outside system"
        const val LONG = 400
        const val QUOTED = 30
        const val AFTER_ANSWER = "after it answered"
        val commitNumber = Regex("commit#[0-9]+")
        val rowWritten = Regex("^(INSERT INTO|UPDATE|MERGE INTO|REPLACE INTO) ")

        val identity = Regex("[\\w.$]+@[0-9a-f]+")

        /** What a caller is told when a pool hands out no connection: the words of the pools and frameworks that a JVM service commonly runs on. */
        val noConnection = Regex(
            "acquisition timeout|Unable to acquire JDBC Connection|Connection is not available, request timed out|Could not open JDBC Connection|" +
                "Failed to obtain JDBC Connection|Timeout waiting for (idle object|connection)|Cannot get a connection, pool error",
            RegexOption.IGNORE_CASE,
        )

        /**
         * The work that [intent] records for [step]: a tool call's tool and arguments, or a step's name and what it is bound
         * to. A step in a form [storedStep] does not read is its own work, alike only for the same intent.
         */
        fun workOf(step: StepKey, intent: JsonElement?): Work = when (val stored = storedStep(step, intent)) {
            is StoredStep.ToolWrite -> Work(stored.tool, stored.argumentsHash ?: intent.toString(), tool = true)
            is StoredStep.DurableStep -> Work(step.id, stored.boundTo)
            is StoredStep.TurnStep -> Work(step.id, stored.boundTo)
            else -> Work(step.id, intent.toString())
        }

        /** What a caller is told by [value], in a form that is alike for the same answer in two histories. */
        fun saying(value: Any?): String = when (value) {
            Unit -> "nothing"
            is String -> "\"$value\""
            is Turn.Completed -> "Turn.Completed"
            is Turn.AwaitingApproval -> "Turn.AwaitingApproval"
            is Turn.Stopped -> "Turn.Stopped"
            else -> value.toString().let { text -> if (identity.matches(text)) text.substringBefore('@').substringAfterLast('.') else text }
        }

        /**
         * Whether [error] ends the search, because the JVM or the class path is broken. The runtime draws the same line. Every
         * other one is the outcome of one call, also an [Error] such as that of `TODO()`.
         */
        fun isFatal(error: Throwable): Boolean =
            (error is VirtualMachineError && error !is StackOverflowError) ||
                error is LinkageError ||
                error.javaClass.name == "java.lang.ThreadDeath"

        /** The conflict that [error] is or was caused by. */
        fun conflictIn(error: Throwable): ExecutionConflictException? =
            generateSequence(error) { it.cause }.take(10).filterIsInstance<ExecutionConflictException>().firstOrNull()

        /** The class and first sentence of [error], and what a conflict is about, short enough for one line. */
        fun thrown(error: Throwable): String {
            val reason = (error as? ExecutionConflictException)?.let { " (${it.reason}${if (it.startedHere) ", startedHere" else ""})" }.orEmpty()
            // Some libraries, such as Mockito, begin a message with an empty line.
            val sentence = error.message.orEmpty().lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty().substringBefore(". ").trimEnd('.')
            val name = error::class.simpleName ?: error.javaClass.name
            if (sentence.isEmpty()) return "$name$reason without a message"
            return "$name$reason: " + if (sentence.length > 200) sentence.take(197).trimEnd() + "..." else sentence
        }

        fun quoted(keys: Collection<String>): String = keys.joinToString { "\"$it\"" }
    }
}
