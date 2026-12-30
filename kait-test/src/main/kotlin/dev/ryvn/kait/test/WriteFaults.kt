package dev.ryvn.kait.test

import kotlinx.serialization.json.JsonObject
import kotlin.time.Duration

/**
 * What [verifyWrites] lets go wrong; [id] is its name in a history, [says] its line in the report, and [ofEffects] the line in
 * the report of [verifyEffects], null when that plays no such fault.
 */
internal enum class FaultKind(val id: String, val says: String, val ofEffects: String? = null) {
    StopBefore("stop-before", "the process stops just before a change is stored", "the process stops just before a commit or a wrapped call"),
    StopAfter("stop-after", "the process stops right after a change is stored", "the process stops right after a commit or a wrapped call"),
    StopAfterAnswer(
        "stop-after-answer", "the process stops after a call was answered, before the next one", "the process stops after a call was answered, before the next one",
    ),
    StoreDown("store-down", "the store takes no change from here until the call ends"),
    Lost("lost", "an outside call or a commit takes effect and its answer is lost", "a commit or a wrapped call takes effect and its answer is lost"),
    Unsent("unsent", "an outside call or a commit fails and never arrives", "a commit fails and never arrives"),
    Late("late", "an outside call fails for the caller and takes effect later"),
    Hang("hang", "an outside call is never answered and takes effect later"),
    StopInFlight("stop-in-flight", "the process stops during an outside call, which takes effect later"),
    FindDown("find-down", "a question to the outside system fails"),
    LeaseOver("lease-over", "the clock passes the lease of a started write"),
    ApprovalOver("approval-over", "the clock passes the expiry of an approval"),
    KeyOver("key-over", "the clock passes the lifetime of an idempotency key"),
    Again("again", "a caller repeats an answered call at once"),
    AgainLater("again-later", "a caller repeats an answered call a day later, or after the key's lifetime"),
    AskedAgain("asked-again", "the model asks again for a write it already had an answer to"),
}

/** [kind] at the [nth] time [event] comes in one history. Its text is what `replay` takes. */
internal data class PlannedFault(val kind: FaultKind, val event: String, val nth: Int) {
    override fun toString(): String = "${kind.id}@$event#$nth"

    /** Whether the connection to the application's database breaks at a commit, and the process goes on. */
    val breaksCommit: Boolean get() = event == COMMIT && (kind == FaultKind.Lost || kind == FaultKind.Unsent)

    companion object {
        /** The event of a commit in the application's own database. */
        const val COMMIT = "commit"

        private val form = Regex("([a-z-]+)@([^@#+,]+)#([1-9][0-9]{0,5})")

        /** The faults of a history as the report of [entry] prints it; throws IllegalArgumentException for any other text. */
        fun parseAll(history: String, entry: String = VERIFY_WRITES): List<PlannedFault> = history.split(" + ").map { part ->
            val found = form.matchEntire(part.trim())
            val kind = found?.let { match -> FaultKind.entries.firstOrNull { it.id == match.groupValues[1] } }
            require(found != null && kind != null) {
                "$entry cannot replay \"$history\": \"$part\" is no fault. Copy the text after `replay` from the report, such as " +
                    if (entry == VERIFY_EFFECTS) "\"lost@act#1\" or \"stop-after@commit#1 + stop-after@commit#2\"." else "\"late@act#1\" or \"stop-after@StepStart#1 + again@approve#1\"."
            }
            val event = found.groupValues[2]
            require(entry != VERIFY_EFFECTS || kind.ofEffects != null && (kind != FaultKind.Unsent || event == COMMIT)) {
                "$entry cannot replay \"$history\": it does not play ${kind.id}${if (kind == FaultKind.Unsent) " at $event" else ""}. It plays " +
                    FaultKind.entries.filter { it.ofEffects != null && it != FaultKind.Unsent }.joinToString { it.id } +
                    ", and ${FaultKind.Unsent.id} at a commit; $VERIFY_WRITES plays the rest."
            }
            PlannedFault(kind, event, found.groupValues[3].toInt())
        }
    }
}

/** A fault that could happen at [position] of a history; [sameAsBefore] when the fault before it leaves the same state. */
internal class Candidate(val fault: PlannedFault, val position: Int, val sameAsBefore: Boolean)

/**
 * One rule that a history broke. [advice] says what usually causes it and what to do; [after] counts the steps until
 * then; the report shows the rule with the lowest [rank] first.
 */
internal class Broken(
    val rule: String,
    val found: String,
    val advice: String,
    val after: Int,
    val rank: Int,
    val cause: Throwable? = null,
    /** What the repeat came to when the only fault hid a commit that was carried out; null for any other finding. */
    val hidden: HiddenCommit? = null,
    /** What the check of an `invariant` said, which tells one way to break that rule from another; null for any other rule. */
    val said: String? = null,
) {
    /** How the test says that what was found is no fault; null when what is known of it says that it is one. */
    var accept: String? = null
}

