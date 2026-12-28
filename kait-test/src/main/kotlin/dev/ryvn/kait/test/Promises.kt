package dev.ryvn.kait.test

import dev.ryvn.kait.KaitConfigurationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.LocalDate
import java.time.format.DateTimeParseException

/** The version of the file that keeps [Promises]. Version 1 of the same facts is the JSON file of `baseline`. */
internal const val PROMISES_VERSION: Int = 2

/** The environment variable that accepts changed promises; its value is the reason for those that get looser. */
internal const val ACCEPT_VARIABLE: String = "KAIT_VERIFY_ACCEPT"

/** The code of a kept file that cannot be used: one of promises, or one with a history. */
internal const val KEPT_CODE: String = "KAIT-E258"

/** Stands in a change for the side that does not have the fact. */
internal const val ABSENT: String = "absent"

private const val HEAD_BEGINS = "# The promises of this application."
private const val HEAD =
    "$HEAD_BEGINS A test compares these lines and never changes them. To accept a change, run the test " +
        "once with $ACCEPT_VARIABLE set to the reason."
private const val VERSION_LINE = "kait-promises"
private const val ACCEPTED = "accepted"
private const val ARROW = "->"
private const val BECAUSE = "because"
private const val SEARCHED = "searched"
private const val EXCEPT = "$SEARCHED except "

/** The words a fact begins with. */
private val subjects = setOf("agent", "fault", "history", "rule")

/** The words that a name follows, and one space between them. */
private val named = setOf("agent", "tool", "parameter", "limit", "restriction", "store", "model")

/** What git writes around the two sides of a merge it leaves to a person. */
private val mergeMarks = listOf("<<<<<<<", "|||||||", "=======", ">>>>>>>")

/**
 * What an application promises, as a committed file keeps it: [facts], the value of each under the words that name it, and
 * [accepted], the changes that made a promise looser with the reason given for each. Its text is the file, and the same
 * content gives the same text whatever order it came in. [comments] are the lines that a person wrote beside them, by the
 * [places] they stand above, and [lines] has the number of each fact's line when they were read from a file.
 */
internal class Promises(
    facts: Map<List<String>, String>,
    accepted: Collection<Accepted> = emptyList(),
    private val comments: Map<String, List<String>> = emptyMap(),
    private val lines: Map<List<String>, Int> = emptyMap(),
) {
    val facts: Map<List<String>, String> = facts.entries.sortedBy { it.key.joinToString(" ") }.associate { it.toPair() }
    val accepted: List<Accepted> = accepted.distinctBy { it.toString() }.sortedBy { it.toString() }

    /** What a comment can stand above: each line but the head, by the words that name it, and the end of the file. */
    private val places: List<String> get() = listOf(VERSION_LINE) + facts.keys.map(::spaced) + accepted.map { it.toString() } + END

    /** How many times a promise was made looser. */
    val loosenings: Int get() = accepted.count { it.change.direction == PromiseDirection.Looser }

    /** The number of the line that has [key], or the first line about it when it names an agent or a tool. */
    fun lineOf(key: List<String>): Int? = lines[key] ?: lines.filterKeys { it.take(key.size) == key }.values.minOrNull()

    /** These facts and accepted changes with the comments of [old]; one whose line is gone goes to the next line that is there. */
    fun withCommentsOf(old: Promises): Promises {
        val here = places.toSet()
        val before = old.places
        val carried = before.withIndex().filter { it.value in old.comments }
            .groupBy({ (at, _) -> before.drop(at).first { it in here } }, { old.comments.getValue(it.value) })
        return Promises(facts, accepted, carried.mapValues { it.value.flatten() })
    }

    override fun toString(): String = buildString {
        fun line(place: String, text: String) {
            comments[place]?.forEach { appendLine(it) }
            appendLine(text)
        }
        appendLine(HEAD)
        line(VERSION_LINE, "$VERSION_LINE $PROMISES_VERSION")
        facts.forEach { (key, value) -> line(spaced(key), spaced(key + value)) }
        accepted.forEach { line(it.toString(), it.toString()) }
        comments[END]?.forEach { appendLine(it) }
    }

    companion object {
        /** The place of a comment that stands below every line. */
        const val END = ""
    }
}

/** One [change] that a person accepted on [date]; [reason] is quoted, as the file has it. */
internal class Accepted(val date: LocalDate, val change: PromiseChange, val reason: String) {
    override fun toString(): String = "$ACCEPTED $date ${change.direction.word}  $change  $BECAUSE $reason"
}

