@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration

/** The version of the baseline file this library writes and reads. */
internal const val BASELINE_VERSION: Int = 1

/** The environment variable that says what [verifyWrites] does with its baseline file. */
internal const val BASELINE_VARIABLE: String = "KAIT_VERIFY_BASELINE"

/** The environment variable that names the histories [verifyWrites] runs alone, without a search. */
internal const val REPLAY_VARIABLE: String = "KAIT_VERIFY_REPLAY"

/** The histories that [value] of [REPLAY_VARIABLE] names, with commas between them; null when it is unset or empty. */
internal fun historiesIn(value: String?): List<String>? = value?.trim()?.ifEmpty { null }?.split(",")?.map { it.trim() }

/** What [verifyWrites] does with the file it was given. */
internal enum class BaselineMode {
    /** Compares with the file when it is there. */
    Compare,

    /** Compares, and fails when the file is not there or nothing was searched. */
    Require,

    /** Writes the file. */
    Write,
}

/** The mode that [value] of [BASELINE_VARIABLE] asks for; unset or empty compares. */
internal fun baselineMode(value: String?): BaselineMode = when (value?.trim().orEmpty()) {
    "" -> BaselineMode.Compare
    "write" -> BaselineMode.Write
    "require" -> BaselineMode.Require
    else -> throw IllegalArgumentException(
        "$BASELINE_VARIABLE is \"$value\". Set it to write, to write the baseline file, or to require, to fail when there is none " +
            "or nothing was searched, or leave it unset.",
    )
}

/** The rules [verifyWrites] checks in every history by itself, as its report words them. */
internal object WriteRules {
    const val KEY_ONCE = "One idempotency key takes effect once"
    const val NOT_UNDER_TWO_KEYS = "The same business write is not made under two keys"
    const val FAILED_TOOK_NO_EFFECT = "A write stored as failed took no effect"
    const val COMPLETED_TOOK_EFFECT = "A write stored as completed took effect"
    const val STARTED_WRITE_ENDS = "A started write ends as completed or failed, or is reported as unknown"
    const val DONE_ONLY_WHEN_STORED = "A call is answered as done only when the end of its write is stored"
    const val COMPLETED_ONLY_WHEN_FINISHED = "A turn is returned as completed only when its run is stored as finished"
    const val EVERY_CALL_ENDS = "Every call ends"

    /** Only of [verifyEffects], and of a scenario whose application got its database through `stopping`. */
    const val STOP_CHANGES_NO_ANSWER = "A stop changes nothing that a caller is told"

    /** Of the same searches: the connection broke at a commit, and the process went on. */
    const val FAILED_COMMIT_MISLEADS_NOBODY = "A commit that reports a failure misleads no caller"

    /** Only of [verifyEffects]. */
    const val REFUSED_TOOK_NO_EFFECT = "A call that is refused to the end took no effect"

    /** The rules that need no record of a write. */
    val ofEffects: List<String> = listOf(KEY_ONCE, NOT_UNDER_TWO_KEYS, STOP_CHANGES_NO_ANSWER, FAILED_COMMIT_MISLEADS_NOBODY, REFUSED_TOOK_NO_EFFECT)

    val all: List<String> = listOf(
        KEY_ONCE, NOT_UNDER_TWO_KEYS, FAILED_TOOK_NO_EFFECT, COMPLETED_TOOK_EFFECT, STARTED_WRITE_ENDS, DONE_ONLY_WHEN_STORED,
        COMPLETED_ONLY_WHEN_FINISHED, EVERY_CALL_ENDS, STOP_CHANGES_NO_ANSWER, FAILED_COMMIT_MISLEADS_NOBODY, REFUSED_TOOK_NO_EFFECT,
    )
}

/** What is always outside the search and the baseline, whatever the scenario. */
internal const val LAMBDAS_NOT_EXAMINED: String =
    "code inside lambdas, such as handlers, allow checks, key functions and middleware: not examined, so the baseline does not show a change there"

