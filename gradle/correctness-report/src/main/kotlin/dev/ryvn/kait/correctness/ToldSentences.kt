package dev.ryvn.kait.correctness

import java.io.File
import java.security.MessageDigest

internal const val TOLD_SENTENCES: String = "gradle/told-sentences.txt"

private const val NOT_MEASURED = "not measured"
private val states = setOf("measured", NOT_MEASURED)

/** Who acts on a text: the application's model, or a coding agent or developer with a test report. */
internal enum class ToldReader { Model, Agent }

/**
 * Where texts for [reader] stand: in [file], in all of it or in [declaration] alone, all of them or those that begin with
 * [phrase]. The text of an exception for a developer counts only where [inException] says that the reader gets it too.
 */
internal class ToldPlace(
    val reader: ToldReader,
    val file: String,
    val declaration: String? = null,
    val phrase: String? = null,
    val inException: Boolean = false,
) {
    fun holds(path: String, text: ToldText): Boolean = path == file && (declaration == null || declaration == text.declaration) &&
        (phrase == null || text.words.trimStart().startsWith(phrase)) && (inException || !text.inException)
}

/** The strings of one expression, or for [ToldReader.Agent] of one declaration, as [words] with `{}` for each value. */
internal class ToldText(val declaration: String, val start: Int, val words: String, val inException: Boolean = false)

/** A line of the registry. [base] is its id without the number that tells the texts of one declaration apart. */
private class ToldLine(val id: String, val reader: ToldReader, val file: String, val hash: String, val state: String) {
    val base: String = id.replace(Regex("""\.\d+$"""), "")

    override fun toString(): String = "$id ${reader.name.lowercase()} $file $hash $state"
}

private class Found(val base: String, val reader: ToldReader, val file: String, val line: Int, val text: ToldText) {
    val hash: String = MessageDigest.getInstance("SHA-256").digest(text.words.toByteArray())
        .joinToString("") { "%02x".format(it) }.take(HASH_LENGTH)
}

private const val HASH_LENGTH = 12

/** The calls whose strings a model reads, wherever in the main code they stand. */
private val modelCall = Regex(
    """(?<!\w)(?:ToolException|ToolDeniedException|Deny|ToolResult|ToolContent|Message\.\w+|Description|StructuredValidation|""" +
        """allowCheckFailed|[pP]ipeline\.refuse|RefusedCall|RefusedQuery)\s*\(""",
)
private val modelArgument = Regex("""\bdescription\s*=\s*$""")

/** The calls whose strings a developer reads, or nobody. */
private val developerCall = Regex(
    """(?<!\w)(?:\w*ConfigurationException|IllegalArgumentException|IllegalStateException|UnknownToolOutcomeException|""" +
        """require|requireNotNull|requireSetting|check|checkNotNull|error|Regex|Suppress|\w*[lL]og(?:ger)?\w*(?:\.\w+)?)\s*\(""",
)

/** As [developerCall], in a file whose reader has a test report: an exception there is a part of the report. */
private val internalCall = Regex("""(?<!\w)(?:check|checkNotNull|error|Regex|Suppress)\s*\(""")

/**
 * Checks that [TOLD_SENTENCES] has one line for each text whose reader acts on it, with the hash of its words: every text
 * at [places] but not at [exempt], and in the main code of every module each text that [modelCall] hands to a model, itself
 * or through a constant or a function of the same file.
 */