/**
 * The answer of [commit] did not get out, and [call], made again, was [told] this, when the calls had [done] this and had made
 * [effects]. Two findings of which all of this is the same have one cause, also when the process stopped in one and went on in the other.
 * How often something was done is not compared: a caller whose process went on asks one time less.
 */
internal data class HiddenCommit(val commit: String, val call: String, val told: String, val done: Set<String>, val effects: Set<String>)

/** The configuration documents of a history's runs, or [unread], the reason there are none. */
internal class Configurations(val documents: List<JsonObject>?, val unread: String?)

/** One history as it went. */
internal class HistoryResult(
    val faults: List<PlannedFault>,
    /** What happened, a sentence each. */
    val steps: List<String>,
    /** The rules that broke, each once, in the order they did. */
    val broken: List<Broken>,
    /** Why nothing can be said from this history: the scenario is not usable. */
    val misuse: String?,
    /** Every event that a fault could name, in order. */
    val events: List<String>,
    val candidates: List<Candidate>,
    /** Where each fault happened; one that is missing here never did. */
    val fired: Map<PlannedFault, Int>,
    /** The key of each effect in the outside system. */
    val effects: List<String>,
    /** Effects made while no write was stored as started. */
    val effectsOutsideWrites: Int,
    /** The id of each step that was started. */
    val stepIds: Set<String>,
    /** What each call answered at first, and what was open by then. */
    val answers: Map<String, Answer>,
    /** The runs that the calls started. */
    val runs: Set<RunPlace>,
    /** The id of each step of [runs] that was started, or that a person was asked about. */
    val asked: Set<Pair<RunPlace, String>>,
    /** How many effects came of what each call started. */
    val effectsOfCall: Map<String, Int>,
    /** How many writes of tool calls were started. */
    val toolWrites: Int,
    /** The write that each [FaultKind.AskedAgain] of [candidates] asks for again: its run and its step. */
    val secondAsks: Map<PlannedFault, Pair<String, String>>,
    /** True when [misuse] is only that the test does not say for how long the outside system drops a repeated key. */
    val lifetimeUnsaid: Boolean,
    /** What the runs of the history recorded as their configuration; only the history without a fault reads it. */
    val configurations: Configurations? = null,
    /** Whether the process stops at each commit of a database, and after each answer. */
    val stopsAtCommits: Boolean = false,
    /** Whether rows of a database are counted as effects. */
    val countsRows: Boolean = false,
    /** Whether a restart gave back the very object that the stopped process had. */
    val builtNothingNew: Boolean = false,
    /** What each caller heard last. */
    val told: String = "",
    /** Whether the application asked for a database through `stopping`. */
    val gotDatabase: Boolean = false,
    /** The application at the end, or what stands behind it when a container gave a proxy. */
    val app: Any? = null,
    /** The calls that a stop gave another answer, which the scenario says is the same. */
    val calledTheSame: Set<String> = emptySet(),
    /** What each call committed, or did through a wrapped call, by verb and table, in order. */
    val work: Map<String, List<Done>> = emptyMap(),
    /** The commits of the history by their events, such as `commit#1`, with what each did. */
    val commits: Map<String, String> = emptyMap(),
    /** What the callers were told, call by call in order, as far as a process answered them. */
    val heard: List<String> = emptyList(),
    /** Whether the proxy that a container gave does not say what is behind it, so that nobody knows whether that is new. */
    val behindUnknown: Boolean = false,
    /** The exception that [misuse] tells of. */
    val misuseCause: Throwable? = null,
    /** The longest time that a call waited for a process that had stopped on another thread, when it could not be ended. */
    val waitedInVain: WaitInVain? = null,
    /** Whether a call answered as usual although a commit of it had not arrived, and nothing made that change later. */
    val hidFailedCommit: Boolean = false,
    /** The commits of the history in order, with all that is known of what each did. */
    val commitWork: List<CommitWork> = emptyList(),
    /** What the call that was cut changed when it was made again, in a sentence; null when it was not made again. */
    val changedByRepeat: String? = null,
    /** What the set-up of its connections did, which is no commit and in no step. */
    val setUps: Set<String> = emptySet(),
    /** The definitions of the history that are work of the service, see [OpenedConnections.ofService]. */
    val ownDefinitions: Set<String> = emptySet(),
    /** Whether [misuse] is that the service got no connection to its database. */
    val poolRanOut: Boolean = false,
) {
    /** [said] is what the report prints and [text] the same without quotes; [paused] when a run that the call worked on waited for a person. */
    class Answer(val said: String, val text: String, val writesEnded: Boolean, val paused: Boolean)

    /** The [nth] run that the call named [call] started, which is the same run in two histories whatever its id is. */
    data class RunPlace(val call: String, val nth: Int)
}

/** A [change] that a call made, by verb and table, and how a report shows where: the commit it was in. */
internal class Done(val change: String, val shown: String)

/** The call named [call] waited [time] for an answer after the process had stopped on the thread [thread]. */
internal class WaitInVain(val call: String, val time: Duration, val thread: String)
