@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test

import dev.ryvn.kait.ExperimentalKaitApi
import kotlinx.coroutines.delay
import java.nio.file.Path
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * What a search came to: [text] is for the screen, and [failed] says whether it holds a counterexample or a usage error.
 * [searched] is what a search without a counterexample covered, for the baseline, and [cause] the exception that a failure tells of.
 * [rule] is the first broken rule of a counterexample, and null without one.
 */
internal class SearchReport(
    val failed: Boolean,
    val text: String,
    val histories: Int,
    val searched: Searched? = null,
    val cause: Throwable? = null,
    val rule: String? = null,
)

/**
 * Searches the histories of [plan] breadth first: [replay], the one without a fault, every one with one fault, then those
 * with two in an order that [seed] decides, until [budget] histories have run. So the first counterexample has the fewest
 * faults there are, and the same arguments give the same search. Where delays really wait it starts no more pairs after
 * [realTimeLimit], which its report says. With [alone] the histories of [replay] came from [REPLAY_VARIABLE]: only they
 * run, and the first line of the report says that nothing was searched. The histories kept in [folder] run before those of
 * [replay], unless [alone], and the report names each that breaks a rule. The run ends early only at one of which nothing can be said,
 * when none before it had anything to report. A counterexample is kept in [folder].
 */
