package dev.ryvn.kait.correctness

import java.io.File

/** How many lines of a KDoc an editor's popup or a reader of the source surely shows. */
internal const val FIRST_KDOC_LINES: Int = 3

/** The one sentence that says where a write is declared how to search it, without code signs and links. */
internal const val SEARCH_ADVICE: String = "verifyWrites in kait-test searches this write under stops, lost replies and repeats."

/** The first lines of the KDoc of every public function called [name] in [file] of kait-api say [words]. */
internal class KDocRule(val file: String, val name: String, val words: List<String>)

internal val writeRules: List<KDocRule> = listOf(
    KDocRule("Tools.kt", "writeTool", listOf("unknown", "KAIT-E123", SEARCH_ADVICE)),
    KDocRule("RunScope.kt", "durableStep", listOf("unknown", "KAIT-E123", SEARCH_ADVICE)),
    KDocRule("AgentTurns.kt", "start", listOf("unknown", "KAIT-E126")),
    KDocRule("AgentTurns.kt", "resume", listOf("unknown", "KAIT-E126")),
    KDocRule("Tools.kt", "requireApproval", listOf(SEARCH_ADVICE)),
    KDocRule("Tools.kt", "limitTotal", listOf(SEARCH_ADVICE)),
)

private const val API = "kait-api/src/main/kotlin/dev/ryvn/kait"

private val declaration =
    Regex("""\bpublic\s+(?:(?:abstract|open|suspend|inline)\s+)*fun\s+(?:<[^(]*?>\s*)?(?:[A-Z][\w<>*]*\.)?(\w+)\s*\(""")

/**
 * Checks that who declares a write, or runs a turn that may hold one, reads of its unknown outcome and of the search for
 * it at once: in the first [FIRST_KDOC_LINES] lines of the KDoc of every function [writeRules] names, and in the pages
 * that show how to declare a write.
 */
internal fun checkWriteAdvice(root: File): CheckOutcome {
    val problems = mutableListOf<String>()
    var functions = 0
    for (rule in writeRules) {
        val path = "$API/${rule.file}"
        val source = KotlinSource(page(root, path))
        val named = declaration.findAll(source.code).filter { it.groupValues[1] == rule.name }.toList()
        if (named.isEmpty()) problems += "$path: has no public function called ${rule.name}."
        functions += named.size
        for (function in named) {
            val kdoc = source.kdocs.lastOrNull { it.end <= function.range.first && onlyAnnotations(source.code.substring(it.end, function.range.first)) }
            val first = plain(kdoc?.text.orEmpty().lines().take(FIRST_KDOC_LINES).joinToString(" "))
            val missing = rule.words.filterNot { it in first }
            if (missing.isNotEmpty()) {
                val line = source.code.substring(0, function.range.first).count { it == '\n' } + 1
                problems += "$path:$line: the first $FIRST_KDOC_LINES KDoc lines of ${rule.name} " +
                    "do not say ${missing.joinToString(" and ") { "\"$it\"" }}."
            }
        }
    }
    val passages = mapOf(
        "docs/guide/tools.md, \"A write tool\"" to section(page(root, "docs/guide/tools.md"), "A write tool"),
        "docs/guide/approval.md, before its first section" to page(root, "docs/guide/approval.md").substringBefore("\n## "),
        "docs/errors.md, KAIT-E123" to page(root, "docs/errors.md").substringAfter("\n### KAIT-E123\n", "").substringBefore("\n### "),
        "llms.txt, its first screen" to page(root, "llms.txt").substringAfter(FIRST_SCREEN_START, "").substringBefore(FIRST_SCREEN_END),
    )
    passages.filterValues { SEARCH_ADVICE !in plain(it.orEmpty()) }.keys.forEach { problems += "$it: does not say \"$SEARCH_ADVICE\"" }
    return CheckOutcome(
        problems,
        "Write advice: $functions functions name the unknown outcome or the search for it in their first $FIRST_KDOC_LINES KDoc " +
            "lines, and ${passages.size} pages where they show a write.",
    )
}

private fun page(root: File, path: String): String = if (root.resolve(path).isFile) readPage(root, path) else ""

private fun onlyAnnotations(code: String): Boolean = Regex("""(?:\s|@[\w.:]+(?:\([^)]*\))?)*""").matches(code)

/** [text] on one line, with the words of a link in place of the link, and without backticks. */
private fun plain(text: String): String =
    text.replace(Regex("""\[([^\]]*)]\([^)]*\)"""), "$1").replace("`", "").replace(Regex("""\s+"""), " ")