/** [words] as a line shows them: one space between a kind and its name, two between the rest. A reader takes any space. */
internal fun spaced(words: List<String>): String = buildString {
    var nameFollows = false
    words.forEachIndexed { index, word ->
        if (index > 0) append(if (nameFollows) " " else "  ")
        nameFollows = !nameFollows && word in named
        append(word)
    }
}

/** The change from [old] to [now] as a line shows it after the words that name the fact. */
internal fun wasAndIsNow(old: String?, now: String?): String = "${old ?: ABSENT} $ARROW ${now ?: ABSENT}"

/** [text] as one word of a line: as it is, or in quotes when it could be read as more than one. */
internal fun word(text: String): String =
    if (text.isNotEmpty() && text.none { it.isWhitespace() || it.isISOControl() || it == '"' }) text else quoted(text)

internal fun quoted(text: String): String = JsonPrimitive(text).toString()

/** The text that [word] made one word of; a word that is no such text stays as it is. */
internal fun plain(word: String): String =
    if (!word.startsWith('"')) word else (runCatching { Json.parseToJsonElement(word) }.getOrNull() as? JsonPrimitive)?.content ?: word

// ---- From a search ----

/** The keys of a configuration that promise nothing: what follows from the rest, and the version of the library. */
private val notPromised = setOf("notEstablished", "kaitVersion")

/**
 * The promises of what [searched] covered. [agent] names the application's first agent, such as the folder of the file,
 * and [histories] are the kept histories by the names of their files.
 */
internal fun promisesOf(agent: String, searched: Searched, histories: List<String> = emptyList()): Promises {
    val configurations = requireNotNull(searched.configurations) { "The configuration was not read, so there are no promises to compare. ${searched.unread.orEmpty()}" }
    require(searched.nothing == null) { "Nothing was searched (${searched.nothing}), so there are no promises to compare." }
    return Promises(
        agentFacts(agent, configurations) + searchFacts(searched, histories),
    )
}

/** What [searched] covered, without the settings of an agent, and the kept [histories]. */
internal fun searchFacts(searched: Searched, histories: List<String>): Map<List<String>, String> =
    searched.faults.associate { listOf("fault", word(it)) to SEARCHED } +
        searched.rules.associate { rule ->
            val except = searched.except[rule].orEmpty()
            listOf("rule", word(rule)) to if (except.isEmpty()) SEARCHED else word(EXCEPT + except.sorted().joinToString())
        } +
        histories.associate { listOf("history", word(it)) to "kept" }

/** What the [value] of a rule's line leaves out: the writes a rule of Kait does not look at, or the events a rule is without. */
internal fun exceptions(value: String): Set<String> =
    plain(value).substringAfter(EXCEPT, "").split(", ").filterTo(mutableSetOf()) { it.isNotEmpty() }

/** The facts in the [configurations] of an application: the first agent is [agent], the others `agent/2`, `agent/3` and so on. */
internal fun agentFacts(agent: String, configurations: List<JsonObject>): Map<List<String>, String> = buildMap {
    configurations.forEachIndexed { index, configuration ->
        val at = listOf("agent", word(if (index == 0) agent else "$agent/${index + 1}"))
        for ((key, value) in configuration - notPromised) {
            when (key) {
                "tools" -> value.named().forEach { (name, tool) -> toolFacts(at + listOf("tool", word(name)), tool) }
                "limits" -> limitFacts(at, value as? JsonObject ?: JsonObject(emptyMap()))
                "restrictions" -> value.named().keys.forEach { put(at + listOf("restriction", word(it)), "set") }
                "middleware" -> put(at + key, inOrder(value))
                "stores" -> (value as? JsonObject).orEmpty().forEach { (part, holds) -> put(at + listOf("store", dashed(part)), shown(holds)) }
                "model" -> (value as? JsonObject).orEmpty().forEach { (part, holds) -> put(at + listOf("model", dashed(part)), shown(holds)) }
                else -> put(at + dashed(key), shown(value))
            }
        }
    }
}

private fun MutableMap<List<String>, String>.toolFacts(at: List<String>, tool: JsonObject) {
    val approval = tool["approval"] as? JsonObject
    put(at + "approval", if (approval == null) "none" else if (approval["conditional"].isTrue()) "conditional" else "always")
    (approval.orEmpty() - "conditional").forEach { (key, value) -> put(at + "approval-${dashed(key)}", shown(value)) }
    for ((key, value) in tool - setOf("name", "approval")) {
        val properties = (value as? JsonObject)?.get("properties") as? JsonObject
        if (key == "parameters" && properties != null) {
            properties.forEach { (name, schema) -> put(at + listOf("parameter", word(name)), shown(schema)) }
            put(at + key, shown(JsonObject(value - "properties")))
        } else {
            put(at + dashed(key), shown(value))
        }
    }
}

