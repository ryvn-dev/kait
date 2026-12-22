package dev.ryvn.kait.correctness

import java.io.File
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

internal const val GUARANTEES_PAGE: String = "docs/guarantees.md"

/** Something a guarantee can rest on that Kait does not check, and the words in an entry that show it rests on it. */
enum class Premise(val label: String, internal val signs: Regex) {
    StoreCompareAndSet(
        "store compare-and-set",
        Regex("""compare-and-set|\bstartStep\(\)|\bsaveRun\(\)|\bStaleVersion\b|in the transaction"""),
    ),
    StoreClock("store clock", Regex("""store's (?:time|clock)|database's""")),
    AuthenticatedPrincipal("authenticated principal", Regex("""\b(?:principal|tenant)\b|comes from the application""")),
    CancellationStopsEffect("cancellation stops the effect", Regex("""\bcancel""")),
    IdempotentDownstream("idempotent downstream", Regex("""other system|key is what keeps""")),
    McpServerHonoursKey("MCP server honours the key", Regex("""\bMCP\b""")),
}

/** One `###` entry of the guarantees page: its title and the paragraph after each bold label, on one line. */
internal class GuaranteeEntry(val title: String, val parts: Map<String, String>) {
    val level: String get() = parts["Evidence level"].orEmpty()

    /** What the entry says it promises, how it is kept and what it leaves out. */
    val claims: String
        get() = listOf("Guarantee", "Enforcement boundary", "Outside the guarantee").joinToString(" ") { parts[it].orEmpty() }

    val testClasses: List<String> get() = codeSpans(parts["Verification boundary"].orEmpty()).filter(testClassName::matches)

    private companion object {
        val testClassName = Regex("""[A-Z]\w*(?:Test|Contract)""")
    }
}

/** The entries of the page's guarantee sections, in page order; the sections after them hold no guarantee. */
internal fun guaranteeEntries(page: String): List<GuaranteeEntry> =
    listOf("Tool calls", "Errors and HTTP", "Stores and history").flatMap { heading ->
        section(page, heading).orEmpty().split("\n### ").drop(1).map { chunk ->
            val label = Regex("""^\*\*([^*]+)\.\*\*\s*(.*)$""")
            val parts = chunk.substringAfter('\n').split("\n\n").mapNotNull { paragraph ->
                label.find(paragraph.trim().replace(Regex("""\s*\n\s*"""), " "))?.let { it.groupValues[1] to it.groupValues[2] }
            }.toMap()
            GuaranteeEntry(chunk.substringBefore('\n').trim(), parts)
        }
    }

/** The counts of one test class in the last test run. */
internal class ClassResult(val tests: Int, val skipped: Int, val failed: Int)

/**
 * Checks the entries of docs/guarantees.md against the last test results under [root]: every test class an entry names
 * exists, ran, passed and skipped nothing, and the entry's level names exactly the premises its text rests on. Classes
 * whose name starts with `Postgres` may be skipped, since they run only with KAIT_TEST_POSTGRES_URL.
 */
fun checkGuarantees(root: File): CheckOutcome {
    val entries = guaranteeEntries(readPage(root, GUARANTEES_PAGE))
    if (entries.isEmpty()) return CheckOutcome(listOf("$GUARANTEES_PAGE has no guarantee entries."), "")
    val classes = TestClasses(root)
    val results = testResults(root)
    val problems = entries.flatMap { entry ->
        (levelProblems(entry) + testProblems(entry, classes, results)).map { "'${entry.title}': $it" }
    }
    val named = entries.flatMap { it.testClasses }.toSet()
    val resting = entries.count { "rests on:" in it.level }
    // Only Postgres classes may skip; any other skipped test is one of the problems.
    val skipped = named.flatMap(classes::runnable).toSet().count { (results[it]?.skipped ?: 0) > 0 }
    val except = if (skipped == 0) "" else ", except Postgres classes that skipped tests: $skipped (set KAIT_TEST_POSTGRES_URL to run them)"
    return CheckOutcome(
        problems,
        "Guarantees: ${entries.size} entries name ${named.size} test classes, all run in the last test results$except; " +
            "$resting entries name the premises they rest on.",
    )
}