internal fun checkToldSentences(
    root: File,
    places: List<ToldPlace> = toldPlaces,
    exempt: List<ToldPlace> = notTold,
): CheckOutcome {
    val problems = mutableListOf<String>()
    val lines = registry(root, problems)
    val found = toldTexts(root, places, exempt, problems)
    lines.groupBy { it.id }.filterValues { it.size > 1 }.keys.forEach { problems += "$TOLD_SENTENCES: has the id $it twice." }
    val (_, openLines, openTexts) = match(lines, found)
    val changed = openLines.groupBy { it.base }.toMutableMap()
    for (text in openTexts) {
        val line = changed[text.base]?.firstOrNull()
        if (line != null) {
            changed[text.base] = changed.getValue(text.base).drop(1)
            problems += "${text.file}:${text.line}: the text ${line.id} changed and its line did not: \"${short(text)}\""
        } else {
            problems += "${text.file}:${text.line}: a text for the ${text.reader.name.lowercase()} has no line, ${text.base}: \"${short(text)}\""
        }
    }
    changed.values.flatten().forEach { problems += "$TOLD_SENTENCES: ${it.id} names a text that ${it.file} no longer has." }
    if (openLines.isNotEmpty() || openTexts.isNotEmpty()) {
        problems += "Run ./gradlew updateToldSentences and commit $TOLD_SENTENCES: a text that is new or changed is $NOT_MEASURED until somebody measures it."
    }
    return CheckOutcome(problems, "Told sentences: every text for a model or for the reader of a test report has its line in $TOLD_SENTENCES.")
}

/** Writes [TOLD_SENTENCES] anew: a text whose words did not change keeps its id and state, any other is [NOT_MEASURED]. */
internal fun updateToldSentences(
    root: File,
    places: List<ToldPlace> = toldPlaces,
    exempt: List<ToldPlace> = notTold,
): CheckOutcome {
    val problems = mutableListOf<String>()
    val lines = registry(root, problems)
    val found = toldTexts(root, places, exempt, problems)
    if (problems.isNotEmpty()) return CheckOutcome(problems, "")
    val (same, openLines, openTexts) = match(lines, found)
    val written = same.map { (line, text) -> ToldLine(line.id, text.reader, text.file, text.hash, line.state) }.toMutableList()
    val changed = openLines.groupBy { it.base }.toMutableMap()
    val used = lines.mapTo(mutableSetOf()) { it.id }
    for (text in openTexts) {
        val line = changed[text.base]?.firstOrNull()
        if (line != null) changed[text.base] = changed.getValue(text.base).drop(1)
        val id = line?.id ?: generateSequence(1) { it + 1 }.map { if (it == 1) text.base else "${text.base}.$it" }.first(used::add)
        written += ToldLine(id, text.reader, text.file, text.hash, NOT_MEASURED)
    }
    val page = root.resolve(TOLD_SENTENCES)
    val head = if (page.isFile) page.readText().lines().takeWhile { it.startsWith("#") || it.isBlank() } else emptyList()
    val order = compareBy<ToldLine>({ it.reader }, { it.file }, { it.base }, { it.id.removePrefix(it.base).drop(1).toIntOrNull() ?: 1 })
    page.writeText((head + written.sortedWith(order)).joinToString("\n", postfix = "\n"))
    return CheckOutcome(emptyList(), "Told sentences: wrote $TOLD_SENTENCES; ${openTexts.size} new or changed.")
}

/** Prints each line of the registry with the words behind its hash. */
internal fun printToldSentences(root: File): CheckOutcome {
    val problems = mutableListOf<String>()
    val same = match(registry(root, problems), toldTexts(root, toldPlaces, notTold, problems)).same
    return CheckOutcome(problems, same.joinToString("\n") { (line, text) -> "$line\n    ${text.file}:${text.line}  ${text.text.words.trim()}" })
}

private data class Matched(val same: List<Pair<ToldLine, Found>>, val lines: List<ToldLine>, val texts: List<Found>)

private fun match(lines: List<ToldLine>, texts: List<Found>): Matched {
    val open = lines.toMutableList()
    val same = mutableListOf<Pair<ToldLine, Found>>()
    val rest = texts.filter { text ->
        val line = open.firstOrNull { it.base == text.base && it.reader == text.reader && it.file == text.file && it.hash == text.hash }
        if (line != null) {
            open.remove(line)
            same += line to text
        }
        line == null
    }
    return Matched(same, open, rest)
}

private fun short(text: Found): String = text.text.words.trim().let { if (it.length > 100) it.take(100) + "..." else it }