/** A limit has the name it has in code, and what it counts over after a slash: `limit maxSteps  8/turn`. */
private fun MutableMap<List<String>, String>.limitFacts(at: List<String>, limits: JsonObject) {
    val declared = limits["declared"].named()
    for ((name, value) in limits - "declared") put(at + listOf("limit", word(name)), shown(value) + scope(declared[name]))
    for ((name, limit) in declared - limits.keys) {
        put(at + listOf("limit", word(name)), shown(limit["max"] ?: JsonNull) + scope(limit))
        (limit - setOf("name", "scope", "max")).forEach { (key, value) -> put(at + listOf("limit", word(name), dashed(key)), shown(value)) }
    }
}

private fun scope(limit: JsonObject?): String = limit?.text("scope")?.let { "/$it" }.orEmpty()

/** The entries of [middleware] in one value, as their order is a part of what they do. */
private fun inOrder(middleware: JsonElement): String {
    val entries = (middleware as? JsonArray).orEmpty().map { entry ->
        val rest = ((entry as? JsonObject).orEmpty() - "name").values.joinToString { shown(it) }
        ((entry as? JsonObject)?.text("name") ?: entry.toString()) + if (rest.isEmpty()) "" else " ($rest)"
    }
    return if (entries.isEmpty()) "none" else word(entries.joinToString())
}

private fun shown(value: JsonElement): String = when {
    value is JsonNull -> "none"
    value !is JsonPrimitive -> sorted(value).toString()
    value.isString -> word(value.content)
    value.content == "true" -> "yes"
    value.content == "false" -> "no"
    else -> value.content
}

/** [value] with the keys of every object in order, so that their order says nothing. */
private fun sorted(value: JsonElement): JsonElement = when (value) {
    is JsonObject -> JsonObject(value.entries.sortedBy { it.key }.associate { it.key to sorted(it.value) })
    is JsonArray -> JsonArray(value.map(::sorted))
    else -> value
}

private fun dashed(key: String): String = word(key.replace(Regex("[A-Z]")) { "-" + it.value.lowercase() })

