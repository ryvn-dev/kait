package dev.ryvn.kait.correctness

import java.io.File

/**
 * A number that says how something is stored: [inCode] finds it in [source], [stated] in a page whose line breaks are
 * spaces. [pages] must state it; no other page may state another. A pattern has one group that holds the number; [less]
 * is what a page states less than the code, 1 for the last version before it.
 */
internal class StoredFormat(
    val name: String,
    val source: String,
    val inCode: Regex,
    val stated: Regex,
    val pages: List<String>,
    val less: Int = 0,
)

private const val STORE = "kait-store-jdbc/src/main/kotlin/dev/ryvn/kait/store/jdbc"
private const val TURNS = "kait-core/src/main/kotlin/dev/ryvn/kait/core/Turns.kt"

private fun constant(name: String) = Regex("""\bconst val $name(?:: \w+)? = (\d+)L?\b""")

/** The phrases are the ones the pages use: a page that words one of them anew needs its phrase here. */
internal val storedFormats: List<StoredFormat> = listOf(
    StoredFormat(
        "the turn format", TURNS, constant("FORMAT"), Regex("""\bturn (?:in )?format (\d+)"""),
        listOf("docs/approval-in-the-loop.md", "docs/stores.md", "docs/compatibility.md"),
    ),
    StoredFormat(
        "the last earlier turn format", TURNS, constant("FORMAT"), Regex("""\bformats 2 to (\d+)"""),
        listOf("docs/approval-in-the-loop.md", "docs/stores.md", "docs/compatibility.md"), less = 1,
    ),
    StoredFormat(
        "the version of the execution tables", "$STORE/JdbcTransactions.kt", constant("EXECUTION_SCHEMA_VERSION"),
        Regex("""(?:\bexecution tables are schema version |\bexecution tables from version \d+ to |\('execution', )(\d+)"""),
        listOf("docs/stores.md", "docs/durable-steps.md", "docs/compatibility.md", "llms.txt", "llms-full.txt"),
    ),
    StoredFormat(
        "the last version of the execution tables that moves", "$STORE/JdbcTransactions.kt", constant("EXECUTION_SCHEMA_VERSION"),
        Regex("""\bversion 3 to (\d+)"""),
        listOf("docs/stores.md", "docs/durable-steps.md", "docs/errors.md", "docs/limitations.md", "llms.txt", "llms-full.txt"), less = 1,
    ),
    StoredFormat(
        "the oldest version whose code may use the execution tables", "$STORE/JdbcTransactions.kt", constant("EXECUTION_READS_VERSION"),
        Regex("""\('execution_reads', (\d+)"""), listOf("docs/stores.md"),
    ),
    StoredFormat(
        "the version of the conversation tables", "$STORE/JdbcTransactions.kt", constant("CONVERSATION_SCHEMA_VERSION"),
        Regex("""(?:\bconversation tables are version |\bconversation tables stay at version |\('conversation', )(\d+)"""),
        listOf("docs/stores.md", "docs/compatibility.md", "llms.txt", "llms-full.txt"),
    ),
    StoredFormat(
        "the format of a run record", "kait-core/src/main/kotlin/dev/ryvn/kait/core/RunRecordFormat.kt", constant("RUN_RECORD_FORMAT"),
        Regex("""\brun record format (\d+)"""), listOf("docs/durable-steps.md"),
    ),
    StoredFormat(
        "the version of the agent manifest", "kait-api/src/main/kotlin/dev/ryvn/kait/Manifest.kt", Regex("""put\("schemaVersion", (\d+)\)"""),
        Regex("""\bmanifest is schema version (\d+)"""), listOf("docs/guide/tools.md"),
    ),
    StoredFormat(
        "the version of a file of promises", "kait-test/src/main/kotlin/dev/ryvn/kait/test/Promises.kt", constant("PROMISES_VERSION"),
        Regex("""\bkait-promises (\d+)"""), listOf("docs/guide/verify.md"),
    ),
)

/**
 * Checks that every page under docs/, the llms files, README.md and DESIGN.md state the numbers of [formats] as the code
 * has them. CHANGELOG.md is history and is not read.
 */
internal fun checkStoredFormats(root: File, formats: List<StoredFormat> = storedFormats): CheckOutcome {
    val listed = formats.flatMap { it.pages }.toSet()
    val others = sourceFiles(root.resolve("docs"), "md").map { it.relativeTo(root).invariantSeparatorsPath }
    val pages = (listed + others + listOf("llms.txt", "llms-full.txt", "README.md", "DESIGN.md")).filter { root.resolve(it).isFile }
        .associateWith { readPage(root, it).replace(Regex("""\s+"""), " ") }
    val problems = mutableListOf<String>()
    for (format in formats) {
        val found = root.resolve(format.source).takeIf { it.isFile }?.let { format.inCode.findAll(it.readText()).toList() }.orEmpty()
        if (found.size != 1) {
            problems += "${format.source}: has ${format.name} ${found.size} times as `${format.inCode.pattern}`, and it must be there once."
            continue
        }
        val number = found.single().groupValues[1].toInt() - format.less
        for ((page, text) in pages) {
            val stated = format.stated.findAll(text).map { it.value to it.groupValues[1].toInt() }.toList()
            if (stated.isEmpty() && page in format.pages) problems += "$page: does not state ${format.name}, $number, as `${format.stated.pattern}`."
            for ((words, wrong) in stated.filter { it.second != number }.distinct()) {
                problems += "$page: says \"$words\", and ${format.name} is $number (${format.source})."
            }
        }
        (format.pages - pages.keys).forEach { problems += "$it: does not exist, and should state ${format.name}." }
    }
    return CheckOutcome(problems, "Stored formats: ${formats.size} numbers are the ones in the code, on ${listed.size} pages that must state them.")
}
