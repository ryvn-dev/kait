package dev.ryvn.kait.correctness

import java.io.File

internal const val COVERAGE_LEDGER_PAGE: String = "docs/coverage-ledger.md"

private const val DISABLED_TESTS = "Disabled tests"

/** A test, or a whole test class, that `@Ignore` or `@Disabled` turns off: `File.kt: name`, and the file's path. */
internal class DisabledTest(val name: String, val path: String)

/**
 * Checks that the list under `### Disabled tests` in docs/coverage-ledger.md and the tests under [root] marked `@Ignore`
 * (or JUnit's `@Disabled`) are the same. An entry of the list starts with the file and the test's name, each in backticks.
 */
fun checkDisabledTests(root: File): CheckOutcome {
    val problems = mutableListOf<String>()
    val heading = "\n### $DISABLED_TESTS\n"
    val gaps = section(readPage(root, COVERAGE_LEDGER_PAGE), "Known gaps").orEmpty()
    if (heading !in gaps) problems += "it has no '### $DISABLED_TESTS' under '## Known gaps'."

    val listed = bullets(gaps.substringAfter(heading, "").substringBefore("\n### ")).mapNotNull { bullet ->
        val entry = Regex("""^`([^`]+\.(?:kt|java))`:\s*`([^`]+)`""").find(bullet)
        if (entry == null) problems += "'$bullet' must start with the file and the name of the test, as in `SomeTest.kt`: `the name`."
        entry?.let { "${it.groupValues[1]}: ${it.groupValues[2]}" }
    }.toMutableList()

    val disabled = disabledTests(root)
    disabled.filterNot { listed.remove(it.name) }
        .forEach { problems += "'$DISABLED_TESTS' does not list a disabled test: ${it.name} (${it.path})" }
    listed.forEach { problems += "'$DISABLED_TESTS' lists a test that no @Ignore marks: $it" }

    return CheckOutcome(
        problems.map { "$COVERAGE_LEDGER_PAGE: $it" },
        "Disabled tests: $COVERAGE_LEDGER_PAGE lists the ${disabled.size} test${if (disabled.size == 1) "" else "s"} marked @Ignore, and no other.",
    )
}

private val disabling = Regex("""@(?:\w+\.)*(?:Ignore|Disabled)\b""")
private val annotation = Regex("""@[\w.:]+""")
private val kotlinDeclaration = Regex("""(?:\w+\s+)*(?:fun|class|interface)\s+(?:<[^(]*>\s*)?(`[^`]+`|\w+)""")
private val javaMethod = Regex("""[\w<>\[\],.?\s]*\s(\w+)\s*\(""")

/** Every disabled test of the Kotlin and Java files under [root], in path order. Comments and strings do not count. */
internal fun disabledTests(root: File): List<DisabledTest> = sourceFiles(root, "kt", "java").flatMap { file ->
    val text = file.readText()
    if (!disabling.containsMatchIn(text)) return@flatMap emptyList()
    val source = KotlinSource(text)
    val path = file.relativeTo(root).invariantSeparatorsPath
    disabling.findAll(source.code).map { mark ->
        val at = source.afterAnnotations(mark.range.first)
        val declared = kotlinDeclaration.matchAt(source.code, at) ?: javaMethod.matchAt(source.code, at)
        val name = requireNotNull(declared) { "$path: cannot read which test the annotation at offset ${mark.range.first} disables." }
        DisabledTest("${file.name}: ${name.groupValues[1].trim('`')}", path)
    }.toList()
}

/** The offset of what the annotations from [from] on stand before. */
private fun KotlinSource.afterAnnotations(from: Int): Int {
    var at = from
    while (true) {
        val next = annotation.matchAt(code, at) ?: return at
        at = next.range.last + 1
        if (code.getOrNull(at) == '(') at = close(at)
        at = skipBlank(at, code.length)
    }
}
