package dev.ryvn.kait.release

import java.io.File
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Properties
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.system.exitProcess

/** The PostgreSQL tests of one module: how many ran, how many were skipped, and why they do not count, if so. */
class ModuleResults(val module: String, val tests: Int, val skipped: Int = 0, val problem: String? = null)

/**
 * The sources in a directory: the [commit] they are, and what differs from it.
 *
 * `git archive` writes the hash of its commit into [COMMIT_STAMP], so a copy without git knows its commit too.
 */
class Sources(val commit: String?, val uncommitted: List<String>, val archive: Boolean)

/** Says that the PostgreSQL tests ran green on [commit]. One file for each commit, in [RECORDS] of the repository. */
class PostgresRecord(
    val commit: String,
    val tree: String,
    val recorded: String,
    val jdk: String,
    val modules: List<ModuleResults>,
) {
    val text: String
        get() = buildString {
            appendLine("# The PostgreSQL tests on one commit. Written by requirePostgresSuite and preflight, read before an upload (RELEASING.md step 7).")
            appendLine("commit=$commit")
            appendLine("tree=$tree")
            appendLine("recorded=$recorded")
            appendLine("jdk=$jdk")
            modules.forEach {
                appendLine("${it.module}.tests=${it.tests}")
                appendLine("${it.module}.skipped=${it.skipped}")
            }
        }

    fun writeTo(directory: File): File {
        directory.mkdirs()
        return File(directory, "$commit.properties").apply { writeText(text) }
    }

    companion object {
        /** The record of [commit] in [directory], or null when there is none that can be read. */
        fun readFrom(directory: File, commit: String): PostgresRecord? {
            val file = File(directory, "$commit.properties").takeIf { it.isFile } ?: return null
            val values = Properties().apply { file.reader().use { load(it) } }
            val modules = file.readLines().map { it.substringBefore('=') }.filter { it.endsWith(".tests") }.map { it.removeSuffix(".tests") }
            return PostgresRecord(
                commit = values.getProperty("commit") ?: return null,
                tree = values.getProperty("tree") ?: return null,
                recorded = values.getProperty("recorded") ?: return null,
                jdk = values.getProperty("jdk") ?: return null,
                modules = modules.map { module ->
                    ModuleResults(
                        module,
                        tests = values.getProperty("$module.tests")?.toIntOrNull() ?: return null,
                        skipped = values.getProperty("$module.skipped")?.toIntOrNull() ?: return null,
                    )
                },
            )
        }
    }
}

const val COMMIT_STAMP: String = "gradle/release-guard/commit.txt"

/** Git-ignored and outside `build`, which `clean` and `preflight` empty between the tests and the upload. */
const val RECORDS: String = "release-records"

private val FULL_HASH = Regex("[0-9a-f]{40}")

private const val COMMAND = "start PostgreSQL, set KAIT_TEST_POSTGRES_URL and run ./gradlew requirePostgresSuite (RELEASING.md step 7)"

fun sourcesIn(directory: File): Sources {
    val stamp = File(directory, COMMIT_STAMP).takeIf { it.isFile }?.readText()?.trim().orEmpty()
    if (FULL_HASH.matches(stamp)) return Sources(stamp, emptyList(), archive = true)
    return try {
        // A copy inside another repository would be given that repository's commit.
        if (git(directory, "rev-parse", "--show-prefix").isNotBlank()) return Sources(null, emptyList(), archive = false)
        Sources(git(directory, "rev-parse", "HEAD").trim(), uncommitted(directory), archive = false)
    } catch (_: IllegalStateException) {
        Sources(null, emptyList(), archive = false)
    }
}

/** Reads the results of the test classes whose name starts with `Postgres` from a Gradle `test-results` directory. */
fun readResults(module: String, directory: File): ModuleResults {
    val factory = DocumentBuilderFactory.newInstance().apply {
        setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    }
    val suites = directory.listFiles { file -> file.name.startsWith("TEST-") && ".Postgres" in file.name && file.name.endsWith(".xml") }
        .orEmpty().sortedBy { it.name }.map { factory.newDocumentBuilder().parse(it).documentElement }
    fun count(attribute: String) = suites.sumOf { it.getAttribute(attribute).toInt() }
    fun names(vararg attributes: String) = suites.filter { suite -> attributes.any { suite.getAttribute(it).toInt() > 0 } }
        .joinToString { it.getAttribute("name").substringAfterLast('.') }
    val problem = when {
        count("tests") == 0 -> "$module has no PostgreSQL test results"
        count("failures") + count("errors") > 0 -> "$module has failed PostgreSQL tests in ${names("failures", "errors")}"
        count("skipped") > 0 -> "$module skipped PostgreSQL tests in ${names("skipped")}"
        else -> null
    }
    return ModuleResults(module, count("tests"), count("skipped"), problem)
}

