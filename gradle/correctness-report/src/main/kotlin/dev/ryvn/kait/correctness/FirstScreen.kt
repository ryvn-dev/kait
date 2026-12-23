package dev.ryvn.kait.correctness

import java.io.File

/** How much of a page a reader may see before deciding whether to read on. */
internal const val FIRST_SCREEN_BYTES: Int = 1536

internal const val FIRST_SCREEN_START: String = "<!-- first-screen:start -->"
internal const val FIRST_SCREEN_END: String = "<!-- first-screen:end -->"

/** The pages that open with their rules. A page not listed here is not checked. */
internal val firstScreenPages: List<String> = listOf(
    "docs/guarantees.md",
    "llms.txt",
    "docs/limitations.md",
    "docs/durable-steps.md",
    "docs/approval-in-the-loop.md",
)

/**
 * Checks that each of [pages] states its rules in one block between [FIRST_SCREEN_START] and [FIRST_SCREEN_END] that
 * ends within the page's first [FIRST_SCREEN_BYTES] bytes and holds a bullet that is more than a link. Whether the
 * rules are the right ones is for a reviewer.
 */
fun checkFirstScreen(root: File, pages: List<String> = firstScreenPages): CheckOutcome {
    val problems = pages.mapNotNull { page -> firstScreenProblem(root, page)?.let { "$page: $it" } }
    return CheckOutcome(problems, "First screen: ${pages.size} pages state their rules in their first $FIRST_SCREEN_BYTES bytes: ${pages.joinToString()}.")
}

private fun firstScreenProblem(root: File, page: String): String? {
    if (!root.resolve(page).isFile) return "the page does not exist."
    val text = readPage(root, page)
    val starts = text.split(FIRST_SCREEN_START).size - 1
    val ends = text.split(FIRST_SCREEN_END).size - 1
    if (starts != 1 || ends != 1 || text.indexOf(FIRST_SCREEN_END) < text.indexOf(FIRST_SCREEN_START)) {
        return "needs exactly one `$FIRST_SCREEN_START` ... `$FIRST_SCREEN_END` block with the page's rules."
    }
    val end = text.substringBefore(FIRST_SCREEN_END).toByteArray().size + FIRST_SCREEN_END.length
    if (end > FIRST_SCREEN_BYTES) return "the rules block ends at byte $end, past the first $FIRST_SCREEN_BYTES; shorten it."
    val block = text.substringAfter(FIRST_SCREEN_START).substringBefore(FIRST_SCREEN_END)
    val rules = bullets(block).map { it.replace(Regex("""\[[^\]]*]\([^)]*\)"""), "") }
    return if (rules.none { rule -> rule.any(Char::isLetter) }) "the rules block holds no rule: write each as a `- ` bullet that says more than a link." else null
}
