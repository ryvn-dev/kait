package dev.ryvn.kait.docs

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DocsPagesTest {
    private val root = File("../..").canonicalFile.also {
        check(File(it, "settings.gradle.kts").isFile) { "run from examples/doc-snippets; $it is not the root" }
    }

    private fun page(path: String) = File(root, path)

    @Test
    fun `errors page has every code of the design table with its meaning and a step to take`() {
        val design = tableRows(page("DESIGN.md"), "  | KAIT-E")
        val errors = tableRows(page("docs/errors.md"), "| KAIT-E")
        assertEquals(
            design.map { it[0] },
            errors.map { it[0] },
            "docs/errors.md must list the codes of the error table in DESIGN.md, in the same order",
        )
        val problems = design.zip(errors).flatMap { (designRow, errorsRow) ->
            listOfNotNull(
                "${designRow[0]}: the meaning must be the text in DESIGN.md: ${designRow[1]}"
                    .takeIf { errorsRow.getOrNull(1) != designRow[1] },
                "${designRow[0]}: the 'What to do' cell is empty".takeIf { errorsRow.getOrNull(2).isNullOrBlank() },
            )
        }
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
    }

    @Test
    fun `the KDoc of KaitConfigurationException names every code the errors page gives it`() {
        val source = page("kait-api/src/main/kotlin/dev/ryvn/kait/Errors.kt").readText()
        val kdoc = source.substringBefore("public class KaitConfigurationException(").substringAfterLast("/**")
        val missing = tableRows(page("docs/errors.md"), "| KAIT-E")
            .filter { "KaitConfigurationException" in it[1] }
            .map { it[0].removePrefix("KAIT-") }
            .filterNot { it in kdoc }
        assertTrue(missing.isEmpty(), "KaitConfigurationException's KDoc must name $missing")
    }

    @Test
    fun `every relative link in the README, docs and llms files resolves, anchors included`() {
        val pages = listOf("README.md", "AGENTS.md", "llms.txt", "llms-full.txt", "examples/README.md").map(::page) +
            page("docs").walkTopDown().filter { it.isFile && it.extension == "md" }.sorted()
        val problems = pages.flatMap(::linkProblems)
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
    }

    @Test
    fun `the paths listed under Links in the llms files exist`() {
        val problems = listOf("llms.txt", "llms-full.txt").flatMap { name ->
            page(name).readLines()
                .dropWhile { it != "## Links" }
                .drop(1)
                .takeWhile { !it.startsWith("## ") }
                .mapNotNull { Regex("""^- (\S+) — """).find(it)?.groupValues?.get(1) }
                .filterNot { page(it).exists() }
                .map { "$name: $it does not exist" }
        }
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
    }

    @Test
    fun `the import table of the llms files names imports that compile`() {
        val compiled = root.listFiles { file -> file.isDirectory && (file.name == "examples" || file.name.startsWith("kait-")) }
            .orEmpty()
            .flatMap { module -> module.walkTopDown().onEnter { it.name != "build" }.filter { it.extension == "kt" } }
            .flatMapTo(mutableSetOf()) { file -> file.readLines().filter { it.startsWith("import dev.ryvn.kait.") } }
        val problems = listOf("llms.txt", "llms-full.txt").flatMap { name ->
            val rows = tableRows(page(name), "| `dev.ryvn.kait")
            assertTrue(rows.isNotEmpty(), "$name has no import table")
            rows.flatMap { (from, names) ->
                val source = from.substringAfter('`').substringBefore('`')
                INLINE_CODE.findAll(names).map { "import $source.${it.value.trim('`')}" }.toList()
            }.filterNot { it in compiled }.map { "$name: no compiled source has `$it`" }
        }
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
    }

    @Test
    fun `the README runs a program first and keeps its first screen in plain words`() {
        val lines = page("README.md").readLines()
        val firstCompiledBlock = lines.indexOfFirst { it.startsWith("<!-- snippet:") } + 2
        assertTrue(
            firstCompiledBlock in 2..40,
            "the first compiled Kotlin block must start by line 40; it starts at line $firstCompiledBlock",
        )
        val readNext = lines.indexOf("## What to read next")
        assertTrue(readNext >= 0, "README.md needs a '## What to read next' section")
        val nextHeading = (readNext + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") } ?: lines.size
        val lastLine = (nextHeading - 1 downTo readNext).first { lines[it].isNotBlank() } + 1
        assertTrue(lastLine < 150, "'What to read next' must end before line 150; it ends at line $lastLine")
        val found = lines.take(150).withIndex().flatMap { (index, line) ->
            LOOK_UP_TERMS.findAll(line).map { "line ${index + 1}: ${it.value}" }.toList()
        }
        assertTrue(found.isEmpty(), "the first 150 README lines need a glossary:\n" + found.joinToString("\n"))
    }

    private fun tableRows(file: File, prefix: String): List<List<String>> =
        file.readLines().filter { it.startsWith(prefix) }.map { line ->
            line.trim().removePrefix("|").removeSuffix("|").split(" | ").map(String::trim)
        }

    private fun linkProblems(file: File): List<String> {
        val name = file.relativeTo(root).path
        return outsideFences(file)
            .flatMap { line -> LINK.findAll(line.replace(INLINE_CODE, "")).map { it.groupValues[1] }.toList() }
            .filterNot { SCHEME.containsMatchIn(it) }
            .mapNotNull { target ->
                val path = target.substringBefore('#')
                val anchor = target.substringAfter('#', "")
                val destination = if (path.isEmpty()) file else File(file.parentFile, path).canonicalFile
                when {
                    !destination.exists() -> "$name: $target does not exist"
                    anchor.isNotEmpty() && destination.isFile && destination.extension == "md" &&
                        anchor !in headingAnchors(destination) -> "$name: $target names no heading there"
                    else -> null
                }
            }
    }

    private fun outsideFences(file: File): List<String> {
        var inFence = false
        return file.readLines().filter { line ->
            if (line.trimStart().startsWith("```")) inFence = !inFence
            !inFence && !line.trimStart().startsWith("```")
        }
    }

    private fun headingAnchors(file: File): Set<String> {
        val seen = mutableMapOf<String, Int>()
        return outsideFences(file).mapNotNull { HEADING.matchEntire(it)?.groupValues?.get(1) }.map { text ->
            val base = slug(text)
            val count = seen.getOrDefault(base, 0)
            seen[base] = count + 1
            if (count == 0) base else "$base-$count"
        }.toSet()
    }

    private fun slug(heading: String): String =
        heading.replace(LINK_TEXT, "$1").replace("`", "").replace("*", "").trim().lowercase()
            .filter { it.isLetterOrDigit() || it == ' ' || it == '-' || it == '_' }
            .replace(' ', '-')

    private companion object {
        val LINK = Regex("""\[(?:[^\[\]]|\[[^\]]*\])*\]\(([^)\s]+)(?:\s+"[^"]*")?\)""")
        val LINK_TEXT = Regex("""\[([^\]]*)\]\([^)]*\)""")
        val SCHEME = Regex("""^[a-zA-Z][a-zA-Z0-9+.-]*:""")
        val INLINE_CODE = Regex("`[^`]*`")
        val HEADING = Regex("""^#{1,6}\s+(.*?)\s*#*\s*$""")
        val LOOK_UP_TERMS = Regex(
            """idempoten\w*|enforcement boundar\w*|verification-native|durable step\w*|\blease\w*""",
            RegexOption.IGNORE_CASE,
        )
    }
}