/** Whether the upload may go on: a record of exactly this commit, a clean tree, and every one of [modules] with no skipped test. */
fun checkRecord(sources: Sources, modules: List<String>, record: PostgresRecord?): GuardReport {
    val short = sources.commit?.take(12)
    val missing = record?.let { modules.filter { name -> it.modules.none { it.module == name && it.tests > 0 && it.skipped == 0 } } }.orEmpty()
    val reason = when {
        short == null -> "the commit of this directory is not known, so no record can be found for it"
        sources.uncommitted.isNotEmpty() ->
            "the working tree is dirty (${sources.uncommitted.joinToString()}), and a record is about a commit; commit or remove that first"
        record == null -> "nothing says that the PostgreSQL tests ran green on $short"
        record.commit != sources.commit -> "the record is about ${record.commit.take(12)}, not about $short"
        record.tree !in setOf("clean", "archive") -> "the record of $short was made from a tree that was ${record.tree}"
        missing.isNotEmpty() -> "the record of $short has no full run for ${missing.joinToString()}"
        else -> null
    }
    if (reason != null || record == null) return stop("No upload: $reason; $COMMAND.")
    val tests = record.modules.filter { it.module in modules }.sumOf { it.tests }
    return GuardReport(
        listOf("[ok]   $tests PostgreSQL tests ran on $short, none skipped (${modules.joinToString()}; recorded ${record.recorded}, JDK ${record.jdk})"),
        passed = true,
    )
}

fun runRecordCheck(directory: File, modules: List<String>): GuardReport {
    val sources = sourcesIn(directory)
    return checkRecord(sources, modules, sources.commit?.let { PostgresRecord.readFrom(File(directory, RECORDS), it) })
}

/**
 * Before the tests: keeps in [started] which commit they will run on, or why they will not count. [strict] is
 * `requirePostgresSuite`, which stops here and not after half an hour of tests. [leftOut] is what narrows the run on the
 * command line, such as `--tests`.
 */
fun startSuite(directory: File, started: File, databaseSet: Boolean, strict: Boolean, leftOut: List<String> = emptyList()): GuardReport {
    val sources = sourcesIn(directory)
    val problem = when {
        !databaseSet -> "KAIT_TEST_POSTGRES_URL is not set, so the PostgreSQL tests would be skipped"
        leftOut.isNotEmpty() -> "${leftOut.joinToString()} on the command line leaves tests out"
        else -> sources.problem()
    }
    started.parentFile.mkdirs()
    started.writeText(problem ?: sources.commit.orEmpty())
    return when {
        problem == null -> GuardReport(emptyList(), passed = true)
        strict -> stop("No record would be written: $problem.")
        else -> GuardReport(emptyList(), passed = true)
    }
}

/** After the tests: writes the record when they ran in full on the commit that [started] names, and says why when not. */
fun recordSuite(directory: File, started: File, results: Map<String, File>, strict: Boolean): GuardReport {
    val modules = results.map { (module, tests) -> readResults(module, tests) }
    val sources = sourcesIn(directory)
    val atStart = started.takeIf { it.isFile }?.readText().orEmpty()
    val problems = if (FULL_HASH.matches(atStart)) {
        modules.mapNotNull { it.problem } +
            listOfNotNull(sources.problem() ?: "the commit was another one when the tests began".takeIf { atStart != sources.commit })
    } else {
        listOf(atStart.ifEmpty { "nothing says on which commit the tests began" })
    }
    if (problems.isNotEmpty()) {
        val line = "No record written: ${problems.joinToString("; ")}."
        return if (strict) stop(line) else GuardReport(listOf("PostgreSQL record: $line"), passed = true)
    }
    val record = PostgresRecord(
        commit = checkNotNull(sources.commit),
        tree = if (sources.archive) "archive" else "clean",
        recorded = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString(),
        jdk = System.getProperty("java.runtime.version"),
        modules = modules,
    )
    record.writeTo(File(directory, RECORDS))
    return GuardReport(
        listOf(
            "PostgreSQL suite: ${modules.sumOf { it.tests }} tests, none skipped (${modules.joinToString { "${it.module} ${it.tests}" }}).",
            "PostgreSQL record: $RECORDS/${record.commit}.properties",
        ),
        passed = true,
    )
}

private fun Sources.problem(): String? = when {
    commit == null -> "the commit of this directory is not known"
    uncommitted.isNotEmpty() -> "the working tree is dirty; commit or remove: ${uncommitted.joinToString()}"
    else -> null
}

private fun stop(line: String) = GuardReport(listOf("[stop] $line"), passed = false)

fun main(arguments: Array<String>) {
    val directory = File(".").absoluteFile.normalize()
    val rest = arguments.drop(1)
    fun suite() = rest.drop(2).associate { it.substringBefore('=') to File(it.substringAfter('=')) }
    val report = when (arguments.firstOrNull()) {
        "start" -> startSuite(directory, File(rest[0]), !System.getenv("KAIT_TEST_POSTGRES_URL").isNullOrBlank(), strict = rest[1] == "strict", leftOut = rest.drop(2))
        "record" -> recordSuite(directory, File(rest[0]), suite(), strict = rest[1] == "strict")
        "check" -> runRecordCheck(directory, rest)
        else -> error("Usage: start <file> <strict|lenient> [<what leaves tests out>...] | record <file> <strict|lenient> <module>=<test results>... | check <module>...")
    }
    report.lines.forEach(::println)
    if (!report.passed) exitProcess(1)
}