internal class WriteSearch<A>(
    private val plan: WritePlan<A>,
    private val replay: List<String>,
    budget: Int,
    private val seed: Long,
    private val realTimeLimit: Duration = 60.seconds,
    private val alone: Boolean = false,
    private val folder: KeptFolder? = null,
    private val test: ThisTest = ThisTest.here(),
) {
    private val kept: List<KeptHistory> = if (alone) emptyList() else folder?.histories().orEmpty().distinctBy { it.replay }
    private val budget = if (alone) 0 else budget

    /** Why only the histories of [replay] run; null when there is a search. */
    private val nothing: String? = if (alone) "$REPLAY_VARIABLE is set" else "budget = 0".takeIf { budget == 0 }

    /** What the first line of a report begins with. */
    private val first = if (alone) "$REPLAY_VARIABLE is set, so nothing was searched. " else ""
    private val started = TimeSource.Monotonic.markNow()
    private var virtualTime = false
    private var histories = 0
    private var endedEarly = false
    private val kinds = LinkedHashMap<FaultKind, Int>()
    private var withFewerEffects = 0
    private val fewerWithOneFault = mutableListOf<PlannedFault>()
    private var withMoreEffects = 0
    private var withOtherAnswers = 0
    private val calledTheSame = sortedSetOf<String>()
    private var more: HistoryResult? = null
    private val replayed = mutableListOf<HistoryResult>()
    private val notReached = mutableListOf<String>()

    /** A history that the test plays before it searches: [text], from its [file] in [folder], or from [replay] when there is none. */
    private class Saved(val text: String, val faults: List<PlannedFault>, val file: Path?) {
        val named get() = if (file == null) "replayed history \"$text\"" else "kept history $file"
    }

    /** The histories of [folder] and of [replay], each once. */
    private var saved: List<Saved> = emptyList()

    /** The saved histories that broke a rule, in the order they were played. */
    private val savedThatBreak = mutableListOf<Pair<Saved, HistoryResult>>()

    /** Why nothing can be said of a saved history, for each that could not begin, or that was not usable once another had broken a rule. */
    private val notJudged = mutableListOf<String>()

    /** The kept histories that were played and broke no rule, each with what its callers were told at last. */
    private val keptThatHold = mutableListOf<String>()
    private var keptWasTold = false
    private var cleanConfigurations: Configurations? = null

    /** What the set-up of connections did, which no history shows. */
    private val setUps = linkedSetOf<String>()

    /** Whether commits in the application's own database are among the events. */
    private var ownDatabase = false

    /** Whether a call that the code of the test carries out is among the events. */
    private var wrapsCalls = false

    /** The calls that answer something else in each run without a fault. */
    private var unsteady: Set<String> = emptySet()
    private var differentAnswers: String? = null
    private var builtNothingNew = false
    private var lastApp: Any? = null
    private var stopsAtCommits = false

    /** Whether some history broke the connection at a commit, and the first that hid it from its caller. */
    private var brokeCommits = false
    private var withHiddenCommit = 0
    private var hidden: HistoryResult? = null

    /** Whether a process stopped in some history: what that left behind can change every later one. */
    private var anyStop = false
    private var behindUnknown = false
    private var waitedInVain: WaitInVain? = null

    /** What each commit did in the history without a fault, by its event. */
    private var commits: Map<String, String> = emptyMap()

    /** Why the test has to say keyLifetime; a counterexample with as many faults goes before it. */
    private var lifetimeUnsaid: String? = null

    suspend fun run(): SearchReport {
        val fromFiles = kept.map { Saved(it.replay, faultsOf(it), it.file) }
        val passedIn = replay.map { Saved(it, PlannedFault.parseAll(it, plan.entry), null) }.distinctBy { it.faults }
        saved = fromFiles + passedIn.filter { one -> fromFiles.none { it.faults == one.faults } }
        if (budget == 0 && saved.isEmpty()) return unusable("budget is 0 and replay is empty, so there is nothing to run. Leave budget out.")
        virtualTime = delaysAreSkipped()

        val clean = history(emptyList(), null)
        cleanConfigurations = clean.configurations
        ownDatabase = "commit#1" in clean.events
        wrapsCalls = clean.candidates.any { it.fault.kind == FaultKind.StopAfter && it.fault.event == "act" }
        stopsAtCommits = clean.stopsAtCommits
        commits = clean.commits
        clean.misuse?.let { return unusable(it, clean) }
        if (clean.broken.isNotEmpty()) return counterexample(listOf(clean), "The search ended at this history.")
        unusableScenario(clean)?.let { return unusable(it) }
        val again = history(emptyList(), clean)
        if (plan.effectsOnly || again.poolRanOut) again.misuse?.let { return unusable(it, again) }
        otherWork(clean, again, plan.code)?.let { return unusable(it) }
        if (again.events != clean.events) return unusable(notTheSame(clean, again) + commitThatOneHas(clean, again, plan.code))
        unsteady = clean.answers.filter { (call, answer) -> again.answers[call]?.let { plan.isSame(call, answer, it) } != true }.keys
        differentAnswers = answersNotCompared(unsteady, clean, again)

        for (one in saved) {
            val result = history(one.faults, clean)
            if (leavesLifetimeOpen(result)) continue
            val misuse = result.misuse
            when {
                misuse != null && savedThatBreak.isEmpty() && notJudged.isEmpty() -> return unusable(misuse, result)
                misuse != null -> notJudged += "the ${one.named} was played and cannot be judged: $misuse"
                one.faults.first() !in result.fired -> notJudged += cannotBegin(one, clean)
                result.broken.isNotEmpty() -> savedThatBreak += one to result
                else -> {
                    replayed += result
                    one.faults.filter { it !in result.fired }.forEach { notReached += "$it of \"${one.text}\"" }
                    if (one.file != null) {
                        keptWasTold = keptWasTold || result.told.isNotEmpty()
                        keptThatHold += "${one.file.fileName} (${one.text})" + if (result.told.isEmpty()) "" else ": ${brief(result.told, LONGEST_TOLD)}"
                    }
                }
            }
        }
        if (savedThatBreak.isNotEmpty()) {
            val told = savedThatBreak.map { (_, history) -> history }
            noteOnly(listOf(clean, again) + told)
            return counterexample(listOf(told.first()), playedSaved())
        }
        if (notJudged.isNotEmpty()) return unusable((notJudged.take(1) + notJudged.drop(1).map(::asSentence)).joinToString("\n"))
        return search(clean)
    }

    private fun breaksCommit(fault: PlannedFault): Boolean = stopsAtCommits && fault.breaksCommit

    /** The faults that can happen in [clean], those that break a connection last: a budget too small for all of them holds the stops first. */
    private fun singlesOf(clean: HistoryResult): List<Candidate> = clean.candidates.sortedBy { breaksCommit(it.fault) }

    private suspend fun search(clean: HistoryResult): SearchReport {
        val singles = singlesOf(clean).map { listOf(it.fault) }
        val oneFault = mutableListOf<HistoryResult>()
        for (faults in singles.take(budget)) {
            val result = counted(faults, clean)
            if (!leavesLifetimeOpen(result)) unusableResult(result, clean)?.let { return it }
            oneFault += result
        }
        val level = "one fault: ${oneFault.size} of ${singles.size}"
        val found = oneFault.filter { it.broken.isNotEmpty() }
        if (found.isNotEmpty()) {
            return counterexample(
                found,
                "Searched: every history with $level, of which ${found.size} ${if (found.size == 1) "breaks" else "break"} a rule" +
                    (if (found.size == 1) "" else ": ${found.take(SHOWN).joinToString { named(it.faults) }}${if (found.size > SHOWN) ", ..." else ""}") +
                    ". Those with two faults come once these pass.",
            )
        }
        lifetimeUnsaid?.let { return unusable(it) }

        val pairs = pairsOf(oneFault)
        var run = 0
        for (faults in pairs.take(budget - oneFault.size)) {
            if (!virtualTime && started.elapsedNow() > realTimeLimit) {
                endedEarly = true
                break
            }
            val result = counted(faults, clean)
            run++
            if (leavesLifetimeOpen(result)) continue
            unusableResult(result, oneFault.first { it.faults.single() == faults.first() })?.let { return it }
            if (result.broken.isNotEmpty()) {
                return counterexample(
                    listOf(result),
                    "Searched: $level, none breaks a rule; then two faults: this is number $run of ${pairs.size}, seed $seed, and the search ended here.",
                )
            }
        }
        return lifetimeUnsaid?.let { unusable(it) } ?: passed(clean, oneFault.size, singles.size, run, pairs.size)
    }

    /**
     * Every pair whose second fault comes after the first, and leaves another state than the event before it. [seed]
     * shuffles the pairs of two kinds, and the kinds take turns, so a small budget still holds some of each. The pairs in
     * which a connection breaks at a commit come after all others.
     */
    private fun pairsOf(oneFault: List<HistoryResult>): List<List<PlannedFault>> {
        val pairs = mutableListOf<List<PlannedFault>>()
        for (first in oneFault) {
            val fault = first.faults.single()
            val at = first.fired.getValue(fault)
            if (first.candidates.any { it.fault == fault && it.sameAsBefore }) continue
            for (second in first.candidates) {
                if (second.position <= at || second.sameAsBefore) continue
                pairs += listOf(fault, second.fault)
            }
        }
        val random = Random(seed)
        fun inTurns(some: List<List<PlannedFault>>): List<List<PlannedFault>> {
            val queues = some.groupBy { (one, two) -> one.kind to two.kind }.values.map { it.shuffled(random) }.shuffled(random)
            return (0 until (queues.maxOfOrNull { it.size } ?: 0)).flatMap { round -> queues.mapNotNull { it.getOrNull(round) } }
        }
        val (broken, others) = pairs.partition { it.any(::breaksCommit) }
        return inTurns(others) + inTurns(broken)
    }

    private suspend fun history(faults: List<PlannedFault>, clean: HistoryResult?): HistoryResult =
        WriteHistory(plan, faults, clean, virtualTime, unsteady, lastApp).run().also {
            histories++
            lastApp = it.app
            builtNothingNew = builtNothingNew || it.builtNothingNew
            behindUnknown = behindUnknown || it.behindUnknown
            anyStop = anyStop || it.fired.keys.any { fault -> fault.kind in stops }
            note(it)
        }

    /** Notes what a report says of all histories that it is about: the set-ups of connections and the longest wait in vain. */
    private fun note(history: HistoryResult) {
        setUps += history.setUps
        history.waitedInVain?.let { wait -> if (wait.time > (waitedInVain?.time ?: Duration.ZERO)) waitedInVain = wait }
    }

    /** Forgets what [note] has from any history but [these]. */
    private fun noteOnly(these: List<HistoryResult>) {
        setUps.clear()
        waitedInVain = null
        these.forEach(::note)
    }

    private suspend fun counted(faults: List<PlannedFault>, clean: HistoryResult): HistoryResult {
        val result = history(faults, clean)
        for (kind in faults.map { it.kind }.toSet()) kinds[kind] = (kinds[kind] ?: 0) + 1
        brokeCommits = brokeCommits || faults.any(::breaksCommit)
        if (result.hidFailedCommit) {
            withHiddenCommit++
            if (hidden == null) hidden = result
        }
        if (result.broken.isEmpty() && result.effects.size < clean.effects.size) {
            withFewerEffects++
            if (faults.size == 1) fewerWithOneFault += faults
        }
        if (result.broken.isEmpty() && result.calledTheSame.isNotEmpty()) {
            withOtherAnswers++
            calledTheSame += result.calledTheSame
        }
        if (result.broken.isEmpty() && result.effects.size > clean.effects.size) {
            withMoreEffects++
            if (more == null) more = result
        }
        return result
    }

    /** True inside `runTest`, whose delays take no time; then a call that never ends costs nothing. */
    private suspend fun delaysAreSkipped(): Boolean {
        val asked = TimeSource.Monotonic.markNow()
        delay(PROBE)
        return asked.elapsedNow() < PROBE / 2
    }

    // ---- What cannot be searched ----

    private fun faultsOf(one: KeptHistory): List<PlannedFault> = try {
        PlannedFault.parseAll(one.replay, plan.entry)
    } catch (unread: IllegalArgumentException) {
        throw folder!!.notPlayed(one.file, unread.message.orEmpty().trimEnd('.'), unread)
    }

    private fun without(faults: List<PlannedFault>, clean: HistoryResult): String =
        "the scenario has no ${faults.first().event}#${faults.first().nth}. It has ${clean.events.joinToString { commits[it] ?: it }}."

    private fun cannotBegin(one: Saved, clean: HistoryResult): String = when {
        one.file != null ->
            "the kept history ${one.file} can no longer begin. It is \"${one.text}\", and ${without(one.faults, clean)} If the application or the " +
                "scenario changed on purpose, so that this cannot happen any more, delete the file; the review sees that. If not, look for what " +
                "took the event away. If another test keeps its files in ${folder!!.dir}, pass a folder of its own to each."
        alone ->
            "$REPLAY_VARIABLE names \"${one.text}\", and ${without(one.faults, clean)} If the report of another test named it, run only that test. If " +
                "it was this one, the scenario changed since: unset the variable and search again."
        else ->
            "the replayed history \"${one.text}\" does not happen any more: ${without(one.faults, clean)} The scenario changed since the report; take " +
                "the history out of replay and search again."
    }

    private fun unusableScenario(clean: HistoryResult): String? = when {
        plan.effectsOnly && !ownDatabase && clean.gotDatabase ->
            "the database that stopping(...) gave saw no commit, so there is no point to stop at. The service most likely uses another DataSource: " +
                "give it what stopping(...) returns, not the one you passed in; in a framework put it in place of the DataSource bean, or, where JTA " +
                "commits below that bean, below its pool as the JDBC driver. If it has the right one, let a call of the scenario change something in " +
                "it, or leave stopping(...) out."
        plan.effectsOnly && !ownDatabase && !wrapsCalls ->
            "there is nothing to stop at: the service got no database from stopping(...), and none of the calls reached an actBlocking(...). One of " +
                "the two is enough. If it writes to its own database, hand it that through stopping: ${plan.code.appOnDatabase}. " +
                "If its write leaves the database, such as a payment or a mail, wrap that one call: ${plan.code.wrappedCall}. " +
                "Where a framework opens the connections, name ${StoppingDriver::class.java.name} as its JDBC driver in the configuration of the test. " +
                "Where the service calls DriverManager itself, search while StoppingDriver.replaceDrivers() is open (docs/guide/verify.md, \"A service " +
                "that calls DriverManager\")."
        clean.stopsAtCommits && !ownDatabase && !plan.effectsOnly ->
            "the application committed nothing through the database of stopping(...), so there is no commit to stop at. Give the result of " +
                "stopping(...) to all of the application that uses the database, and let a call change something."
        clean.stopsAtCommits && !clean.countsRows -> null
        clean.stopsAtCommits && clean.effects.isEmpty() ->
            "the calls added no row that the query of stopping(..., rows) or database(..., rows) returns, so nothing is counted. Let it return a key " +
                "for each write, such as \"SELECT order_id FROM refunds\", or leave rows out when a write is no new row."
        !ownDatabase && clean.events.none { event -> StorePoint.entries.any { event.startsWith("${it.name}#") } } ->
            "the application stored nothing, so there is no point to stop at. Give its agent the store of the app block, " +
                "executionStore = store, and run it with agent.start(...) in a call. A write into the application's own database " +
                "is seen through system.database(...)."
        clean.effects.isEmpty() ->
            "no write took effect in the run without faults, so there is nothing to check. Let the write tool's handler call " +
                "system.act(key) with the idempotency key it got, and let the calls include the person's approval."
        else -> null
    }

    private fun leavesLifetimeOpen(result: HistoryResult): Boolean {
        if (result.lifetimeUnsaid && lifetimeUnsaid == null) lifetimeUnsaid = result.misuse
        return result.lifetimeUnsaid
    }

    private fun unusableResult(result: HistoryResult, base: HistoryResult): SearchReport? {
        result.misuse?.let { return unusable(it, result) }
        val missing = result.faults.firstOrNull { it !in result.fired } ?: return null
        val event = "${missing.event}#${missing.nth}"
        return unusable("the scenario does not go the same way each time: ${base.commits[event] ?: event} came in one history and not in the next.${differences(base, result)}")
    }

    private fun notTheSame(one: HistoryResult, other: HistoryResult): String {
        val at = one.events.zip(other.events).indexOfFirst { (a, b) -> a != b }.let { if (it < 0) minOf(one.events.size, other.events.size) else it }
        fun event(of: HistoryResult) = of.events.getOrNull(at)?.let { of.commits[it] ?: it } ?: "missing"
        return "the scenario does not go the same way each time, even without a fault: event ${at + 1} was ${event(one)} and then ${event(other)}." +
            differences(one, other)
    }

    /** What the callers were told first in [other] that they were not told in [one], the step where the two parted, and what to look for. */
    private fun differences(one: HistoryResult, other: HistoryResult): String = buildString {
        fun sideBySide(what: String, a: String?, b: String?) {
            appendLine()
            appendLine("$what:")
            appendLine("  before:  ${a ?: "nothing more"}")
            append("  now:     ${b ?: "nothing more"}")
        }
        fun firstDifference(a: List<String>, b: List<String>): Int? = (0 until maxOf(a.size, b.size)).firstOrNull { a.getOrNull(it) != b.getOrNull(it) }
        firstDifference(one.heard, other.heard)?.let { sideBySide("The first answer that differs", one.heard.getOrNull(it), other.heard.getOrNull(it)) }
        // The answer that a step ends in is in the lines above.
        fun went(of: HistoryResult) = of.steps.map { it.replace(answered, "") }
        firstDifference(went(one), went(other))?.let { sideBySide("The first step that differs, number ${it + 1}", one.steps.getOrNull(it), other.steps.getOrNull(it)) }
        appendLine()
        append("What to look for: ")
        if (anyStop) {
            append(
                "a process was stopped in an earlier history, and something of it may still be there: a transaction or a session that is open on this " +
                    "thread, a static field, or work that goes on after the call has answered. ",
            )
        }
        append("Build everything the ${if (plan.effectsOnly) "service" else "application"} keeps inside ${plan.code.app}. ")
        append(
            if (plan.effectsOnly) {
                "Let the stand-in for its model give the same reply to the same request, and use no random choice."
            } else {
                "Script the model with FakeModel.byRound or byPrompt, and use no random choice."
            },
        )
    }

    /** [why] nothing can be said, with the exception that [of] met and how it came to it. */
    private fun unusable(why: String, of: HistoryResult? = null): SearchReport {
        val cause = of?.misuseCause
        val steps = if (of == null || cause == null && !of.poolRanOut || of.steps.isEmpty()) "" else of.steps.withIndex().joinToString("\n", "\nHow it went:\n") { (at, step) -> "  ${at + 1}. ${ended(step)}" }
        return SearchReport(true, "${first}${plan.entry} cannot search: $why$steps", histories, cause = cause)
    }

    // ---- The report ----

    private fun counterexample(found: List<HistoryResult>, searched: String): SearchReport {
        // The ways in which each rule breaks, the shortest history of each, from the shortest on. What a rule of Kait finds names commits and keys,
        // so it differs from history to history with one cause; it has one way. What a rule of the test says is what its author tells apart.
        val byRule = found.flatMap { history -> history.broken.map { history to it } }.groupBy { (_, broken) -> broken.rule }.values
            .map { same -> same.sortedBy { (_, broken) -> broken.after }.distinctBy { (_, broken) -> broken.said } }
        val (shortest, broken) = byRule.map { it.first() }
            .minWith(compareBy({ (_, broken) -> broken.rank }, { (history, _) -> history.faults.any(::breaksCommit) }, { (_, broken) -> broken.after }))
        val steps = stepsUntilBroken(shortest)
        val where = if (shortest.faults.isEmpty()) null else folder?.keep(broken.rule, id(shortest), steps)
        val text = buildString {
            // Whatever shows one line of a failure, such as a list of failed tests, shows this one.
            appendLine(
                "${first}${plan.entry} found a counterexample. Broken rule: ${broken.rule}. " +
                    "${whose(broken)} " +
                    when {
                        shortest.faults.isEmpty() -> "It breaks without a fault."
                        where?.file != null -> "Its history is in ${where.file}"
                        else -> "Replay it with ${plan.code.replay(id(shortest))}"
                    },
            )
            appendLine("Found: ${broken.found.trimEnd('.')}.")
            told(shortest).forEach { appendLine(it) }
            appendLine("What to do: ${broken.advice}")
            folder?.changedSettings(cleanConfigurations?.documents)?.forEach { appendLine(it) }
            if (shortest.faults.isNotEmpty()) {
                appendLine(
                    where?.says
                        ?: "${plan.code.addReplay(id(shortest), plan.entry)} and leave it there: it runs first, and the search goes on after it.",
                )
                appendLine(runAlone(shortest))
            } else {
                appendLine("It needs no fault: every run of the scenario breaks this rule.")
            }
            otherRules(shortest, broken).forEach { appendLine(it) }
            steps.forEach { appendLine(it) }
            broken.accept?.let { appendLine(it) }
            // The other ways of the rule that the report begins with come first; a way that the first history has too is above.
            val others = byRule.sortedBy { ways -> ways.first().second !== broken }
                .map { ways -> ways.filter { (_, other) -> shortest.broken.none { it.rule == other.rule && it.said == other.said } } }.filter { it.isNotEmpty() }
            if (others.isNotEmpty()) appendLine("Also broken, each with its shortest history:")
            val above = mutableListOf(shortest to broken)
            for (ways in others) {
                val shownAbove = shortest.broken.count { it.rule == ways.first().second.rule }.coerceAtMost(WAYS_SHOWN)
                for ((at, way) in ways.take(WAYS_SHOWN - shownAbove).withIndex()) {
                    val (history, other) = way
                    appendLine("Broken rule: ${other.rule}. ${whose(other, inAnotherWay = shownAbove + at > 0)} Replay it with ${plan.code.replay(id(history))}")
                    foundBelow(above, history, other).forEach { appendLine(it) }
                    historyLines(history, history.steps.take(other.after)).forEach { appendLine(it) }
                    other.accept?.let { appendLine(it) }
                    above += way
                }
                moreWays(ways.drop(WAYS_SHOWN - shownAbove))?.let { appendLine(it) }
            }
            savedBelow(shortest to broken).forEach { appendLine(it) }
            notJudged.forEach { appendLine(asSentence(it)) }
            established(found.first()).forEach { appendLine(it) }
            waitedInVain?.let { appendLine(waitedFor(it)) }
            appendLine(searched)
            append(notSearchedText(null))
        }
        return SearchReport(true, text, histories, cause = broken.cause, rule = broken.rule)
    }

    /**
     * The saved histories that break a rule besides that of [first], which the report begins with: each with its rule, its file or its
     * replay, and the command that runs it, and no more than [WAYS_SHOWN] of one rule with their steps.
     */
    private fun savedBelow(first: Pair<HistoryResult, Broken>): List<String> = buildList {
        val others = savedThatBreak.drop(1)
        if (others.isNotEmpty()) add("Also broken, each in a ${if (others.all { (one, _) -> one.file != null }) "kept " else ""}history of its own:")
        val above = mutableListOf(first)
        for ((one, history) in others) {
            val broken = history.broken.minWith(compareBy({ it.rank }, { it.after }))
            val where = if (one.file == null) "Replay it with ${plan.code.replay(id(history))}" else "Its history is in ${one.file}"
            add("Broken rule: ${broken.rule}. ${whose(broken)} $where")
            val inFull = above.count { (_, shown) -> shown.rule == broken.rule } < WAYS_SHOWN
            if (inFull) addAll(foundBelow(above, history, broken))
            add(runAlone(history))
            if (!inFull) continue
            addAll(otherRules(history, broken))
            addAll(stepsUntilBroken(history))
            broken.accept?.let(::add)
            above += history to broken
        }
    }

    /** What the report says last of [saved] when one of them breaks a rule. */
    private fun playedSaved(): String {
        if (savedThatBreak.size == 1 && notJudged.isEmpty()) {
            val how = if (savedThatBreak.single().first.file == null) "replayed" else "played first, as every kept history is"
            return "It was $how; nothing else was searched."
        }
        val files = saved.count { it.file != null }
        val played = when (files) {
            0 -> "Replayed: ${saved.size} histories"
            saved.size -> "Played first: $files kept histories"
            else -> "Played first: $files kept ${if (files == 1) "history" else "histories"} and ${saved.size - files} of replay"
        }
        return "$played, of which ${savedThatBreak.size} ${if (savedThatBreak.size == 1) "breaks" else "break"} a rule. Nothing else was searched."
    }

    private fun asSentence(text: String): String = text.replaceFirstChar { it.uppercase() }

    private fun runAlone(history: HistoryResult): String = "To run it alone, change no code: ${test.commandWith(REPLAY_VARIABLE, "\"${id(history)}\"")}"

    /** The rules that [history] breaks besides [broken], a line each. */
    private fun otherRules(history: HistoryResult, broken: Broken): List<String> {
        val here = history.broken.filter { it !== broken }
        if (here.isEmpty()) return emptyList()
        return listOf("The same history breaks ${if (here.size == 1) "another rule" else "${here.size} other rules"}:") +
            here.map { "  - ${it.rule}. ${whose(it)} It broke after step ${it.after}. Found: ${it.found.trimEnd('.')}." }
    }

    /** What was found of [other], which [history] broke, and what to do about it, in a report with the findings [above] it. */
    private fun foundBelow(above: List<Pair<HistoryResult, Broken>>, history: HistoryResult, other: Broken): List<String> =
        listOf("Found: ${other.found.trimEnd('.')}.") + told(history) + "What to do: ${adviceBelow(above, history, other)}"

    /**
     * What to do about [other], which [history] broke, in a report with the findings [above] it: one cause has one repair. The repair
     * for a stop is also that for a commit that lost its answer, and not the other way: a `catch` that looks again runs in no stop.
     */
    private fun adviceBelow(above: List<Pair<HistoryResult, Broken>>, history: HistoryResult, other: Broken): String {
        val stops = history.faults.none(::breaksCommit)
        val same = above.firstOrNull { (one, broken) -> broken.hidden != null && broken.hidden == other.hidden && !(stops && one.faults.any(::breaksCommit)) }
        if (same != null) {
            return "Nothing besides the repair for ${id(same.first)} above. Both times ${other.hidden?.commit} was carried out, its answer did not get out, and the " +
                "repeat was told the same, so the cause is one. Run the test again after it."
        }
        if (above.none { (one, _) -> one === history }) return other.advice
        return "${other.advice} The history is that of ${id(history)} above: repair that finding first and run the test again, as this one may be gone then."
    }

    private fun waitedFor(wait: WaitInVain): String =
        "Slow: \"${wait.call}\" waited ${wait.time} for an answer after the process had stopped on another thread, \"${wait.thread}\", and the search could not end " +
            "that wait. Give the client in the call a short time limit: what it waits for never comes."

    /** What the callers of [history] heard last, and what the call that was cut changed when it was made again. */
    private fun told(history: HistoryResult): List<String> =
        if (!history.stopsAtCommits) emptyList() else listOfNotNull("Told at last: ${history.told}.".takeIf { history.told.isNotEmpty() }, history.changedByRepeat)

    private fun whose(broken: Broken, inAnotherWay: Boolean = false): String =
        "This is ${if (broken.rule in WriteRules.all) "a rule of Kait" else "your rule"}${if (inAnotherWay) ", broken in another way" else ""}."

    /** The line for the [ways] of one rule that the report does not show; null when it shows all. */
    private fun moreWays(ways: List<Pair<HistoryResult, Broken>>): String? {
        val rule = ways.firstOrNull()?.second?.rule ?: return null
        return "The rule \"$rule\" breaks in ${ways.size} more ${if (ways.size == 1) "way, with" else "ways, each with"} another message. To read one, run it alone " +
            "with $REPLAY_VARIABLE: ${ways.take(SHOWN).joinToString { (history, _) -> id(history) }}${if (ways.size > SHOWN) ", ..." else "."}"
    }

    private fun stepsUntilBroken(history: HistoryResult): List<String> = historyLines(history, history.steps.take(history.broken.maxOf { it.after }))

    private fun passed(clean: HistoryResult, singles: Int, allSingles: Int, pairs: Int, allPairs: Int): SearchReport {
        val text = buildString {
            appendLine(noRowChanged(clean, plan)?.let { "$it " }.orEmpty() + played(clean, singles))
            if (nothing == null) commitsNamed(clean)?.let { appendLine(it) }
            established(clean).forEach { appendLine(it) }
            if (nothing != null) {
                appendLine("${plan.entry}: no counterexample in the ${saved.size} replayed ${if (saved.size == 1) "history" else "histories"}. Nothing was searched ($nothing).")
                for (history in replayed) historyLines(history, history.steps).forEach { appendLine(it) }
            } else {
                appendLine("${plan.entry}: no counterexample found in ${1 + saved.size + singles + pairs} histories of these kinds:")
                val (files, others) = saved.partition { it.file != null }
                appendLine(
                    "  1 without a fault" + (if (files.isEmpty()) "" else ", ${files.size} kept in ${folder!!.historiesDir}") +
                        if (others.isEmpty()) "" else ", ${others.size} replayed",
                )
                appendLine("  $singles of $allSingles with one fault")
                appendLine("  $pairs of $allPairs with two faults, seed $seed")
                appendLine("Faults in them:")
                kinds.entries.sortedBy { it.key }.forEach { (kind, count) -> appendLine("  $count x ${kind.id}: ${if (plan.effectsOnly) kind.ofEffects else kind.says}") }
            }
            if (keptThatHold.isNotEmpty()) {
                val one = keptThatHold.size == 1
                appendLine(
                    "The kept ${if (one) "history was" else "histories were"} played first and ${if (one) "breaks" else "break"} no rule of this search any more: " +
                        "${keptThatHold.joinToString("; ")}." + if (keptWasTold) TOLD_NOW else "",
                )
            }
            differentAnswers?.let { appendLine(it) }
            rowsNotCompared(clean)?.let { appendLine(it) }
            waitedInVain?.let { appendLine(waitedFor(it)) }
            if (notReached.isNotEmpty()) appendLine("Never reached: ${notReached.joinToString()}. The rest of that history ran.")
            if (withFewerEffects > 0) {
                appendLine(
                    "In $withFewerEffects of them fewer writes took effect than without a fault. No built-in rule forbids that; if yours does, add " +
                        "${plan.code.invariant}. To read one, run it alone with $REPLAY_VARIABLE" +
                        (if (fewerWithOneFault.isEmpty()) "." else ": ${fewerWithOneFault.take(SHOWN).joinToString()}${if (fewerWithOneFault.size > SHOWN) ", ..." else "."}"),
                )
            }
            more?.let {
                appendLine(
                    "In $withMoreEffects of them more writes took effect than without a fault, and none was seen to be the same write under a second " +
                        "key${if (plan.repeatable.isEmpty()) "" else ", but for what the scenario calls repeatable: ${plan.repeatable.joinToString()}"}. If one is too many, add ${plan.code.invariant}. To read one, run it alone with $REPLAY_VARIABLE: ${id(it)}.",
                )
            }
            if (withOtherAnswers > 0) {
                appendLine(
                    "In $withOtherAnswers of them a caller was told something else than without a fault, which sameAnswer of the scenario accepts: " +
                        "${calledTheSame.joinToString { "\"$it\"" }}.",
                )
            }
            hidden?.let {
                appendLine(
                    "In $withHiddenCommit of them a call answered as usual although a commit of it had failed and never arrived, and no later call was told " +
                        "otherwise. If that change matters, let a later call read it, or add ${plan.code.invariant}. To read one, run it alone with $REPLAY_VARIABLE: ${id(it)}.",
                )
            }
            if (clean.effectsOutsideWrites > 0 && !withoutKait(clean)) {
                appendLine("${clean.effectsOutsideWrites} effects came from outside any stored write; only their number and their keys were checked.")
            }
            append(notSearchedText((allSingles - singles) to (allPairs - pairs)))
        }
        val possible = if (plan.effectsOnly) {
            WriteRules.ofEffects.filter { it != WriteRules.REFUSED_TOOK_NO_EFFECT || wrapsCalls && FaultKind.Lost in kinds }
        } else {
            (WriteRules.all - WriteRules.REFUSED_TOOK_NO_EFFECT).filter {
                (it != WriteRules.EVERY_CALL_ENDS || FaultKind.Hang in kinds) && (it != WriteRules.STOP_CHANGES_NO_ANSWER || clean.stopsAtCommits)
            }
        }
        val checked = possible.filter { it != WriteRules.FAILED_COMMIT_MISLEADS_NOBODY || brokeCommits }
        val otherAnswers = plan.sameAnswers.keys.map { "other answers of $it" }.toSet()
        val rules = if (nothing != null) emptyList() else checked + plan.invariants.map { it.rule }
        val covered = Searched(
            clean.configurations?.documents, clean.configurations?.unread, rules.distinct(), kinds.keys.sorted().map { it.id },
            1 + saved.size + singles + pairs, seed, notSearched((allSingles - singles) to (allPairs - pairs)), nothing,
            except = mapOf(
                WriteRules.NOT_UNDER_TWO_KEYS to plan.repeatable,
                WriteRules.STOP_CHANGES_NO_ANSWER to otherAnswers,
                WriteRules.FAILED_COMMIT_MISLEADS_NOBODY to otherAnswers,
            ),
            cut = endedEarly,
        )
        return SearchReport(false, text, histories, covered)
    }

    /**
     * What each commit did in [clean], the history without a fault, so that a reader sees when a search stopped only at commits that
     * changed nothing. Null when the application made no commit through `stopping`.
     */
    private fun commitsNamed(clean: HistoryResult): String? {
        if (clean.commits.isEmpty()) return null
        val left = clean.commitWork.drop(SHOWN)
        val idle = left.count { !it.work.changedRows }
        return "Without a fault the commits were: ${clean.commits.values.take(SHOWN).joinToString()}" +
            (if (left.isEmpty()) "." else ", and ${left.size} more that are not named here, of which $idle changed no row.")
    }

    /** The first line of a pass: what was played, and which search answers the question it leaves open. */
    private fun played(clean: HistoryResult, singles: Int): String {
        if (alone) return "${first}Only these ran: ${saved.joinToString { it.text }}. To search, run the test without it${test.again}."
        if (nothing != null) {
            val which = listOfNotNull("the kept histories".takeIf { kept.isNotEmpty() }, "the histories of replay".takeIf { replay.isNotEmpty() })
            return "Only ${which.joinToString(" and ")} were played, and nothing was searched ($nothing)."
        }
        if (plan.effectsOnly) return "${plan.entry}, effects only: no record of the service was read. ${playedEffects(clean, singles)}"
        if (clean.stopsAtCommits) return playedStops(clean, singles) + if (clean.toolWrites == 0) "" else " ${playedModel(clean, singles)}"
        return playedModel(clean, singles)
    }

    private fun playedModel(clean: HistoryResult, singles: Int): String {
        if (clean.toolWrites == 0) return "The calls of the scenario were made in its order, and no tool call of a model stored a write. $OTHER_ORDERS"
        val ran = singlesOf(clean).take(singles).mapNotNull { clean.secondAsks[it.fault] }.toSet().size
        val twice = when (ran) {
            clean.toolWrites -> "once more for each write"
            0 -> "for no write a second time"
            else -> "once more for $ran of ${clean.toolWrites} writes"
        }
        val why = if (ran < clean.toolWrites) " (only a FakeModel that is asked for a reply after the write asks again, within the budget)" else ""
        return "The model asked as your script says, and $twice$why. $OTHER_ORDERS"
    }

    /** The first line of a pass of an application that was stopped at its own commits. */
    private fun playedStops(clean: HistoryResult, singles: Int): String =
        "Stopped before and after ${count(clean, singles, "commit", FaultKind.StopAfter, "commit")} and after ${count(clean, singles, "answer", FaultKind.StopAfterAnswer)}, " +
            "then started again; callers without an answer asked again.${playedLost(clean, singles)} Not played: $COMMIT_NOT_PLAYED; two callers at " +
            "once${notCompared()}. ${notRebuilt()}"

    /** The commits and wrapped calls that lost their answer, and the commits that did not arrive, as a sentence after another one. */
    private fun playedLost(clean: HistoryResult, singles: Int): String {
        fun all(kind: FaultKind, event: String) = clean.candidates.count { it.fault.kind == kind && it.fault.event == event }
        val writing = all(FaultKind.Lost, PlannedFault.COMMIT)
        val commit = if (writing == all(FaultKind.StopAfter, PlannedFault.COMMIT)) "commit" else "writing commit"
        val answers = listOfNotNull(
            count(clean, singles, commit, FaultKind.Lost, PlannedFault.COMMIT).takeIf { writing > 0 },
            count(clean, singles, "wrapped call", FaultKind.Lost, "act").takeIf { wrapsCalls },
        )
        val lost = listOfNotNull(
            "the answer of ${answers.joinToString(" and ")}".takeIf { answers.isNotEmpty() },
            "${count(clean, singles, "commit", FaultKind.Unsent, PlannedFault.COMMIT)} before it arrived".takeIf { ownDatabase },
        )
        return if (lost.isEmpty()) "" else " Lost ${lost.joinToString(", and ")}."
    }

    /** What the first line of a pass of [verifyEffects] says after its name: what was played, what was not, and what outlived a stop. */
    private fun playedEffects(clean: HistoryResult, singles: Int): String {
        val points = listOfNotNull(
            count(clean, singles, "commit", FaultKind.StopAfter, "commit").takeIf { ownDatabase },
            count(clean, singles, "wrapped call", FaultKind.StopAfter, "act").takeIf { wrapsCalls },
        )
        val left = listOfNotNull(
            COMMIT_NOT_PLAYED.takeIf { clean.gotDatabase },
            "a wrapped call that never arrives or takes effect late".takeIf { wrapsCalls },
            "a write outside the database, which actBlocking(...) would wrap".takeIf { !wrapsCalls },
            "a caller who has an answer and asks again",
            "two callers at once",
        )
        return "Stopped before and after ${points.joinToString(" and ")}, and after ${count(clean, singles, "answer", FaultKind.StopAfterAnswer)}, then started " +
            "again; callers without an answer asked again.${playedLost(clean, singles)} Not played: ${left.joinToString("; ")}${notCompared()}. ${notRebuilt()}"
    }

    /** How many of the places where [kind] can happen the search came to; [event] when only those of one event count. */
    private fun count(clean: HistoryResult, singles: Int, what: String, kind: FaultKind, event: String? = null): String {
        fun Candidate.counts() = fault.kind == kind && (event == null || fault.event == event)
        val ran = singlesOf(clean).take(singles).count { it.counts() }
        val all = clean.candidates.count { it.counts() }
        return if (ran == all) "each $what ($all)" else "$ran of $all ${what}s"
    }

    private fun notCompared(): String =
        if (unsteady.isEmpty()) "" else "; what ${unsteady.joinToString { "\"$it\"" }} answers, which differs from run to run"

    private fun notRebuilt(): String {
        val block = if (plan.restart == null) plan.code.appCall else plan.code.restart
        val left = if (builtNothingNew) "the application itself: it gave back the same object, whose memory outlived every stop" else "static fields, files, threads and other systems"
        return "Not rebuilt by $block: $left." +
            if (behindUnknown) " It gave a proxy that does not say which object is behind it: check that a new process gets a new one." else ""
    }

    /** Whether no part of the application runs on Kait, as far as its store shows. */
    private fun withoutKait(clean: HistoryResult): Boolean = clean.stopsAtCommits && clean.runs.isEmpty()

    private fun historyLines(result: HistoryResult, steps: List<String>): List<String> =
        listOf("The history${if (result.faults.isEmpty()) "" else ", ${id(result)}"}:") +
            steps.mapIndexed { index, step -> "  ${index + 1}. ${ended(step)}" }

    /** [step] with the full stop it ends in, unless it was cut. */
    private fun ended(step: String): String = if (step.endsWith("...")) step else "$step."

    /** [faults] as a history is named, with what the commits among them did. */
    private fun named(faults: List<PlannedFault>): String = faults.joinToString(" + ") { "$it" + commits["${it.event}#${it.nth}"]?.let { did -> did.substring(did.indexOf(" ")) }.orEmpty() }

    private fun id(result: HistoryResult): String = if (result.faults.isEmpty()) "no fault" else result.faults.joinToString(" + ")

    /** The first lines of a report: what the application's configuration leaves open, read from the history without a fault. */
    private fun established(from: HistoryResult): List<String> {
        if (from.stopsAtCommits && from.runs.isEmpty()) return emptyList()
        val read = from.configurations ?: cleanConfigurations ?: return emptyList()
        return notEstablishedLines(read.documents, read.unread, plan.keyLifetime)
    }

    private fun notSearchedText(left: Pair<Int, Int>?): String =
        "Not searched:\n" + notSearched(left).joinToString("\n") { "  - $it" }

    private fun notSearched(left: Pair<Int, Int>?): List<String> = buildList {
        if (left != null && left.first > 0 && budget > 0) add("${left.first} histories with one fault, beyond budget = $budget")
        if (left != null && left.second > 0) {
            add(
                "${left.second} histories with two faults, " +
                    if (endedEarly) "as $realTimeLimit were over${if (plan.effectsOnly) "" else ": delays really wait in runBlocking; run the test in runTest"}" else "beyond budget = $budget",
            )
        }
        add("three faults or more in one history")
        if (!virtualTime && !plan.effectsOnly) add("an outside call that is never answered; run the test in runTest for that")
        add("a real kill of the process: here finally blocks still run")
        add("two processes, or two calls, at the same time")
        if (if (plan.effectsOnly) ownDatabase else stopsAtCommits) {
            add("a commit that does not go through stopping(...), and a stop in the middle of a batch in auto-commit mode")
            add("a commit that the database refuses, and a database that is still away after a connection to it broke")
        }
        if (setUps.isNotEmpty()) add("a fault while a new connection sets itself up as the ones before it did, which the histories leave out: ${setUps.joinToString()}")
        if (plan.effectsOnly) {
            add("a write that leaves the database and is in no actBlocking(...)")
            add("an outside call that never arrives, is never answered or takes effect late, an outside system that has forgotten a key, and a caller who has an answer and asks again")
            return@buildList
        }
        if (wrapsCalls) add("a call in act(key) { } or actBlocking(key) { } that never arrives, is never answered or takes effect late; act(key, answer) plays these")
        add("an outside call that takes effect later than 60 seconds, or after the lease of its write")
        add("faults of other systems than the store and `system`${if (ownDatabase) "" else ", such as the application's own database"}")
        add(LAMBDAS_NOT_EXAMINED)
    }

    private companion object {
        val PROBE = 40.milliseconds
        const val OTHER_ORDERS = "Other orders of calls: searchMoves."
        const val COMMIT_NOT_PLAYED = "a commit that the database refuses"
        const val TOLD_NOW = " That is what the callers are told now; whether it is right, the search does not know."
        const val SHOWN = 8

        /** In how many ways a report shows one rule broken, each with its steps. */
        const val WAYS_SHOWN = 3
        const val LONGEST_TOLD = 300
        val answered = Regex(", which (returns|throws) .*")
        val stops = setOf(FaultKind.StopBefore, FaultKind.StopAfter, FaultKind.StopAfterAnswer, FaultKind.StopInFlight)
    }
}
