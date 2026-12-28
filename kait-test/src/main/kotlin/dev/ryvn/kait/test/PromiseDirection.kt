package dev.ryvn.kait.test

import java.time.LocalDate

/** Which way a promise changed; [word] is how a line says it. A reader should see the looser ones first. */
internal enum class PromiseDirection(val word: String) {
    /** The application may do more than before, or less of it is checked. */
    Looser("looser"),

    /** The application may do less than before, or more of it is checked. */
    Tighter("tighter"),

    /** It changed, and neither of the two can be said. */
    Other("other"),
}

/** The fact that [key] names was [old] and is [now]; null is a side that does not have it. */
internal class PromiseChange(val key: List<String>, val old: String?, val now: String?, val direction: PromiseDirection) {
    override fun toString(): String = "${spaced(key)}  ${wasAndIsNow(old, now)}"
}

/**
 * Every fact that is not the same in [old] and [now], the looser ones first. An agent or a tool that only one side has is
 * one change, `absent -> writes` or `reads -> absent`, and so is an approval that a tool no longer has, or has now.
 *
 * Looser is: an approval from `always` to `conditional` to `none`, or one that counts over a call and no longer over the
 * turn; an `allow` rule or an idempotency key that is gone; a tool that no longer says that it writes; a higher or removed
 * limit, more retries; a restriction that is gone; a new tool or agent that writes; a fault, a rule or a kept history that
 * is gone, and a rule with more exceptions. The reverse of each is tighter, and everything else is other.
 */
internal fun promiseChanges(old: Promises, now: Promises): List<PromiseChange> {
    val before = old.facts
    val after = now.facts
    val changed = (before.keys + after.keys).filterTo(linkedSetOf()) { before[it] != after[it] }
    val oneSided = holders(before.keys).let { was -> holders(after.keys).let { its -> (was - its) + (its - was) } }
    return changed.mapTo(linkedSetOf()) { key -> holderOf(key, oneSided) ?: approvalOf(key, changed, before, after) ?: key }.map { key ->
        if (key in oneSided) {
            holderChange(key, workOf(key, before), workOf(key, after))
        } else {
            PromiseChange(key, before[key], after[key], directionOf(key, before[key], after[key]))
        }
    }.sortedWith(compareBy({ it.direction }, { it.key.joinToString(" ") }))
}

/** The words that name each agent and each tool that [keys] say something about. */
private fun holders(keys: Set<List<String>>): Set<List<String>> =
    keys.filter { it[0] == "agent" }.flatMapTo(mutableSetOf()) { listOfNotNull(it.take(2), if (it[2] == "tool") it.take(4) else null) }

/** The agent or tool in [oneSided] that [key] is about; a limit on one tool, `total:pay#1`, is about that tool. */
private fun holderOf(key: List<String>, oneSided: Set<List<String>>): List<String>? {
    if (key[0] != "agent") return null
    val tool = when (key[2]) {
        "tool" -> key.take(4)
        "limit" -> key.take(2) + "tool" + key.getOrElse(3) { "" }.substringAfter(':', "").substringBeforeLast('#')
        else -> null
    }
    return key.take(2).takeIf { it in oneSided } ?: tool?.takeIf { it in oneSided }
}

/** The approval that [key] says more about, when that is what the tool no longer has, or has now. */
private fun approvalOf(
    key: List<String>,
    changed: Set<List<String>>,
    before: Map<List<String>, String>,
    after: Map<List<String>, String>,
): List<String>? {
    if (key.size != 5 || key[2] != "tool" || !key[4].startsWith("approval-")) return null
    val approval = key.take(4) + "approval"
    return approval.takeIf { it in changed && (before[it] == "none" || after[it] == "none") }
}

private const val WRITES = "writes"

/** What the agent or tool [holder] does in [facts], or null when it is not there. */
private fun workOf(holder: List<String>, facts: Map<List<String>, String>): String? {
    val own = facts.filterKeys { it.take(holder.size) == holder }.ifEmpty { return null }
    return if (own.any { (key, value) -> key.size == 5 && key[2] == "tool" && key[4] == WRITES && value == "yes" }) WRITES else "reads"
}

private fun holderChange(holder: List<String>, old: String?, now: String?): PromiseChange {
    val direction = when (WRITES) {
        now -> PromiseDirection.Looser
        old -> PromiseDirection.Tighter
        else -> PromiseDirection.Other
    }
    return PromiseChange(holder, old, now, direction)
}

