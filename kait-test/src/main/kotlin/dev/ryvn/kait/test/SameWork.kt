package dev.ryvn.kait.test

/**
 * What the commit [number] did to the [database] of that name, in the call named [call], which is null while the service
 * starts, and which was call [callNumber] of the history. [work] is complete once the call has ended.
 */
internal class CommitWork(val number: String, val database: String?, val call: String?, val callNumber: Int, val work: SqlWork) {
    /** Whether the database carried it out. */
    var stored: Boolean = false

    /** What it did, with the number of rows, and first what [other] did not do the same. */
    fun besides(other: CommitWork): String = number + (if (database == null) "" else " in $database") + " (${work.besides(other.work)})"
}

private const val SHOWN = 3

/** How much of an answer stands before the place where it parts from another one. */
private const val BEFORE = 40

private fun shown(commits: List<CommitWork>): String =
    commits.take(SHOWN).joinToString { it.besides(it) } + if (commits.size > SHOWN) " and ${commits.size - SHOWN} more" else ""

/** The changes that [commits] of a repeat made to rows although the call had stored them [before], when it was cut; none of a commit for Kait alone. */
internal fun committedAgain(commits: List<CommitWork>, before: List<CommitWork>): List<String> =
    commits.filter { it.work.changedRows && !it.work.onlyKait }.flatMap { it.work.ownRowChanges }.distinct().filter { change -> before.any { change in it.work.changes } }

/**
 * What [call] changed when it was made again, [times] times, after it had been cut: the [commits] that were stored then, as far
 * as their statements show, and the wrapped calls that took effect, of which there are [effects]. [before] is what the call had
 * stored when it was cut.
 */
internal fun changedByRepeat(call: String, times: Int, commits: List<CommitWork>, before: List<CommitWork>, effects: Int): String {
    val own = commits.filterNot { it.work.onlyKait }
    val changed = own.filter { it.work.changedRows }
    val again = committedAgain(commits, before)
    val rows = when {
        changed.any { it.work.countedRows } -> shown(changed)
        changed.isNotEmpty() -> "maybe a row: ${shown(changed)}"
        own.isNotEmpty() -> "no row, as far as the statements show: ${shown(own)}"
        commits.isNotEmpty() -> "no row but those that Kait keeps"
        else -> "no row, as nothing was committed"
    }
    return "What the ${if (times == 1) "repeat" else "$times repeats"} of \"$call\" changed: $rows." +
        (if (again.isEmpty()) "" else " Committed before the repeat too: ${again.joinToString()}.") +
        if (effects == 0) "" else " Calls to the outside system that took effect: $effects."
}

/** What to do when a history began with the rows that the one before it left. */
private fun putBack(code: TestCode): String =
    "Put every row back to its start inside kept: delete it and insert it again, as an INSERT that passes over a row which is there leaves it changed. " +
        "Or give each history a database of its own: ${code.appOnDatabase}."

/** How many events [first] and [second] have the same before they part. */
private fun together(first: HistoryResult, second: HistoryResult): Int = first.events.zip(second.events).takeWhile { (one, other) -> one == other }.size

/**
 * Why nothing can be searched when a commit did something else in the [second] of two runs without a fault than in the
 * [first], and they had not parted before. The search takes an answer that differs between them for one that always does, such
 * as an id or a time, and compares it no more. That is right only when both began with the same rows: a service whose second
 * run finds its work done would pass whatever it tells. Null when each commit did the same.
 */
internal fun otherWork(first: HistoryResult, second: HistoryResult, code: TestCode): String? {
    val (one, other) = first.commitWork.zip(second.commitWork).firstOrNull { (one, other) -> one.database != other.database || one.work.did != other.work.did } ?: return null
    if (first.events.indexOf(one.number) >= together(first, second)) return null
    val at = first.heard.zip(second.heard).indexOfFirst { (one, other) -> one != other }
    return buildString {
        appendLine("${one.number} did not do the same in two runs without a fault, so a run with a stop has nothing to be compared with.")
        appendLine("The first commit that differs:")
        appendLine("  first run:   ${one.besides(other)}")
        appendLine("  second run:  ${other.besides(one)}")
        if (at >= 0) {
            appendLine("The first answer that differs:")
            appendLine("  first run:   ${first.heard[at]}")
            appendLine("  second run:  ${second.heard[at]}")
        }
        append("Compared: the verb and the table of each change, and how many rows it touched")
        val uncounted = uncounted(first.commitWork + second.commitWork)
        appendLine(if (uncounted.isEmpty()) "." else ", but for ${uncounted.joinToString()}, of which the driver did not say it.")
        append("What to do: most likely the second run met the rows as the first one left them. ${putBack(code)} ")
        append(
            "If the rows are at their start each time, look in the service for a random choice, for a change that only the time decides, for two commits at the " +
                "same moment, or for something that outlives a history, such as a static field. An answer may be another one in each run, such as an id or a " +
                "time; what a commit does may not.",
        )
    }
}

