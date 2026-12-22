package dev.ryvn.kait.correctness

import java.io.File

internal const val THREAT_MODEL_PAGE: String = "docs/threat-model.md"

/** What a test name starts with when the test pins behaviour a reader might not expect. */
private const val CURRENT_BEHAVIOUR = "current behaviour"

/**
 * Checks the two lists of docs/threat-model.md that other files own: the guarantees are the entry titles of
 * docs/guarantees.md, in order, and the known bugs are the tests under [root] whose name starts with
 * `current behaviour`, each with its file. Every known hole must link the limitation that describes it.
 */
fun checkThreatModel(root: File): CheckOutcome {
    val page = readPage(root, THREAT_MODEL_PAGE)
    val titles = guaranteeEntries(readPage(root, GUARANTEES_PAGE)).map { it.title }
    val pinned = currentBehaviourTests(root)
    val problems = mutableListOf<String>()

    val guarantees = listed(page, "What the runtime guarantees", problems).map { bullet ->
        val link = Regex("""^\[(.+?)]\(guarantees\.md#([^)]+)\)""").find(bullet)
        if (link == null) {
            problems += "guarantee bullet '$bullet' does not start with a link into guarantees.md."
            return@map bullet
        }
        val (title, anchor) = link.destructured
        if (anchor != anchorOf(title)) problems += "guarantee '$title' links #$anchor instead of #${anchorOf(title)}."
        title
    }
    (titles - guarantees.toSet()).forEach { problems += "the guarantee '$it' of $GUARANTEES_PAGE is not listed." }
    (guarantees - titles.toSet()).forEach { problems += "'$it' is listed as a guarantee, but $GUARANTEES_PAGE has no such entry." }
    if (guarantees.toSet() == titles.toSet() && guarantees != titles) problems += "the guarantees are not listed once each in the order of $GUARANTEES_PAGE."

    val bugs = listed(page, "Known bugs", problems).map { bullet ->
        val spans = codeSpans(bullet)
        val test = spans.firstOrNull { it.startsWith(CURRENT_BEHAVIOUR) }
        val file = spans.firstOrNull { it.endsWith(".kt") }
        if (test == null || file == null) problems += "known bug '$bullet' must name its test and the test's .kt file in backticks."
        "$file: $test"
    }
    (pinned - bugs.toSet()).forEach { problems += "a test pins current behaviour that 'Known bugs' does not list: $it" }
    (bugs - pinned.toSet()).forEach { problems += "'Known bugs' lists a test that does not exist: $it" }

    listed(page, "Known holes", problems).filter { "](limitations.md#" !in it }
        .forEach { problems += "known hole '$it' links no section of limitations.md." }

    return CheckOutcome(
        problems.map { "$THREAT_MODEL_PAGE: $it" },
        "Threat model: ${titles.size} guarantees and ${pinned.size} known bugs match $GUARANTEES_PAGE and the tests.",
    )
}

private fun listed(page: String, heading: String, problems: MutableList<String>): List<String> {
    val found = bullets(section(page, heading).orEmpty())
    if (found.isEmpty()) problems += "it has no list under '## $heading'."
    return found
}

/** Every test under [root] whose name starts with `current behaviour`, as `File.kt: name`. */
internal fun currentBehaviourTests(root: File): List<String> {
    val declaration = Regex("""(?m)^\s*(?:@Test\s+)?(?:(?:open|override|public)\s+)*fun\s+`($CURRENT_BEHAVIOUR[^`]*)`""")
    return kotlinFiles(root).flatMap { file ->
        declaration.findAll(file.readText()).map { "${file.name}: ${it.groupValues[1]}" }
    }
}