private fun directionOf(key: List<String>, old: String?, now: String?): PromiseDirection {
    if (key[0] == "rule" && old != null && now != null) {
        val (left, leaves) = exceptions(old) to exceptions(now)
        return when {
            left == leaves -> PromiseDirection.Other
            leaves.containsAll(left) -> PromiseDirection.Looser
            left.containsAll(leaves) -> PromiseDirection.Tighter
            else -> PromiseDirection.Other
        }
    }
    val before = hold(key, old)
    val after = hold(key, now)
    return when {
        before == null || after == null || scopesDiffer(key, old, now) || before == after -> PromiseDirection.Other
        after < before -> PromiseDirection.Looser
        else -> PromiseDirection.Tighter
    }
}

/** How much the [value] of [key] holds back, more for a higher number; null when it has no such order. */
private fun hold(key: List<String>, value: String?): Double? = when {
    key[0] != "agent" || key[2] == "restriction" -> if (value == null) 0.0 else 1.0
    key[2] == "limit" && key.size == 4 -> bound(value)
    key[2] == "tool" && key.size == 5 -> when (key[4]) {
        "approval" -> listOf("none", "conditional", "always").place(value ?: "none")
        "approval-counts" -> listOf("call", "turn").place(value)
        "allow", "idempotency-key", "writes" -> listOf("no", "yes").place(value ?: "no")
        "retry-max-attempts" -> bound(value ?: "1")
        "timeout-seconds" -> bound(value)
        else -> null
    }
    else -> null
}

private fun List<String>.place(value: String?): Double? = indexOf(value).takeIf { it >= 0 }?.toDouble()

/** A lower limit holds back more, and none holds back nothing. */
private fun bound(value: String?): Double? =
    if (value == null || value == "none") Double.NEGATIVE_INFINITY else value.substringBefore('/').toDoubleOrNull()?.let { -it }

/** Whether two limits count over different things, such as `8/turn` and `9/call`, so that their numbers cannot be compared. */
private fun scopesDiffer(key: List<String>, old: String?, now: String?): Boolean {
    if (key[0] != "agent" || key[2] != "limit") return false
    val (before, after) = listOf(old, now).map { it.orEmpty().substringAfter('/', "") }
    return before.isNotEmpty() && after.isNotEmpty() && before != after
}

/** What the command to accept a looser promise has in the place of the reason. */
internal const val REASON_GOES_HERE: String = "<who decided this, and why>"

/** The words that say yes and no reason, in the form [reasonRefused] compares; `why` stands for a reason in many examples. */
private val noReasons = setOf("yes", "true", "1", "ok", "why", compared(REASON_GOES_HERE))

private fun compared(reason: String): String = reason.lowercase().filter { it.isLetterOrDigit() }

/** What is wrong with [reason] as the reason for a looser promise; null when a person can read one in it. */
internal fun reasonRefused(reason: String?): String? {
    val said = compared(reason.orEmpty())
    return when {
        reason == null -> "$ACCEPT_VARIABLE is not set"
        said.isEmpty() -> "$ACCEPT_VARIABLE is blank"
        said in noReasons -> "$ACCEPT_VARIABLE is \"${reason.trim()}\", which gives no reason"
        else -> null
    }
}

/**
 * What the file holds once a person accepted, on [date], that these promises become [now]: the facts of [now], with each
 * one that got looser the [reason], and the comments that were there. Throws IllegalArgumentException when one got looser
 * and [reason] is none; a change that is tighter or other needs no reason.
 */
internal fun Promises.accepting(now: Promises, date: LocalDate, reason: String?): Promises {
    val looser = promiseChanges(this, now).filter { it.direction == PromiseDirection.Looser }
    val refusal = reasonRefused(reason)
    require(looser.isEmpty() || refusal == null) {
        buildString {
            appendLine("Nothing was accepted: $refusal, and ${if (looser.size == 1) "this promise gets" else "these promises get"} looser:")
            looser.forEach { appendLine("  $it") }
            append("Set $ACCEPT_VARIABLE to a sentence that says who decided this and why; the file keeps it for the review. If nobody decided it, undo the change.")
        }
    }
    return Promises(now.facts, accepted + looser.map { Accepted(date, it, quoted(reason.orEmpty().trim())) }).withCommentsOf(this)
}