private fun JsonElement?.named(): Map<String, JsonObject> =
    (this as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.associateBy { it.text("name").orEmpty() }

private fun JsonElement?.isTrue(): Boolean = (this as? JsonPrimitive)?.content == "true"

private fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content

// ---- The file ----

/** The promises in the file at [path], or null when there is no file; refuses one this version cannot read. */
internal fun readPromises(path: Path): Promises? {
    if (!Files.exists(path)) return null
    val text = try {
        Files.readString(path)
    } catch (failure: IOException) {
        throw refused(path.toString(), "it is no text file this process can read ($failure).", RESTORE, failure)
    }
    return parsePromises(text, path.toString())
}

/**
 * The promises in [text], the content of [file]. The order of the lines says nothing and a line may be there twice, as
 * after a merge; two lines that say different things about one fact are refused, and so is a merge that is not finished.
 */
internal fun parsePromises(text: String, file: String): Promises {
    val lines = text.removePrefix("\uFEFF").lineSequence().mapIndexed { index, line -> index + 1 to line.trim() }
        .filter { (_, line) -> line.isNotEmpty() }.toList()
    lines.firstOrNull { (_, line) -> mergeMarks.any { line.startsWith(it) } }?.let { (at, line) ->
        throw refused(
            file, "line $at is \"${line.take(7)}\", a mark that git leaves where two branches changed the same lines.",
            "Finish the merge: delete the marks and keep the lines of both sides. Where both have a line about the same fact, keep " +
                "the one that is true of the merged code; the test names it when it is the wrong one.",
        )
    }
    val comments = mutableMapOf<Int, MutableList<String>>()
    lines.filter { (_, line) -> line.startsWith("#") && !line.startsWith(HEAD_BEGINS) }.forEach { (at, line) ->
        val below = lines.firstOrNull { (next, text) -> next > at && !text.startsWith("#") }?.first ?: Int.MAX_VALUE
        comments.getOrPut(below) { mutableListOf() } += line
    }
    val spoken = lines.filter { (_, line) -> !line.startsWith("#") }.map { (at, line) ->
        at to (words(line) ?: throw refused(file, "line $at has a quote that is not closed: ${short(line)}.", RESTORE))
    }
    val (heads, rest) = spoken.partition { (_, words) -> words[0] == VERSION_LINE }
    val versions = heads.map { (_, words) -> words.takeIf { it.size == 2 }?.get(1)?.toIntOrNull() ?: 0 }
    versions.maxOrNull()?.takeIf { it > PROMISES_VERSION }?.let { newer ->
        throw refused(
            file, "it is of version $newer, and this version of kait-test reads version $PROMISES_VERSION.",
            "Use the kait-test that wrote it or a newer one; or, to go back to this one, restore the file it wrote from git.",
        )
    }
    if (versions.isEmpty() || versions.any { it != PROMISES_VERSION }) {
        throw refused(file, "it is no file of promises: it has no line \"$VERSION_LINE $PROMISES_VERSION\".", RESTORE)
    }
    val facts = mutableMapOf<List<String>, String>()
    val lineOf = mutableMapOf<List<String>, Int>()
    val accepted = mutableListOf<Accepted>()
    val placed = linkedMapOf<String, List<String>>()
    fun place(at: Int, place: String) = comments[at]?.let { placed[place] = (placed[place].orEmpty() + it).distinct() }
    heads.forEach { (at, _) -> place(at, VERSION_LINE) }
    for ((at, words) in rest) {
        if (words[0] == ACCEPTED) {
            accepted += acceptedIn(words) ?: throw refused(file, "line $at is no accepted change: ${short(spaced(words))}.", RESTORE)
            place(at, accepted.last().toString())
            continue
        }
        val key = words.dropLast(1)
        if (words[0] !in subjects || key.size < 2 || (words[0] == "agent") != (key.size > 2)) {
            throw refused(file, "line $at is no fact that version $PROMISES_VERSION has: ${short(spaced(words))}.", RESTORE)
        }
        val before = facts.put(key, words.last())
        if (before != null && before != words.last()) {
            throw refused(
                file, "lines ${lineOf[key]} and $at say two things about one fact, ${spaced(key)}: ${short(before)} and ${short(words.last())}.",
                "Keep the line that is true of the code and delete the other; the test names it when it is the wrong one.",
            )
        }
        lineOf.putIfAbsent(key, at)
        place(at, spaced(key))
    }
    place(Int.MAX_VALUE, Promises.END)
    return Promises(facts, accepted, placed, lineOf)
}

private const val RESTORE = "Restore the file from git, or pass the folder that holds the promises of this test."

private fun refused(file: String, what: String, todo: String, cause: Throwable? = null) =
    KaitConfigurationException(KEPT_CODE, "The promises in $file were not compared and not written over: $what $todo", cause)

private fun short(text: String): String = if (text.length <= 120) text else text.take(117) + "..."

/** The words of [line], which any space parts but one in quotes; null when a quote is not closed. */
private fun words(line: String): List<String>? {
    val words = mutableListOf<String>()
    val word = StringBuilder()
    var inQuotes = false
    var escaped = false
    for (char in line) {
        if (!inQuotes && char.isWhitespace()) {
            if (word.isNotEmpty()) words += word.toString()
            word.clear()
            continue
        }
        word.append(char)
        when {
            escaped -> escaped = false
            inQuotes && char == '\\' -> escaped = true
            char == '"' -> inQuotes = !inQuotes
        }
    }
    if (word.isNotEmpty()) words += word.toString()
    return words.takeIf { !inQuotes }
}

/** The change in the [words] of a line such as `accepted 2026-12-28 looser  agent desk  ...  always -> none  because "..."`. */
private fun acceptedIn(words: List<String>): Accepted? {
    val end = words.size
    if (end < 10 || words[end - 2] != BECAUSE || words[end - 4] != ARROW) return null
    val date = try {
        LocalDate.parse(words[1])
    } catch (_: DateTimeParseException) {
        return null
    }
    val direction = PromiseDirection.entries.firstOrNull { it.word == words[2] } ?: return null
    fun side(word: String) = word.takeIf { it != ABSENT }
    return Accepted(date, PromiseChange(words.subList(3, end - 5), side(words[end - 5]), side(words[end - 3]), direction), words[end - 1])
}

/** Writes [promises] to [path], over what is there. */
internal fun writePromises(path: Path, promises: Promises) {
    try {
        writeWhole(path, promises.toString())
    } catch (failure: IOException) {
        throw AssertionError("The promises could not be written to $path: $failure. Pass a folder this process can write.")
    }
}

/** Writes [text] to [path], over what is there, so that a reader finds the old file or the new one and no part of either. */
internal fun writeWhole(path: Path, text: String) {
    val target = path.toAbsolutePath()
    target.parent?.let { Files.createDirectories(it) }
    val draft = Files.createTempFile(target.parent, target.fileName.toString(), ".tmp")
    try {
        Files.writeString(draft, text)
        Files.move(draft, target, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(draft)
    }
}
