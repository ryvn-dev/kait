@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.manifest
import kotlinx.serialization.json.JsonObject
import java.nio.file.Path

/**
 * Compares what [agents] promise with the file `promises.txt` in [dir], without a search: the approvals, `allow` rules,
 * idempotency keys, limits, restrictions, tools and other settings of each. Use it for an agent that has no search, or to
 * check the agents that your application builds for production against the promises of the search that has
 * `keep(dir)`:
 *
 * ```
 * @Test
 * fun `the desk of production keeps the promises that were searched`() =
 *     checkPromises(Path.of("src/test/resources/kait/refund-desk"), refundDesk(productionConfig).agent)
 * ```
 *
 * Pass every agent the search ran, in the order in which their runs start: an agent before the agents it hands work to. The
 * stores and the model are not compared, since a test builds an agent on others than production does.
 *
 * It throws AssertionError when a setting changed and says in words which one, in which line, and how to accept it, as
 * [WriteScenario.keep] does. Without a file it writes one, and fails instead where the environment variable `CI` is set. It
 * throws KaitConfigurationException KAIT-E258 for a file it cannot read, and leaves that as it is.
 */
@ExperimentalKaitApi
public fun checkPromises(dir: Path, vararg agents: Agent<*>) {
    println(checkPromisesIn(Keeping.here(), dir, agents.map { it.manifest() }))
}

/** [checkPromises] of the agents with these [configurations], as [keeping] says, returning what it prints. */
internal fun checkPromisesIn(keeping: Keeping, dir: Path, configurations: List<JsonObject>): String {
    require(configurations.isNotEmpty()) { "checkPromises got no agent. Pass the agents whose promises $dir keeps: checkPromises(dir, desk.agent)." }
    val folder = KeptFolder(dir, "checkPromises", keeping)
    val old = readPromises(folder.promises)
    val settings = agentFacts(agentIn(old, dir), configurations).filterKeys { !isBuiltOn(it) }
    val agents = settings.keys.map { it[1] }.toSet()
    val rest = old?.facts.orEmpty().filterKeys { it[0] != AGENT || isBuiltOn(it) && it[1] in agents }
    return folder.settle(old, Promises(settings + rest))
}

private const val AGENT = "agent"

/** Whether [key] names what the test built the agent on, a store or a model, and not what the agent does. */
private fun isBuiltOn(key: List<String>): Boolean = key[0] == AGENT && key.getOrNull(2) in setOf("store", "model")

/** The name of the first agent: the one the file has, so that a folder can be renamed, or that of the folder [dir]. */
private fun agentIn(old: Promises?, dir: Path): String =
    old?.facts?.keys.orEmpty().filter { it[0] == AGENT }.map { plain(it[1]).replace(Regex("/\\d+$"), "") }.distinct().singleOrNull()
        ?: dir.toAbsolutePath().normalize().fileName?.toString() ?: "application"

/**
 * Compares the promises of what [searched] covered, in a search without a counterexample, with the file of this folder,
 * and returns the lines for the report. Throws AssertionError when one changed and nobody accepted it.
 */
internal fun KeptFolder.check(searched: Searched): String {
    if (searched.nothing != null) {
        val not = "The promises in $promises were not compared, because nothing was searched (${searched.nothing})."
        if (!keeping.ci) return not
        throw AssertionError("$search: $not Where $CI_VARIABLE is set, a test with keep(...) has to search. Take that out of the test: the kept histories are played first, and the search goes on after them.")
    }
    val old = readPromises(promises)
    val other = old?.let(::searchOf)
    if (other != null && other != search) {
        throw KaitConfigurationException(
            KEPT_CODE,
            "The promises in $promises are those of a test with $other, and this one uses $search. They were not compared and not written " +
                "over. Pass a folder of its own to each test, such as keep(Path.of(\"$dir-2\")) in this one.",
        )
    }
    val names = histories().map { it.name }
    val configurations = searched.configurations
    if (configurations == null && old?.facts.orEmpty().keys.any { it[0] == AGENT }) {
        throw AssertionError("$search: the settings of the agent were not compared with $promises, because the configuration of the application was not read. ${searched.unread.orEmpty()}")
    }
    val covered = if (configurations == null) Promises(searchFacts(searched, names)) else promisesOf(agentIn(old, dir), searched, names)
    val notReached = if (!searched.cut) emptyMap() else old?.facts.orEmpty().filterKeys { it[0] == "fault" } - covered.facts.keys
    val now = Promises(covered.facts + notReached)
    keeping.folders.promise(dir, Promises(now.facts.filterKeys { it[0] != "history" }))
    return settle(old, now) + (if (configurations == null) " It has no settings of an agent. ${searched.unread.orEmpty()}" else "") +
        if (notReached.isEmpty()) "" else " The time ran out before the search tried ${notReached.keys.joinToString { plain(it[1]) }}, so nothing is said about that."
}