internal fun levelProblems(entry: GuaranteeEntry): List<String> {
    val stated = levelLine.find(entry.level)
        ?: return listOf("the evidence level must start with 'Tested.', 'Tested; rests on: <premises>.', 'Trusted.' or 'Unverified.', got: ${entry.level}")
    if (stated.groupValues[1] != "Tested") return emptyList()
    val named = stated.groupValues[2].split(',').map(String::trim).filter(String::isNotEmpty)
    val shown = Premise.entries.filter { it.signs.containsMatchIn(entry.claims) }.map { it.label }
    val known = Premise.entries.map { it.label }
    return named.filter { it !in known }.map { "the level rests on '$it', which is not a premise the page defines: $known" } +
        (shown - named.toSet()).map { "its text rests on '$it', so the level must say so: Tested; rests on: ${shown.joinToString()}." } +
        (named.filter { it in known } - shown.toSet()).map { "the level rests on '$it', but nothing in the text says how." }
}

private val levelLine = Regex("""^(Tested|Trusted|Unverified)(?:; rests on: ([^.]+))?\.""")

private fun testProblems(entry: GuaranteeEntry, classes: TestClasses, results: Map<String, ClassResult>): List<String> {
    if (entry.testClasses.isEmpty()) return listOf("it names no test class.")
    val problems = mutableListOf<String>()
    var ran = 0
    for (name in entry.testClasses) {
        if (name !in classes) {
            problems += "test class $name does not exist."
            continue
        }
        val runnable = classes.runnable(name)
        val found = runnable.mapNotNull { concrete -> results[concrete]?.let { concrete to it } }
        if (found.isEmpty()) {
            problems += "test class $name has no test results; run ./gradlew test first."
            continue
        }
        for ((concrete, result) in found) {
            val optional = concrete.startsWith("Postgres")
            if (result.failed > 0) problems += "$concrete failed ${result.failed} of ${result.tests} tests."
            if (result.skipped > 0 && !optional) problems += "$concrete skipped ${result.skipped} of ${result.tests} tests."
            if (result.tests == 0) problems += "$concrete ran no test."
            if (result.tests > result.skipped) ran++
        }
    }
    if (problems.isEmpty() && ran == 0) problems += "none of its test classes ran a test."
    return problems
}

/** The classes declared in Kotlin files outside main code, and in the test kit, with the classes each one extends. */
internal class TestClasses(root: File) {
    private val supertypes: Map<String, Set<String>>

    init {
        val found = mutableMapOf<String, MutableSet<String>>()
        kotlinFiles(root)
            .filter { file ->
                val path = file.relativeTo(root).invariantSeparatorsPath
                "/src/main/" !in "/$path" || path.startsWith("kait-test/")
            }
            .forEach { file ->
                declaration.findAll(file.readText()).forEach { match ->
                    val parents = Regex("""[A-Z]\w*""").findAll(match.groupValues[2]).map { it.value }
                    found.getOrPut(match.groupValues[1]) { mutableSetOf() } += parents
                }
            }
        supertypes = found
    }

    operator fun contains(name: String): Boolean = name in supertypes

    /** [name] and every class that extends it, directly or through another: the ones whose results can hold its tests. */
    fun runnable(name: String): Set<String> {
        val reached = linkedSetOf(name)
        do {
            val added = supertypes.filter { (child, parents) -> child !in reached && parents.any { it in reached } }.keys
            reached += added
        } while (added.isNotEmpty())
        return reached
    }

    private companion object {
        /** A class declaration and, when it has any, its supertypes up to the body or the end of the paragraph. */
        val declaration = Regex("""(?m)^[ \t]*(?:(?:public|internal|private|abstract|open)\s+)*class\s+(\w+)(?:\([^{}]*?\))?(?:\s*:\s*((?:(?!\n\s*\n)[^{])*))?""")
    }
}

/** The last results of every test class under [root], by simple class name; same-named classes are added up. */
internal fun testResults(root: File): Map<String, ClassResult> {
    val factory = DocumentBuilderFactory.newInstance().apply {
        setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    }
    return root.walkTopDown()
        .onEnter { it.name !in setOf(".git", ".gradle", ".kotlin", "node_modules", "src") }
        .filter { it.name.startsWith("TEST-") && it.extension == "xml" && it.parentFile.invariantSeparatorsPath.endsWith("build/test-results/test") }
        .map { file ->
            val suite = factory.newDocumentBuilder().parse(file).documentElement
            fun count(attribute: String) = suite.getAttribute(attribute).toIntOrNull() ?: 0
            suite.getAttribute("name").substringAfterLast('.') to
                ClassResult(count("tests"), count("skipped"), count("failures") + count("errors"))
        }
        .groupBy({ it.first }, { it.second })
        .mapValues { (_, all) -> ClassResult(all.sumOf { it.tests }, all.sumOf { it.skipped }, all.sumOf { it.failed }) }
}