private fun registry(root: File, problems: MutableList<String>): List<ToldLine> {
    if (!root.resolve(TOLD_SENTENCES).isFile) return emptyList()
    val row = Regex("""(\S+) (model|agent) (\S+) ([0-9a-f]{$HASH_LENGTH}) (.+)""")
    return readPage(root, TOLD_SENTENCES).lines().filter { it.isNotBlank() && !it.startsWith("#") }.mapNotNull { line ->
        val parts = row.matchEntire(line)?.groupValues
        if (parts == null || parts[5] !in states) {
            problems += "$TOLD_SENTENCES: cannot read `$line`; expected `<id> <model|agent> <file> <hash> <measured|not measured>`."
            null
        } else {
            ToldLine(parts[1], ToldReader.entries.first { it.name.lowercase() == parts[2] }, parts[3], parts[4], parts[5])
        }
    }
}

private fun toldTexts(root: File, places: List<ToldPlace>, exempt: List<ToldPlace>, problems: MutableList<String>): List<Found> {
    val unused = (places + exempt).toMutableSet()
    val found = root.listFiles().orEmpty().filter { it.name.startsWith("kait") }.sortedBy { it.name }.flatMap { module ->
        sourceFiles(module.resolve("src/main/kotlin"), "kt").flatMap { file ->
            val path = file.relativeTo(root).invariantSeparatorsPath
            val here = places.filter { it.file == path }
            val source = KotlinSource(file.readText().replace("\r\n", "\n"))
            val reader = here.firstOrNull()?.reader ?: ToldReader.Model
            // A toString is for a log, such as `Source(id=...)`: a text for a reader stands in a function of its own.
            val told = if (reader == ToldReader.Agent) source.declarationTexts() else source.expressionTexts().filter { it.declaration != "toString" }
            val handed = if (reader == ToldReader.Agent) emptyList() else source.handedToModel()
            told.filter { text ->
                val placed = here.filter { it.holds(path, text) }
                val left = exempt.filter { it.holds(path, text) }
                unused -= placed.toSet()
                unused -= left.toSet()
                left.isEmpty() && (placed.isNotEmpty() || !text.inException && (handed.any { text.start in it } || source.isDescription(text, reader)))
            }.map { text ->
                val line = source.code.substring(0, text.start).count { it == '\n' } + 1
                Found("${module.name.removePrefix("kait-")}/${file.nameWithoutExtension}.${text.declaration}", reader, path, line, text)
            }.distinctBy { it.base + it.hash }
        }
    }
    unused.forEach { place ->
        problems += "ToldSentences.kt names a place without a text: " +
            listOfNotNull(place.file, place.declaration, place.phrase?.let { "\"$it\"" }).joinToString(", ") + "."
    }
    return found
}

private fun KotlinSource.isDescription(text: ToldText, reader: ToldReader): Boolean =
    reader == ToldReader.Model && modelArgument.containsMatchIn(code.substring(maxOf(0, text.start - 40), text.start))

/** Where the arguments of each call of [call] stand, with the lambda behind them. */
private fun KotlinSource.calls(call: Regex): List<IntRange> = call.findAll(code)
    .filterNot { Regex("""\b(?:class|fun)\s+(?:\w+\.)?$""").containsMatchIn(code.substring(maxOf(0, it.range.first - 40), it.range.first)) }
    .map { found ->
        val end = close(found.range.last)
        val next = skipBlank(end, code.length)
        found.range.first until if (code.getOrNull(next) == '{' && '\n' !in code.substring(end, next)) close(next) else end
    }.toList()

/** Where the strings stand that [modelCall] gets, with each constant and each function for a text that its arguments name. */
private fun KotlinSource.handedToModel(): List<IntRange> {
    val texts = declarations().filter { it.isText(code) }.groupBy { it.name }
    val handed = calls(modelCall).toMutableList()
    var next = 0
    while (next < handed.size) {
        val arguments = text.substring(handed[next].first, handed[next].last + 1)
        next++
        Regex("""\b[A-Z][A-Z_]{2,}\b|\b\w+(?=\()""").findAll(arguments).flatMap { texts[it.value].orEmpty() }
            .map { it.start until it.end }.filterNot { it in handed }.toList().let(handed::addAll)
    }
    return handed
}