/** What to do besides when the first event in which [first] and [second] differ is a commit; empty when it is not. */
internal fun commitThatOneHas(first: HistoryResult, second: HistoryResult, code: TestCode): String {
    val at = together(first, second)
    val differ = listOfNotNull(first.events.getOrNull(at), second.events.getOrNull(at))
    return if (differ.none { it.startsWith("commit#") }) "" else "\nA commit that only one of the runs has means most often that the second met the rows as the first one left them. ${putBack(code)}"
}

/**
 * What the first line of a pass begins with when the calls of [clean], the history without a fault, changed no row, so that no
 * stop came between a change and its answer; null when one did, or when there were other places to stop at.
 */
internal fun noRowChanged(clean: HistoryResult, plan: WritePlan<*>): String? {
    val ofCalls = clean.commitWork.filter { it.call != null }
    if (clean.commitWork.isEmpty() || ofCalls.any { it.work.changedRows }) return null
    if (clean.runs.isNotEmpty() || clean.candidates.any { it.fault.event == "act" }) return null
    val commits = if (ofCalls.isEmpty()) "none of them made a commit" else shown(ofCalls)
    return "${plan.entry}: this pass may say little. No call changed a row, as far as the statements show: $commits. If one should, an earlier run may have " +
        "left that row changed: put every row back to its start inside kept, or give each history a database of its own."
}

/** What a pass says when the driver did not tell of every change of [clean] how many rows it changed; null when it did. */
internal fun rowsNotCompared(clean: HistoryResult): String? {
    val uncounted = uncounted(clean.commitWork).ifEmpty { return null }
    return "The driver gave no number of rows for ${uncounted.joinToString()}, so of that only the verb and the table were compared in the two runs without a " +
        "fault. Rows that an earlier history left changed would not show there: put every row back to its start inside kept."
}

/**
 * The answers of [calls] in [first] and [second], the two runs without a fault, which differ, so that a pass compared none of
 * them. A reader sees what the search cannot: whether that is an id or a time, or a service that found its work done.
 */
internal fun answersNotCompared(calls: Set<String>, first: HistoryResult, second: HistoryResult): String? {
    if (calls.isEmpty() || !first.stopsAtCommits) return null
    val both = calls.take(SHOWN).joinToString("; ") { call ->
        val (one, other) = apart(first.answers[call]?.said, second.answers[call]?.said)
        "\"$call\" was $one in the first and $other in the second"
    } + if (calls.size > SHOWN) "; and ${calls.size - SHOWN} more" else ""
    return "Two runs without a fault got different answers: $both. So what ${if (calls.size == 1) "this call answers" else "these calls answer"} after a stop was " +
        "not compared. That is right for an id or a time. If the second run met rows that the first one left, this pass misses faults: put every row back to its " +
        "start inside kept."
}

/** What was told in [one] and in [other], cut so that the place where the two part can be seen. */
private fun apart(one: String?, other: String?): Pair<String, String> {
    val from = if (one == null || other == null || brief(one) != brief(other)) 0 else one.commonPrefixWith(other).length - BEFORE
    fun told(said: String?) = when {
        said == null -> "refused"
        from <= 0 -> "told ${brief(said)}"
        else -> "told " + brief((if (said.startsWith('"')) "\"..." else "...") + said.drop(from))
    }
    return told(one) to told(other)
}

private fun uncounted(commits: List<CommitWork>): List<String> = commits.flatMap { commit -> commit.work.uncounted.map { "$it (${commit.number})" } }.distinct()
