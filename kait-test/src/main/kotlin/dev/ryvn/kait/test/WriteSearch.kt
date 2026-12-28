@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test

import dev.ryvn.kait.ExperimentalKaitApi
import kotlinx.coroutines.delay
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** What a search came to: [text] is for the screen, and [failed] says whether it holds a counterexample or a usage error. */
/** [searched] is what a search without a counterexample covered, for the baseline. */
internal class SearchReport(val failed: Boolean, val text: String, val histories: Int, val searched: Searched? = null)

/**
 * Searches the histories of [plan] breadth first: [replay], the one without a fault, every one with one fault, then those
 * with two in an order that [seed] decides, until [budget] histories have run. So the first counterexample has the fewest
 * faults there are, and the same arguments give the same search. Where delays really wait it starts no more pairs after
 * [realTimeLimit], which its report says. With [alone] the histories of [replay] came from [REPLAY_VARIABLE]: only they
 * run, and the first line of the report says that nothing was searched. The histories kept in [folder] run before those of
 * [replay], unless [alone], and a counterexample is kept there.
 */
internal class WriteSearch<A>(
    private val plan: WritePlan<A>,
    private val replay: List<String>,
    budget: Int,
    private val seed: Long,
    private val realTimeLimit: Duration = 60.seconds,
    private val alone: Boolean = false,
    private val folder: KeptFolder? = null,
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
    private var more: HistoryResult? = null
    private val replayed = mutableListOf<HistoryResult>()
    private val notReached = mutableListOf<String>()
    private var cleanConfigurations: Configurations? = null

    /** Whether commits in the application's own database are among the events. */
    private var ownDatabase = false

    /** Why the test has to say keyLifetime; a counterexample with as many faults goes before it. */
    private var lifetimeUnsaid: String? = null

    suspend fun run(): SearchReport {
        val keptFaults = kept.map(::faultsOf)
        val planned = replay.map { PlannedFault.parseAll(it) }
        if (budget == 0 && planned.isEmpty() && kept.isEmpty()) return unusable("budget is 0 and replay is empty, so there is nothing to run. Leave budget out.")
        virtualTime = delaysAreSkipped()

        val clean = history(emptyList(), null)
        cleanConfigurations = clean.configurations
        ownDatabase = "commit#1" in clean.events
        clean.misuse?.let { return unusable(it) }
        clean.broken?.let { return counterexample(listOf(clean), "The search ended at this history.") }
        unusableScenario(clean)?.let { return unusable(it) }
        val again = history(emptyList(), clean)
        if (again.events != clean.events) return unusable(notTheSame(clean, again))

        for ((faults, one) in keptFaults.zip(kept)) {
            val result = history(faults, clean)
            if (leavesLifetimeOpen(result)) continue
            result.misuse?.let { return unusable(it) }
            if (faults.first() !in result.fired) return unusable(cannotBegin(one, faults, clean))
            if (result.broken != null) return counterexample(listOf(result), "It was played first, as every kept history is; nothing else was searched.")
            replayed += result
            faults.filter { it !in result.fired }.forEach { notReached += "$it of \"${one.replay}\"" }
        }
        for ((faults, text) in planned.zip(replay)) {
            val result = history(faults, clean)
            if (leavesLifetimeOpen(result)) continue
            result.misuse?.let { return unusable(it) }
            if (faults.first() !in result.fired) {
                val without = without(faults, clean)
                return unusable(
                    if (alone) {
                        "$REPLAY_VARIABLE names \"$text\", and $without If the report of another test named it, run only that test. If " +
                            "it was this one, the scenario changed since: unset the variable and search again."
                    } else {
                        "the replayed history \"$text\" does not happen any more: $without The scenario changed since the report; take " +
                            "the history out of replay and search again."
                    },
                )
            }
            if (result.broken != null) return counterexample(listOf(result), "It was replayed; nothing else was searched.")
            replayed += result
            faults.filter { it !in result.fired }.forEach { notReached += "$it of \"$text\"" }
        }
        return search(clean)
    }

    private suspend fun search(clean: HistoryResult): SearchReport {
        val singles = clean.candidates.map { listOf(it.fault) }
        val oneFault = mutableListOf<HistoryResult>()
        for (faults in singles.take(budget)) {
            val result = counted(faults, clean)
            if (!leavesLifetimeOpen(result)) unusableResult(result)?.let { return unusable(it) }
            oneFault += result
        }
        val level = "one fault: ${oneFault.size} of ${singles.size}"
        val found = oneFault.filter { it.broken != null }
        if (found.isNotEmpty()) {
            return counterexample(found, "Searched: every history with $level, of which ${found.size} ${if (found.size == 1) "breaks" else "break"} a rule. Those with two faults come once these pass.")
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
            unusableResult(result)?.let { return unusable(it) }
            if (result.broken != null) {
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
     * shuffles the pairs of two kinds, and the kinds take turns, so a small budget still holds some of each.
     */
    private fun pairsOf(oneFault: List<HistoryResult>): List<List<PlannedFault>> {
        val byKinds = LinkedHashMap<Pair<FaultKind, FaultKind>, MutableList<List<PlannedFault>>>()
        for (first in oneFault) {
            val fault = first.faults.single()
            val at = first.fired.getValue(fault)
            if (first.candidates.any { it.fault == fault && it.sameAsBefore }) continue
            for (second in first.candidates) {
                if (second.position <= at || second.sameAsBefore) continue
                byKinds.getOrPut(fault.kind to second.fault.kind) { mutableListOf() } += listOf(fault, second.fault)
            }
        }
        val random = Random(seed)
        val queues = byKinds.values.map { it.shuffled(random) }.shuffled(random)
        return (0 until (queues.maxOfOrNull { it.size } ?: 0)).flatMap { round -> queues.mapNotNull { it.getOrNull(round) } }
    }

    private suspend fun history(faults: List<PlannedFault>, clean: HistoryResult?): HistoryResult =
        WriteHistory(plan, faults, clean, virtualTime).run().also { histories++ }

    private suspend fun counted(faults: List<PlannedFault>, clean: HistoryResult): HistoryResult {
        val result = history(faults, clean)
        for (kind in faults.map { it.kind }.toSet()) kinds[kind] = (kinds[kind] ?: 0) + 1
        if (result.broken == null && result.effects.size < clean.effects.size) {
            withFewerEffects++
            if (faults.size == 1) fewerWithOneFault += faults
        }
        if (result.broken == null && result.effects.size > clean.effects.size) {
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
        PlannedFault.parseAll(one.replay)
    } catch (unread: IllegalArgumentException) {
        throw folder!!.notPlayed(one.file, unread.message.orEmpty().trimEnd('.'), unread)
    }

    private fun without(faults: List<PlannedFault>, clean: HistoryResult): String =
        "the scenario has no ${faults.first().event}#${faults.first().nth}. It has ${clean.events.joinToString()}."

    private fun cannotBegin(one: KeptHistory, faults: List<PlannedFault>, clean: HistoryResult): String =
        "the kept history ${one.file} can no longer begin. It is \"${one.replay}\", and ${without(faults, clean)} If the application or the " +
            "scenario changed on purpose, so that this cannot happen any more, delete the file; the review sees that. If not, look for what " +
            "took the event away. If another test keeps its files in ${folder!!.dir}, pass a folder of its own to each."

    private fun unusableScenario(clean: HistoryResult): String? = when {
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

    private fun unusableResult(result: HistoryResult): String? = result.misuse ?: result.faults.firstOrNull { it !in result.fired }?.let {
        "the scenario does not go the same way each time: ${it.event}#${it.nth} came in one history and not in the next. Script the " +
            "model with FakeModel.byRound or byPrompt, and use no random choice and no shared state between histories."
    }

    private fun notTheSame(one: HistoryResult, other: HistoryResult): String {
        val at = one.events.zip(other.events).indexOfFirst { (a, b) -> a != b }.let { if (it < 0) minOf(one.events.size, other.events.size) else it }
        return "the scenario does not go the same way each time, even without a fault: event ${at + 1} was ${one.events.getOrNull(at) ?: "missing"} " +
            "and then ${other.events.getOrNull(at) ?: "missing"}. Build everything the application keeps inside the app block, script the " +
            "model with FakeModel.byRound or byPrompt, and use no random choice."
    }

    private fun unusable(why: String): SearchReport = SearchReport(true, "${first}verifyWrites cannot search: $why", histories)

    // ---- The report ----

    private fun counterexample(found: List<HistoryResult>, searched: String): SearchReport {
        val byRule = found.groupBy { it.broken!!.rule }.values.map { same -> same.minBy { it.broken!!.after } }
        val shortest = byRule.minWith(compareBy({ it.broken!!.rank }, { it.broken!!.after }))
        val broken = shortest.broken!!
        val steps = historyLines(shortest, shortest.steps.take(broken.after))
        val where = if (shortest.faults.isEmpty()) null else folder?.keep(broken.rule, id(shortest), steps)
        val text = buildString {
            // Whatever shows one line of a failure, such as a list of failed tests, shows this one.
            appendLine(
                "${first}verifyWrites found a counterexample. Broken rule: ${broken.rule}. " +
                    "This is ${if (broken.rule in WriteRules.all) "a rule of Kait" else "your rule"}. " +
                    when {
                        shortest.faults.isEmpty() -> "It breaks without a fault."
                        where?.file != null -> "Its history is in ${where.file}"
                        else -> "Replay it with replay = listOf(\"${id(shortest)}\")"
                    },
            )
            appendLine("Found: ${broken.found.trimEnd('.')}.")
            appendLine("What to do: ${broken.advice}")
            folder?.changedSettings(cleanConfigurations?.documents)?.forEach { appendLine(it) }
            if (shortest.faults.isNotEmpty()) {
                appendLine(
                    where?.says
                        ?: "Add  replay = listOf(\"${id(shortest)}\")  to verifyWrites(...) and leave it there: it runs first, and the search goes on after it.",
                )
                appendLine("To run it alone, change no code: $REPLAY_VARIABLE=\"${id(shortest)}\" ./gradlew test --rerun --tests \"<this test>\"")
            } else {
                appendLine("It needs no fault: every run of the scenario breaks this rule.")
            }
            steps.forEach { appendLine(it) }
            val others = byRule.filter { it !== shortest }
            if (others.isNotEmpty()) {
                appendLine("Also broken, each with its shortest history:")
                others.forEach { appendLine("  - ${it.broken!!.rule}: ${id(it)}") }
            }
            established(found.first()).forEach { appendLine(it) }
            appendLine(searched)
            append(notSearchedText(null))
        }
        return SearchReport(true, text, histories)
    }

    private fun passed(clean: HistoryResult, singles: Int, allSingles: Int, pairs: Int, allPairs: Int): SearchReport {
        val text = buildString {
            appendLine(played(clean, singles))
            established(clean).forEach { appendLine(it) }
            if (nothing != null) {
                val count = kept.size + replay.size
                appendLine("verifyWrites: no counterexample in the $count replayed ${if (count == 1) "history" else "histories"}. Nothing was searched ($nothing).")
                for (history in replayed) historyLines(history, history.steps).forEach { appendLine(it) }
            } else {
                appendLine("verifyWrites: no counterexample found in ${1 + kept.size + replay.size + singles + pairs} histories of these kinds:")
                appendLine(
                    "  1 without a fault" + (if (kept.isEmpty()) "" else ", ${kept.size} kept in ${folder!!.historiesDir}") +
                        if (replay.isEmpty()) "" else ", ${replay.size} replayed",
                )
                appendLine("  $singles of $allSingles with one fault")
                appendLine("  $pairs of $allPairs with two faults, seed $seed")
                appendLine("Faults in them:")
                kinds.entries.sortedBy { it.key }.forEach { (kind, count) -> appendLine("  $count x ${kind.id}: ${kind.says}") }
            }
            if (notReached.isNotEmpty()) appendLine("Never reached: ${notReached.joinToString()}. The rest of that history ran.")
            if (withFewerEffects > 0) {
                appendLine(
                    "In $withFewerEffects of them fewer writes took effect than without a fault. No built-in rule forbids that; if yours does, add " +
                        "invariant(\"...\") { }. To read one, run it alone with $REPLAY_VARIABLE" +
                        (if (fewerWithOneFault.isEmpty()) "." else ": ${fewerWithOneFault.take(SHOWN).joinToString()}${if (fewerWithOneFault.size > SHOWN) ", ..." else "."}"),
                )
            }
            more?.let {
                appendLine(
                    "In $withMoreEffects of them more writes took effect than without a fault, and none was seen to be the same write under a second " +
                        "key${if (plan.repeatable.isEmpty()) "" else ", but for what the scenario calls repeatable: ${plan.repeatable.joinToString()}"}. If one is too many, add invariant(\"...\") { }. To read one, run it alone with $REPLAY_VARIABLE: ${id(it)}.",
                )
            }
            if (clean.effectsOutsideWrites > 0) {
                appendLine("${clean.effectsOutsideWrites} effects came from outside any stored write; only their number and their keys were checked.")
            }
            append(notSearchedText((allSingles - singles) to (allPairs - pairs)))
        }
        val rules = if (nothing != null) emptyList() else WriteRules.all.filter { it != WriteRules.EVERY_CALL_ENDS || FaultKind.Hang in kinds } + plan.invariants.map { it.rule }
        val covered = Searched(
            clean.configurations?.documents, clean.configurations?.unread, rules.distinct(), kinds.keys.sorted().map { it.id },
            1 + kept.size + replay.size + singles + pairs, seed, notSearched((allSingles - singles) to (allPairs - pairs)), nothing,
            except = mapOf(WriteRules.NOT_UNDER_TWO_KEYS to plan.repeatable), cut = endedEarly,
        )
        return SearchReport(false, text, histories, covered)
    }

    /** The first line of a pass: what was played, and which search answers the question it leaves open. */
    private fun played(clean: HistoryResult, singles: Int): String {
        if (alone) return "${first}Only these ran: ${replay.joinToString()}. To search, run the test without it, in Gradle with --rerun."
        if (nothing != null) {
            val which = listOfNotNull("the kept histories".takeIf { kept.isNotEmpty() }, "the histories of replay".takeIf { replay.isNotEmpty() })
            return "Only ${which.joinToString(" and ")} were played, and nothing was searched ($nothing)."
        }
        if (clean.toolWrites == 0) return "The calls of the scenario were made in its order, and no tool call of a model stored a write. $OTHER_ORDERS"
        val ran = clean.candidates.take(singles).mapNotNull { clean.secondAsks[it.fault] }.toSet().size
        val twice = when (ran) {
            clean.toolWrites -> "once more for each write"
            0 -> "for no write a second time"
            else -> "once more for $ran of ${clean.toolWrites} writes"
        }
        val why = if (ran < clean.toolWrites) " (only a FakeModel that is asked for a reply after the write asks again, within the budget)" else ""
        return "The model asked as your script says, and $twice$why. $OTHER_ORDERS"
    }

    private fun historyLines(result: HistoryResult, steps: List<String>): List<String> =
        listOf("The history${if (result.faults.isEmpty()) "" else ", ${id(result)}"}:") +
            steps.mapIndexed { index, step -> "  ${index + 1}. ${step.removeSuffix("...")}${if (step.endsWith("...")) "..." else "."}" }

    private fun id(result: HistoryResult): String = if (result.faults.isEmpty()) "no fault" else result.faults.joinToString(" + ")

    /** The first lines of a report: what the application's configuration leaves open, read from the history without a fault. */
    private fun established(from: HistoryResult): List<String> {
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
                    if (endedEarly) "as $realTimeLimit were over: delays really wait in runBlocking; run the test in runTest" else "beyond budget = $budget",
            )
        }
        add("three faults or more in one history")
        if (!virtualTime) add("an outside call that is never answered; run the test in runTest for that")
        add("a real kill of the process: here finally blocks still run")
        add("two processes, or two calls, at the same time")
        add("an outside call that takes effect later than 60 seconds, or after the lease of its write")
        add("faults of other systems than the store and `system`${if (ownDatabase) "" else ", such as the application's own database"}")
        add(LAMBDAS_NOT_EXAMINED)
    }

    private companion object {
        val PROBE = 40.milliseconds
        const val OTHER_ORDERS = "Other orders of calls: searchMoves."
        const val SHOWN = 8
    }
}