/** Two words with a space between them, so no name of a field or of an event. */
private val sentence = Regex("""[A-Za-z]{2,}[^\sA-Za-z]* +(?:\S* +)*?\S*[A-Za-z]{2,}""")

private fun List<KotlinString>.joined(): String = joinToString("") { it.words }.replace(Regex("""\s+"""), " ")

/** The texts of a file whose reader is a model: the strings that `+` joins are one text, and each branch is a text of its own. */
private fun KotlinSource.expressionTexts(): List<ToldText> {
    val declarations = declarations()
    val left = calls(developerCall)
    val groups = mutableListOf<MutableList<KotlinString>>()
    for (string in strings) {
        val before = groups.lastOrNull()
        val between = before?.let { code.substring(it.last().end, string.start).trim() }
        val joined = between != null && (between.startsWith("+") || between.endsWith("+")) &&
            between.none { it == ';' } && "->" !in between && !Regex("""\b(?:va[lr]|return|fun|const)\b""").containsMatchIn(between)
        if (joined) before!! += string else groups += mutableListOf(string)
    }
    return groups.map { group ->
        val start = group.first().start
        ToldText(nameAt(declarations, start), start, group.joined(), left.any { start in it })
    }.filter { sentence.containsMatchIn(it.words) }
}

/** The texts of a file whose reader has a test report, which is read as a whole: one for each declaration. */
private fun KotlinSource.declarationTexts(): List<ToldText> {
    val left = calls(internalCall)
    return expressionTexts().filterNot { text -> left.any { text.start in it } }
        .groupBy { it.declaration }
        .map { (name, texts) -> ToldText(name, texts.first().start, texts.joinToString(" / ") { it.words.trim() }) }
}

private class Declaration(val start: Int, val end: Int, val kind: String, val name: String) {
    /** Whether this is a constant that is a string, or a function that returns one. */
    fun isText(code: String): Boolean = code.substring(start, end).let { body ->
        if (kind == "fun") Regex("""\)\s*(?::\s*String\??\s*[={]|=\s*")""").containsMatchIn(body) else Regex("""^[^=]*=\s*"""").containsMatchIn(body)
    }
}

private val named = Regex(
    """^( *)(?:@[\w.:]+(?:\([^)\n]*\))? )*(?:(?:public|private|internal|protected|override|abstract|open|suspend|inline|const|""" +
        """operator|tailrec|infix|data|enum|sealed|value|companion|fun(?= interface)) )*(fun|val|var|class|interface|object)\b""" +
        """(?: <[^(]*?>)?(?: (?:[\w<>?*, ]+\.)?(\w+))?""",
    RegexOption.MULTILINE,
)

/** The declarations of the file. One ends before the next line that is indented no deeper and does not close a bracket. */
private fun KotlinSource.declarations(): List<Declaration> = named.findAll(code).map { found ->
    val indent = found.groupValues[1].length
    var at = code.indexOf('\n', found.range.last)
    while (at >= 0) {
        val next = code.indexOf('\n', at + 1).let { if (it < 0) code.length else it }
        val line = code.substring(at + 1, minOf(next, code.length).coerceAtLeast(at + 1))
        if (line.isNotBlank() && line.takeWhile { it == ' ' }.length <= indent && line.trimStart()[0] !in ")]}") break
        at = if (next == code.length) -1 else next
    }
    Declaration(found.range.first, if (at < 0) code.length else at, found.groupValues[2], found.groupValues[3])
}.filter { it.name.isNotEmpty() }.toList()

/** The function around [at], or the property or class when no function is, never a value inside a function. */
private fun nameAt(declarations: List<Declaration>, at: Int): String {
    val around = declarations.filter { at in it.start until it.end }
    return (around.lastOrNull { it.kind == "fun" } ?: around.lastOrNull())?.name ?: "file"
}