/**
 * What a report with a counterexample says of the agent's settings that are no longer those of the file, since one of them
 * may be the cause. A file that cannot be read is no reason to hide the counterexample, and is refused once that is gone.
 */
internal fun KeptFolder.changedSettings(configurations: List<JsonObject>?): List<String> {
    val old = try {
        readPromises(promises)
    } catch (_: KaitConfigurationException) {
        null
    }
    val settings = old?.facts.orEmpty().filterKeys { it[0] == AGENT }
    if (old == null || configurations == null || settings.isEmpty()) return emptyList()
    val changed = promiseChanges(Promises(settings), Promises(agentFacts(agentIn(old, dir), configurations)))
    if (changed.isEmpty()) return emptyList()
    return listOf("Look at this first. ${if (changed.size == 1) "A promise" else "${changed.size} promises"} of this application changed since $promises was written, which may be the cause:") +
        changed.take(MAX_CAUSES).map { linesOf(it, old) }
}

private const val MAX_CAUSES = 5

/**
 * The search that wrote [promises], by the rules in it: only `verifyWrites` checks those about stored writes, and it and
 * `verifyEffects` those of Kait. Null when there are none.
 */
private fun searchOf(promises: Promises): String? {
    val rules = promises.facts.keys.filter { it[0] == "rule" }.map { plain(it[1]) }
    return when {
        rules.isEmpty() -> null
        rules.any { it in WriteRules.all - WriteRules.ofEffects } -> VERIFY_WRITES
        rules.any { it in WriteRules.ofEffects } -> VERIFY_EFFECTS
        else -> SEARCH_MOVES
    }
}

/**
 * Brings the promises of the file, [old], and those of this run, [now], together: writes a file that is not there, accepts
 * what changed when a person asks for it, and otherwise throws. It writes nothing where [Keeping.ci] is true.
 */
private fun KeptFolder.settle(old: Promises?, now: Promises): String {
    if (old == null) {
        if (keeping.ci) {
            throw AssertionError("$search: there is no $promises to compare with, and nothing is written where $CI_VARIABLE is set. Run this test on your machine, which writes the file, and commit it.")
        }
        writePromises(promises, now)
        return "The promises of this application were written to $promises. Commit the file: from now on this test fails when one of them " +
            "changes. If the file was there before, restore it from git: this one has none of its accepted reasons."
    }
    val (more, changed) = promiseChanges(old, now).partition { it.old == null && (it.key[0] != AGENT || isBuiltOn(it.key)) }
    if (changed.isEmpty() && (more.isEmpty() || keeping.reason == null || keeping.ci)) {
        return "The promises in $promises hold: none changed.${loosened(old)}" +
            if (more.isEmpty()) "" else " Not in the file yet: ${more.joinToString { spaced(it.key) }}. To add ${if (more.size == 1) "it" else "them"}, run ${command("yes")}."
    }
    if (keeping.reason == null || keeping.ci) throw AssertionError(changedText(old, now, changed))
    val accepted = try {
        old.accepting(now, keeping.today(), keeping.reason)
    } catch (refused: IllegalArgumentException) {
        throw AssertionError("$search: ${refused.message}")
    }
    writePromises(promises, accepted)
    return buildString {
        appendLine("Accepted, because $ACCEPT_VARIABLE is set, and written to $promises:")
        (changed + more).forEach { appendLine(linesOf(it, old)) }
        append("Commit the file with the change of the code.${loosened(accepted)}")
    }
}

private fun loosened(promises: Promises): String = when (val count = promises.loosenings) {
    0 -> ""
    1 -> " It has 1 promise that was made looser, with the reason."
    else -> " It has $count promises that were made looser, with the reasons."
}

/** What a person reads when promises [changed]: each in words, with its place, and how to accept it. The first line stands alone. */
private fun KeptFolder.changedText(old: Promises, now: Promises, changed: List<PromiseChange>): String = buildString {
    val looser = changed.count { it.direction == PromiseDirection.Looser }
    val gone = changed.filter { it.key[0] == "history" && it.now == null }
    val first = changed.first()
    append("$search: ${if (looser > 0) "a promise of this application got looser" else "a promise of this application changed"}: ${inWords(first)}.")
    if (gone.size == changed.size) append(" Restoring ${if (gone.size == 1) "it" else "them"} settles this.")
    appendLine(if (changed.size == 1) "" else " In all ${changed.size} promises changed${if (looser > 0) ", $looser of them to looser" else ""}.")
    changed.forEach { appendLine(linesOf(it, old)) }
    fun rules(of: Promises) = of.facts.keys.filter { it[0] == "rule" }.toSet()
    if ((rules(old) - rules(now)).isNotEmpty() && (rules(now) - rules(old)).isNotEmpty()) {
        appendLine("If another test keeps its files in $dir, pass a folder of its own to each.")
    }
    if (gone.isNotEmpty()) {
        append("What to do: restore ${gone.joinToString { "${fileOf(plain(it.key[1]))}" }}, such as from git, and ${if (gone.size == 1) "this promise holds" else "these promises hold"} again. ")
        if (gone.size < changed.size) append("Undo the change of the code behind the rest. ")
        appendLine("Accept the change only when somebody decided it, with the reason, which the file keeps for the review:")
        append("  ${command("\"$REASON_GOES_HERE\"")}")
    } else if (looser > 0) {
        appendLine("What to do: undo the change of the code, unless somebody decided it. Then accept it with the reason, which the file keeps for the review:")
        append("  ${command("\"$REASON_GOES_HERE\"")}")
    } else {
        appendLine("What to do: undo the change of the code, or accept it. No promise gets looser, so it needs no reason:")
        append("  ${command("yes")}")
    }
    appendLine()
    append("That writes $promises; commit it with the change of the code.")
    if (keeping.ci) append(" Do it on your machine: nothing is written where $CI_VARIABLE is set.")
}

