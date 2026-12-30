package dev.ryvn.kait.correctness

import java.io.File

internal const val OVERCLAIMS_ALLOWED: String = "gradle/overclaims-allow.txt"

/** Phrases that claim more than tests and a bounded model can show. */
private val overclaims = listOf("proven", "prove", "proves", "proving", "IDOR-safe", "every guarantee", "cannot be walked around", "problem, not yours")

/**
 * Checks that no public page and no main source of a library module under [root] uses one of the [overclaims], also
 * across a line break. A line `<page>: <text>` of gradle/overclaims-allow.txt permits the phrases inside that text on
 * that page; a line whose text is gone, or holds no such phrase, is a problem too.
 */
fun checkOverclaims(root: File): CheckOutcome {
    val pages = publicPages(root)
    val problems = mutableListOf<String>()
    val allowed = readAllowed(root, problems)
    val permitted = allowed.associateWith { (page, text) ->
        pages[page]?.let { phrase(text).findAll(it).map(MatchResult::range).toList() }.orEmpty()
    }
    val used = mutableSetOf<Pair<String, String>>()
    for ((name, text) in pages) {
        for (words in overclaims) {
            for (hit in phrase(words).findAll(text)) {
                val permit = permitted.entries.firstOrNull { (entry, ranges) ->
                    entry.first == name && ranges.any { hit.range.first in it && hit.range.last in it }
                }
                if (permit != null) used += permit.key
                else problems += "$name:${text.take(hit.range.first).count { it == '\n' } + 1}: \"$words\" claims more than the tests show; say what was checked, or list the sentence in $OVERCLAIMS_ALLOWED."
            }
        }
    }
    (allowed - used).forEach { (page, text) -> problems += "$OVERCLAIMS_ALLOWED: \"$page: $text\" permits nothing on that page any more; remove it." }
    return CheckOutcome(problems, "Overclaims: ${pages.size} pages and sources use none of ${overclaims.size} phrases outside $OVERCLAIMS_ALLOWED (${allowed.size} permitted).")
}

/** The pages and the KDoc a reader of the project sees, by path; the changelog quotes the past and is not one of them. */
private fun publicPages(root: File): Map<String, String> {
    val single = listOf("README.md", "AGENTS.md", "DESIGN.md", "llms.txt", "llms-full.txt", "verification/README.md", "examples/README.md")
        .map(root::resolve).filter { it.isFile }
    val docs = root.resolve("docs").walkTopDown().filter { it.isFile && it.extension == "md" }.sortedBy { it.invariantSeparatorsPath }
    val modules = root.listFiles { file -> file.isDirectory && file.name.startsWith("kait") }.orEmpty().sorted()
    val examples = root.resolve("examples").listFiles().orEmpty().sorted()
    val readmes = (modules + examples).map { it.resolve("README.md") }.filter { it.isFile }
    val sources = modules.flatMap { kotlinFiles(it.resolve("src/main/kotlin")) }
    return (single + readmes + docs + sources).associate { file ->
        val path = file.relativeTo(root).invariantSeparatorsPath
        path to readPage(root, path)
    }
}

private fun readAllowed(root: File, problems: MutableList<String>): List<Pair<String, String>> {
    val file = root.resolve(OVERCLAIMS_ALLOWED)
    if (!file.isFile) return emptyList()
    return file.readLines().map(String::trim).filter { it.isNotEmpty() && !it.startsWith("#") }.mapNotNull { line ->
        val page = line.substringBefore(": ", "")
        if (page.isEmpty()) problems += "$OVERCLAIMS_ALLOWED: cannot read \"$line\"; expected <page>: <text>."
        (page to line.substringAfter(": ").trim()).takeIf { page.isNotEmpty() }
    }
}

/** [words] as whole words in any case, with any white space, quote mark, star of a KDoc line or line break between them. */
private fun phrase(words: String): Regex =
    Regex(words.split(' ').joinToString("""[\s>*]+""", """(?<!\w)""", """(?!\w)""") { Regex.escape(it) }, RegexOption.IGNORE_CASE)