/**
 * What one search covered. [configurations] are the documents the runs of the history without a fault recorded, the one of
 * the first run first; null with [unread] saying why when they could not be read. [nothing] says why nothing was searched,
 * when only replayed histories ran. [except] has for a rule what it does not look at: writes, or events of a sequence.
 */
internal class Searched(
    val configurations: List<JsonObject>?,
    val unread: String?,
    val rules: List<String>,
    val faults: List<String>,
    val histories: Int,
    val seed: Long,
    val notSearched: List<String>,
    val nothing: String? = null,
    val except: Map<String, Set<String>> = emptyMap(),
    /** Whether the time ran out before the search was through, so that a fault it did not come to says nothing. */
    val cut: Boolean = false,
)

/**
 * The lines a report begins with: what the configuration of each agent that ran leaves open, a line each, as the agent's
 * manifest lists it under `notEstablished`, with the word the manifest has for its class.
 */
internal fun notEstablishedLines(configurations: List<JsonObject>?, unread: String?, keyLifetime: Duration? = null): List<String> {
    if (configurations == null) return listOf("Not established for this application: not read. ${unread.orEmpty()}")
    val lines = mutableListOf<String>()
    configurations.forEachIndexed { index, configuration ->
        val rows = (configuration["notEstablished"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        val who = if (index == 0) "this application" else "another agent of it (${agentLabel(index, configurations)})"
        if (rows.isEmpty()) {
            lines += "Not established for $who: nothing that the list of this version of Kait has."
            return@forEachIndexed
        }
        lines += "Not established for $who, by its configuration; the list sees names and settings, never code:"
        for (row in rows) {
            val where = (row["where"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }
            val faults = (row["faults"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }
            val standing = row.text("class").orEmpty()
            val declared = keyLifetime.takeIf { row.text("id") == KEY_LIFETIME_ROW }
            lines += buildString {
                append("  - ${row.text("id")} ($standing)")
                if (where.isNotEmpty()) append(", ${where.joinToString()}")
                append(": ${if (declared == null) row.text("says") else keyLifetimeSays(declared)}")
                if (faults.isNotEmpty() && declared?.isFinite() != false) append(" A history with ${orList(faults)} can show it.")
            }
        }
    }
    return lines
}

/** The row of the manifest about how long the outside system remembers a key, which the `keyLifetime` of a search speaks to. */
private const val KEY_LIFETIME_ROW = "key-lifetime"

/** What the row says when the test declared [lifetime]: the application still declares none, and the search goes by the test's. */
private fun keyLifetimeSays(lifetime: Duration): String =
    "A repeat of these writes has no second effect only while the outside system remembers the idempotency key. The " +
        "application does not declare how long that is. This test declares it with keyLifetime: " +
        if (lifetime.isFinite()) {
            "$lifetime. The search goes by that: after that time the same key takes effect again."
        } else {
            "for ever. The search goes by that: no history lets the clock pass the lifetime of a key."
        }

/**
 * Which agent the configuration at [index] is of, for a reader who has only the documents: the one a tool hands work to
 * when the first configuration has exactly one such tool and there is one other agent, and always its own tools.
 */
internal fun agentLabel(index: Int, configurations: List<JsonObject>): String {
    val tools = "tools: ${toolNames(configurations[index]).joinToString().ifEmpty { "none" }}"
    val handingOver = (configurations.first()["tools"] as? JsonArray).orEmpty()
        .mapNotNull { tool -> (tool as? JsonObject)?.takeIf { "delegatesTo" in it }?.text("name") }
    return if (configurations.size == 2 && handingOver.size == 1) "the child agent that the tool ${handingOver[0]} hands work to; $tools" else tools
}

private fun orList(words: List<String>): String = if (words.size == 1) words[0] else words.dropLast(1).joinToString() + " or " + words.last()

private fun toolNames(configuration: JsonObject): List<String> =
    (configuration["tools"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.text("name") }

private fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content

/** The baseline of [searched]: the same content gives the same text. */
internal fun baselineOf(searched: Searched): JsonObject = buildJsonObject {
    val configurations = searched.configurations.orEmpty()
    put("kaitBaseline", BASELINE_VERSION)
    put("configuration", configurations.firstOrNull() ?: JsonNull)
    if (configurations.size > 1) putJsonArray("otherConfigurations") { configurations.drop(1).forEach { add(it) } }
    putJsonArray("searched") {
        for (rule in searched.rules) {
            add(
                buildJsonObject {
                    put("rule", rule)
                    putJsonArray("faults") { searched.faults.forEach { add(it) } }
                    put("histories", searched.histories)
                    put("seed", searched.seed)
                },
            )
        }
    }
    putJsonArray("notSearched") { searched.notSearched.forEach { add(it) } }
}

private val printer = Json { prettyPrint = true }

/** One difference between a baseline and what a search covered now: [kind] names what changed and [says] where and how. */
internal class BaselineChange(val kind: String, val says: String)

private const val CONFIGURATION = "configuration"
private const val POLICY = "execution policy"
private const val OWNERSHIP = "state ownership"
private const val MODEL = "execution model"
private const val BOUNDARY = "capability boundary"
private const val NOT_SEARCHED = "no longer searched"

private val toolKinds = mapOf(
    "approval" to POLICY, "idempotencyKey" to POLICY, "retryMaxAttempts" to POLICY, "allow" to POLICY, "keyLifetimeSeconds" to POLICY,
    "origin" to MODEL, "delegatesTo" to MODEL, "parallel" to MODEL,
    "writes" to BOUNDARY, "parameters" to BOUNDARY,
)

/** What [now] no longer has of [old], or has otherwise: every premise that changed, and every rule and fault that left the search. */
internal fun baselineChanges(old: JsonObject, now: JsonObject): List<BaselineChange> {
    val changes = mutableListOf<BaselineChange>()
    configurationChanges("", old["configuration"] as? JsonObject, now["configuration"] as? JsonObject, changes)
    val before = (old["otherConfigurations"] as? JsonArray).orEmpty()
    val after = (now["otherConfigurations"] as? JsonArray).orEmpty()
    for (index in 0 until maxOf(before.size, after.size)) {
        val found = mutableListOf<BaselineChange>()
        configurationChanges("otherConfigurations[$index].", before.getOrNull(index) as? JsonObject, after.getOrNull(index) as? JsonObject, found)
        // The place alone does not say which agent that is, so each change names it as the rows of the report do.
        val holder = if (index < before.size) old else now
        val all = listOfNotNull(holder["configuration"] as? JsonObject) + (holder["otherConfigurations"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        val who = if (index + 1 < all.size) " (otherConfigurations[$index] is ${agentLabel(index + 1, all)})" else ""
        found.forEach { changes += BaselineChange(it.kind, it.says + who) }
    }
    val searchedNow = rulesOf(now)
    for ((rule, faults) in rulesOf(old)) {
        val faultsNow = searchedNow[rule]
        if (faultsNow == null) {
            changes += BaselineChange(NOT_SEARCHED, "searched[\"$rule\"]")
            continue
        }
        (faults - faultsNow).takeIf { it.isNotEmpty() }?.let {
            changes += BaselineChange(NOT_SEARCHED, "searched[\"$rule\"].faults: ${it.joinToString()} ${if (it.size == 1) "is" else "are"} no longer tried")
        }
    }
    return changes
}

/** What [now] searches that [old] does not hold: rules, and faults of a rule both have. */
internal fun baselineAdditions(old: JsonObject, now: JsonObject): Int {
    val before = rulesOf(old)
    return rulesOf(now).entries.sumOf { (rule, faults) -> before[rule]?.let { (faults - it).size } ?: 1 }
}

private fun rulesOf(baseline: JsonObject): Map<String, Set<String>> =
    (baseline["searched"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.associate { entry ->
        entry.text("rule").orEmpty() to (entry["faults"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }.toSet()
    }

/** The keys of a configuration that are not premises: what follows from the rest, and the version of the library. */
private val derived = setOf("notEstablished", "kaitVersion")

private fun configurationChanges(prefix: String, old: JsonObject?, now: JsonObject?, changes: MutableList<BaselineChange>) {
    if (old == null || now == null) {
        if (old != now) changes += BaselineChange(BOUNDARY, "$prefix${"configuration"} ${if (old == null) "was added" else "was removed"}")
        return
    }
    for (key in (old.keys + now.keys) - derived) {
        val before = old[key]
        val after = now[key]
        when (key) {
            "tools" -> toolChanges(prefix, before.named(), after.named(), changes)
            "middleware" -> if (before != after) {
                changes += BaselineChange(MODEL, "${prefix}middleware[] was ${names(before)} and is ${names(after)}")
            }
            "restrictions" -> if (before.named().keys != after.named().keys) {
                changes += BaselineChange(POLICY, "${prefix}restrictions was ${names(before)} and is ${names(after)}")
            }
            "stores" -> fieldChanges("${prefix}stores.", before, after, changes) { OWNERSHIP }
            "limits" -> limitChanges(prefix, before as? JsonObject, after as? JsonObject, changes)
            "model" -> fieldChanges("${prefix}model.", before, after, changes) { CONFIGURATION }
            else -> if (before != after) changes += BaselineChange(CONFIGURATION, "$prefix$key ${wasAndIs(before, after)}")
        }
    }
}

private fun toolChanges(prefix: String, old: Map<String, JsonObject>, now: Map<String, JsonObject>, changes: MutableList<BaselineChange>) {
    for (name in old.keys + now.keys) {
        val before = old[name]
        val after = now[name]
        when {
            before == null -> changes += BaselineChange(BOUNDARY, "${prefix}tools[$name] was added")
            after == null -> changes += BaselineChange(BOUNDARY, "${prefix}tools[$name] was removed")
            else -> fieldChanges("${prefix}tools[$name].", before, after, changes) { toolKinds[it] ?: CONFIGURATION }
        }
    }
}

private fun limitChanges(prefix: String, old: JsonObject?, now: JsonObject?, changes: MutableList<BaselineChange>) {
    val plain: (JsonObject?) -> JsonObject = { JsonObject(it.orEmpty() - "declared") }
    fieldChanges("${prefix}limits.", plain(old), plain(now), changes) { CONFIGURATION }
    // A declared limit that only repeats a setting of the same name was compared there already.
    val repeated = old.orEmpty().keys + now.orEmpty().keys
    val before = old?.get("declared").named() - repeated
    val after = now?.get("declared").named() - repeated
    for (name in before.keys + after.keys) {
        if (before[name] != after[name]) {
            changes += BaselineChange(POLICY, "${prefix}limits.declared[$name] ${wasAndIs(before[name], after[name])}")
        }
    }
}

private fun fieldChanges(path: String, old: JsonElement?, now: JsonElement?, changes: MutableList<BaselineChange>, kind: (String) -> String) {
    val before = (old as? JsonObject).orEmpty()
    val after = (now as? JsonObject).orEmpty()
    for (key in before.keys + after.keys) {
        if (before[key] != after[key]) changes += BaselineChange(kind(key), "$path$key ${wasAndIs(before[key], after[key])}")
    }
}

/** The entries of an array of objects by their `name`, so that their order says nothing. */
private fun JsonElement?.named(): Map<String, JsonObject> =
    (this as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.associateBy { it.text("name").orEmpty() }

private fun names(array: JsonElement?): String = "[" + (array as? JsonArray).orEmpty().joinToString { (it as? JsonObject)?.text("name") ?: it.toString() } + "]"

private fun wasAndIs(old: JsonElement?, now: JsonElement?): String = when {
    old == null -> "was added: ${short(now)}"
    now == null -> "was removed; it was ${short(old)}"
    else -> "was ${short(old)} and is ${short(now)}"
}

private fun short(value: JsonElement?): String = value.toString().let { if (it.length <= 120) it else it.take(117) + "..." }

/** The baseline in the file at [path], or null when there is no file; refuses one this version cannot read. */
internal fun readBaseline(path: Path): JsonObject? {
    if (!Files.exists(path)) return null
    val read = try {
        Json.parseToJsonElement(Files.readString(path)) as? JsonObject
    } catch (_: SerializationException) {
        null
    }
    val version = (read?.get("kaitBaseline") as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
    if (read == null || version == null || version < 1) {
        throw KaitConfigurationException(
            "KAIT-E256",
            "verifyWrites: $path is no baseline file of verifyWrites: it has no whole number in \"kaitBaseline\". It was not " +
                "compared and not written over. Pass the path of the baseline, or move this file away and write a new one: run the " +
                "test once with $BASELINE_VARIABLE=write.",
        )
    }
    if (version > BASELINE_VERSION) {
        throw KaitConfigurationException(
            "KAIT-E256",
            "verifyWrites: $path is a baseline of version $version, and this version of kait-test reads version $BASELINE_VERSION. " +
                "It was not compared and not written over. Use the kait-test that wrote it or a newer one; or, to go back to this " +
                "one, delete the file and run the test once with $BASELINE_VARIABLE=write.",
        )
    }
    return read
}

/**
 * Does with the baseline at [path] what [mode] says, for a search that found no counterexample, and returns the line the
 * report ends with. Throws AssertionError when the file no longer matches, and when the comparison was required and there
 * is no file or nothing was searched.
 */
internal fun checkBaseline(path: Path, mode: BaselineMode, searched: Searched): String {
    val old = readBaseline(path)
    if (searched.nothing != null) {
        if (mode == BaselineMode.Require) {
            throw AssertionError(
                "verifyWrites: nothing was searched (${searched.nothing}), so nothing was compared with the baseline at $path. " +
                    "It is required here: $BASELINE_VARIABLE is require. " +
                    if (REPLAY_VARIABLE in searched.nothing) {
                        "Unset $REPLAY_VARIABLE."
                    } else {
                        "Take budget = 0 out of the test: the histories of replay run first, and the search goes on after them."
                    },
            )
        }
        return "The baseline at $path was not ${if (mode == BaselineMode.Write) "written" else "compared"}: nothing was searched (${searched.nothing})."
    }
    if (searched.configurations == null) {
        throw AssertionError(
            "verifyWrites: the baseline at $path was not ${if (mode == BaselineMode.Write) "written" else "compared"}, because the " +
                "configuration of the application was not read. ${searched.unread.orEmpty()}",
        )
    }
    val now = baselineOf(searched)
    val how = "run this test once with $BASELINE_VARIABLE=write and commit $path"
    if (mode == BaselineMode.Write) {
        write(path, printer.encodeToString(JsonObject.serializer(), now) + "\n")
        return "The baseline was written to $path. Commit it; the test compares with it from now on."
    }
    if (old == null) {
        val missing = "There is no baseline at $path. To write one, $how."
        if (mode == BaselineMode.Require) throw AssertionError("verifyWrites: $missing It is required here: $BASELINE_VARIABLE is require.")
        return "$missing Nothing was compared."
    }
    val changes = baselineChanges(old, now)
    if (changes.isEmpty()) {
        val more = baselineAdditions(old, now)
        return "The baseline at $path matches: no rule left the search and no premise changed." +
            if (more == 0) "" else " It does not have $more ${if (more == 1) "thing that is" else "things that are"} searched now; to keep them, $how."
    }
    throw AssertionError(
        buildString {
            appendLine("verifyWrites: the baseline at $path no longer matches, in ${changes.size} ${if (changes.size == 1) "place" else "places"}:")
            changes.forEach { appendLine("  ${it.kind}: ${it.says}") }
            val wrote = (old["configuration"] as? JsonObject)?.text("kaitVersion")
            val reads = (now["configuration"] as? JsonObject)?.text("kaitVersion")
            if (wrote != reads) {
                appendLine("The baseline was written with Kait $wrote and this is $reads: a setting that the newer one adds to every configuration shows here as added.")
            }
            append("What to do: if a change is meant, accept it: $how. If it is not, undo it.")
        },
    )
}

private fun write(path: Path, text: String) {
    try {
        writeWhole(path, text)
    } catch (failure: IOException) {
        throw AssertionError("verifyWrites: the baseline could not be written to $path: $failure. Pass a path this process can write.")
    }
}