private fun command(value: String): String = ThisTest.here().commandWith(ACCEPT_VARIABLE, value)

private fun KeptFolder.linesOf(change: PromiseChange, old: Promises): String {
    val at = old.lineOf(change.key)?.takeIf { change.old != null }?.let { "line $it of $promises" } ?: "not in $promises"
    return "  ${change.direction.word}: ${inWords(change)}\n    $at:  $change"
}

// ---- In words ----

private val faultNames = FaultKind.entries.map { it.id }.toSet() + MoveEvent.entries.map { it.id }

/** What [change] means, for a person who does not know the words of the file. */
internal fun inWords(change: PromiseChange): String {
    val (old, now) = change.old to change.now
    val key = change.key
    val name = plain(key[1])
    return when (key[0]) {
        "fault" -> when {
            now != null -> "the search tries \"$name\" now"
            name in faultNames -> "the search no longer tries \"$name\""
            else -> "no search has the fault \"$name\" that the file names; delete the line if it was written by hand"
        }
        "rule" -> when {
            now == null -> "the rule \"$name\" is no longer checked"
            old == null -> "the rule \"$name\" is checked now"
            else -> "the rule \"$name\" is checked ${exceptions(now).let { if (it.isEmpty()) "without exceptions now" else "now except for ${it.joinToString()}" }}"
        }
        "history" -> if (now == null) "the file of the kept history \"$name\" is not there" else "the history \"$name\" is kept now"
        else -> aboutAgent(key, old, now) + if (name.matches(Regex(".*/\\d+"))) " (agent $name)" else ""
    }
}

private fun aboutAgent(key: List<String>, old: String?, now: String?): String {
    if (key.size == 2) return if (now == null) "no run has the agent \"${plain(key[1])}\" that the file names" else "there is a new agent, and it ${does(now)}"
    val name = key.getOrNull(3)?.let(::plain).orEmpty()
    return when {
        key[2] == "tool" && key.size == 4 -> if (now == null) "the tool \"$name\" is gone" else "there is a new tool, \"$name\", and it ${does(now)}"
        key[2] == "tool" && key.size == 5 -> aboutTool(name, key[4], old, now)
        key[2] == "limit" && key.size == 4 -> when {
            now == null || now == "none" -> "the limit $name is gone"
            old == null || old == "none" -> "there is a new limit, $name: $now"
            else -> "the limit $name is $now now and was $old"
        }
        key[2] == "restriction" -> if (now == null) "the restriction \"$name\" is gone" else "there is a new restriction, \"$name\""
        else -> setting(key.drop(2).joinToString(" ") { plain(it) }, "the agent", old, now)
    }
}

private fun does(what: String): String = if (what == "writes") "writes" else "only reads"

private fun aboutTool(tool: String, setting: String, old: String?, now: String?): String = when {
    setting == "approval" && now == "none" -> "nobody has to approve \"$tool\" any more"
    setting == "approval" && now == "conditional" -> if (old == "always") "a person has to approve \"$tool\" only in some calls now" else "a person has to approve \"$tool\" in some calls now"
    setting == "approval" && now == "always" -> "a person has to approve every call of \"$tool\" now"
    setting == "allow" && now == "no" -> "\"$tool\" has no allow rule any more"
    setting == "idempotency-key" && now == "no" -> "\"$tool\" makes no idempotency key from the request any more, so a repeat is a new write"
    setting == "writes" && now == "no" -> "\"$tool\" no longer says that it writes"
    setting == "retry-max-attempts" && now != null -> "\"$tool\" is tried up to $now times now, and was up to ${old ?: "1"}"
    else -> setting(setting, "\"$tool\"", old, now)
}

private fun setting(name: String, of: String, old: String?, now: String?): String = when {
    now == null -> "no run has the setting $name of $of that the file names; it was taken out, or written by hand or by another version of Kait"
    old == null -> "$of has the setting $name, which the file does not have; it was added, by you or by a newer version of Kait"
    else -> "the setting $name of $of changed"
}
