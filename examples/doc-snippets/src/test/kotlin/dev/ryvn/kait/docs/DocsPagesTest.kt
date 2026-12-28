package dev.ryvn.kait.docs

import dev.ryvn.kait.KaitConfigurationException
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
        val errors = errorEntries()
        assertEquals(
            design.map { it[0] },
            errors.map { it.code },
            "docs/errors.md must have a `### KAIT-E...` heading for each code of the error table in DESIGN.md, in the same order",
        )
        val problems = design.zip(errors).flatMap { (row, entry) ->
            listOfNotNull(
                "${entry.code}: the first paragraph must be the text in DESIGN.md: ${row[1]}"
                    .takeIf { entry.paragraphs.first().removeSuffix(".") != row[1].removeSuffix(".") },
                "${entry.code}: the second paragraph, and only that one, must start with '$WHAT_TO_DO' and say it"
                    .takeIf { entry.paragraphs.size != 2 || entry.paragraphs[1].substringAfter(WHAT_TO_DO, "").isBlank() },
            )
        }
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
    }

    @Test
    fun `errors page has every code of the source and no other`() {
        val inSource = root.listFiles { file -> file.isDirectory && file.name.startsWith("kait") }.orEmpty()
            .flatMap { module -> module.resolve("src/main").walkTopDown().filter { it.extension == "kt" } }
            .flatMapTo(sortedSetOf()) { file -> CODE.findAll(file.readText()).map { it.value }.toList() }
        val reserved = errorEntries().filter { it.paragraphs.first().startsWith("Reserved;") }.map { it.code }
        assertEquals(listOf("KAIT-E100"), reserved, "only this code has an entry although no Kait exception carries it")
        assertEquals(inSource.toList(), errorEntries().map { it.code } - reserved, "codes in kait*/src/main and in docs/errors.md")
    }

    @Test
    fun `the address an exception prints is the one of its code's entry on the site`() {
        val site = Regex("""^val publishedSite = "(.+)"$""", RegexOption.MULTILINE)
            .find(page("gradle/site.gradle.kts").readText())?.groupValues?.get(1)
        val anchors = headingAnchors(page("docs/errors.md"))
        val printed = errorEntries().map { KaitConfigurationException(it.code, "Refused.").toString().substringAfter(" See ", "") }
        val wrong = printed.filterNot { it.startsWith("${site}errors/#") && it.substringAfter('#') in anchors }
        assertTrue(printed.isNotEmpty() && wrong.isEmpty(), "not an entry of ${site}errors/: $wrong")
    }

    @Test
    fun `the KDoc of KaitConfigurationException names every code the errors page gives it`() {
        val source = page("kait-api/src/main/kotlin/dev/ryvn/kait/Errors.kt").readText()
        val kdoc = source.substringBefore("public class KaitConfigurationException(").substringAfterLast("/**")
        val missing = errorEntries()
            .filter { "KaitConfigurationException" in it.paragraphs.first() }
            .map { it.code.removePrefix("KAIT-") }
            .filterNot { it in kdoc }
        assertTrue(missing.isEmpty(), "KaitConfigurationException's KDoc must name $missing")
    }

    @Test
    fun `every relative link in the READMEs, docs and llms files resolves, anchors included`() {
        val pages = listOf("README.md", "AGENTS.md", "llms.txt", "llms-full.txt", "examples/README.md", "site/home.md").map(::page) +
            moduleReadmes() +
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
    fun `the pages a newcomer opens first run a program first and use plain words`() {
        val problems = listOf("README.md", "docs/quickstart.md", "site/home.md").flatMap { name ->
            val lines = page(name).readLines()
            val firstCompiledBlock = lines.indexOfFirst { it.startsWith("<!-- snippet:") } + 2
            val words = lines.take(150).withIndex().flatMap { (index, line) ->
                LOOK_UP_TERMS.findAll(line).map { "$name:${index + 1}: ${it.value} needs a glossary" }.toList()
            }
            words + listOfNotNull(
                "$name: the first compiled Kotlin block must start by line 40; it starts at line $firstCompiledBlock"
                    .takeIf { firstCompiledBlock !in 2..40 },
            )
        }
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
        val lines = page("README.md").readLines()
        val readNext = lines.indexOf("## What to read next")
        assertTrue(readNext >= 0, "README.md needs a '## What to read next' section")
        val nextHeading = (readNext + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") } ?: lines.size
        val lastLine = (nextHeading - 1 downTo readNext).first { lines[it].isNotBlank() } + 1
        assertTrue(lastLine < 150, "'What to read next' must end before line 150; it ends at line $lastLine")
    }

    @Test
    fun `the modules page and the site's list for agents state the Kotlin floor the build tests`() {
        val floor = Regex("""^kotlin-consumer-floor = "(.+)"$""", RegexOption.MULTILINE)
            .find(page("gradle/libs.versions.toml").readText())?.groupValues?.get(1)
        listOf("docs/modules.md", "site/llms-head.md").forEach { name ->
            val stated = Regex("""Oldest consumer Kotlin tested: (\d+(?:\.\d+)+)""").findAll(page(name).readText())
            assertEquals(listOf(floor), stated.map { it.groupValues[1] }.toList(), name)
        }
    }

    @Test
    fun `the README of each experimental module says so and how to add it`() {
        val readmes = moduleReadmes()
        assertTrue(readmes.isNotEmpty(), "no kait*/README.md found")
        val experimental = page("gradle/modules.txt").readLines()
            .mapNotNull { Regex("""^(kait\S*)\s+published\s+experimental$""").find(it)?.groupValues?.get(1) }
        val unpublished = page("gradle/modules.txt").readLines()
            .mapNotNull { Regex("""^(kait\S*)\s+unpublished\s""").find(it)?.groupValues?.get(1) }
        val problems = readmes.flatMap { readme ->
            val module = readme.parentFile.name
            val text = readme.readText()
            val dependency = if (module in unpublished) "project(\":$module\")" else "\"io.github.ryvn-dev:$module:"
            listOfNotNull(
                "$module/README.md must say in its first paragraph that it is experimental"
                    .takeIf { module in experimental && !text.lines().drop(1).first { it.isNotBlank() }.startsWith("Experimental") },
                "$module/README.md must show $dependency".takeIf { dependency !in text },
            )
        }
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
    }

    private fun moduleReadmes(): List<File> =
        root.listFiles { file -> file.isDirectory && file.name.startsWith("kait") }.orEmpty()
            .map { it.resolve("README.md") }.filter { it.isFile }.sorted()

    private class ErrorEntry(val code: String, val paragraphs: List<String>)

    private fun errorEntries(): List<ErrorEntry> =
        page("docs/errors.md").readText().split(Regex("""^(?=#{2,3} )""", RegexOption.MULTILINE))
            .filter { it.startsWith("### ") }
            .map { entry ->
                val parts = entry.trim().split(Regex("""\n\s*\n""")).map { it.replace('\n', ' ').trim() }
                ErrorEntry(parts.first().removePrefix("### "), parts.drop(1).ifEmpty { listOf("") })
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
        const val WHAT_TO_DO = "**What to do:** "
        val CODE = Regex("""KAIT-E\d{3}""")
        val LINK = Regex("""\[(?:[^\[\]]|\[[^\]]*\])*\]\(([^)\s]+)(?:\s+"[^"]*")?\)""")
        val LINK_TEXT = Regex("""\[([^\]]*)\]\([^)]*\)""")
        val SCHEME = Regex("""^[a-zA-Z][a-zA-Z0-9+.-]*:""")
        val INLINE_CODE = Regex("`[^`]*`")
        val HEADING = Regex("""^#{1,6}\s+(.*?)\s*#*\s*$""")
        /** `idempotencyKey` is a name the first example has to write, and the pages say beside it what it does. */
        val LOOK_UP_TERMS = Regex(
            """\bidempoten(?!cyKey\b)\w*|enforcement boundar\w*|verification-native|durable step\w*|\blease\w*""",
            RegexOption.IGNORE_CASE,
        )
    }
}
