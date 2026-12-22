package dev.ryvn.kait

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** docs/guarantees.md names only tests, files and functions that exist, in the shape the page promises. */
class GuaranteesPageTest {
    private val root = listOf(File(".."), File(".")).first { File(it, "settings.gradle.kts").isFile }
    private val page = File(root, "docs/guarantees.md")
    private val text = page.readText()

    private val skipped = setOf("build", ".gradle", ".git", ".kotlin", "node_modules", "proofs")

    /** Classes, objects and interfaces declared in test sources, and in the test kit, which ships contract tests. */
    private val testClasses: Set<String> by lazy {
        val declaration = Regex("""\b(?:class|object|interface)\s+([A-Z]\w*)""")
        root.walkTopDown()
            .onEnter { it.name !in skipped }
            .filter { it.isFile && it.extension == "kt" }
            .filter { "/src/test/" in it.invariantSeparatorsPath || "/kait-test/src/main/" in it.invariantSeparatorsPath }
            .flatMap { file -> declaration.findAll(file.readText()).map { it.groupValues[1] } }
            .toSet()
    }

    private class Entry(val heading: String, val fields: Map<String, String>)

    /** The `###` entries of [section], each field the paragraph that starts with its bold label. */
    private fun entries(section: String): List<Entry> {
        val body = text.substringAfter("\n## $section\n").substringBefore("\n## ")
        return body.split("\n### ").drop(1).map { chunk ->
            val paragraphs = chunk.substringAfter('\n').split("\n\n").map { it.trim().replace('\n', ' ') }
            val fields = paragraphs.mapNotNull { paragraph ->
                Regex("""^\*\*([^*]+)\.\*\*\s*(.*)$""").find(paragraph)?.let { it.groupValues[1] to it.groupValues[2] }
            }.toMap()
            Entry(chunk.substringBefore('\n').trim(), fields)
        }
    }

    private val guaranteeSections = listOf("Tool calls", "Errors and HTTP", "Stores and history")
    private val guarantees by lazy { guaranteeSections.flatMap(::entries) }
    private fun ticks(paragraph: String): List<String> = Regex("`([^`]+)`").findAll(paragraph).map { it.groupValues[1] }.toList()

    @Test
    fun `every guarantee has the five parts and exactly one evidence level`() {
        assertTrue(guarantees.size >= 12, "expected at least 12 guarantees, found ${guarantees.size}")
        val levels = listOf("Tested", "Trusted", "Unverified")
        for (entry in guarantees) {
            for (field in listOf("Guarantee", "Enforcement boundary", "Verification boundary", "Evidence level", "Outside the guarantee")) {
                assertTrue(field in entry.fields, "'${entry.heading}' has no '**$field.**' paragraph")
            }
            val level = entry.fields.getValue("Evidence level")
            val named = levels.filter { Regex("""\b$it\b""").containsMatchIn(level) }
            assertEquals(1, named.size, "'${entry.heading}' must name exactly one evidence level, got: $level")
            assertTrue(level.startsWith(named.single()), "'${entry.heading}' evidence level must start with it: $level")
            if (named.single() == "Tested") {
                assertTrue(
                    ticks(entry.fields.getValue("Verification boundary")).isNotEmpty(),
                    "'${entry.heading}' is Tested but names no test",
                )
            }
        }
    }

    @Test
    fun `every test class the page names exists in the tree`() {
        val testLike = Regex("""^[A-Z]\w*(Test|Contract)$""")
        val named = ticks(text).filter { testLike.matches(it) } +
            guarantees.flatMap { entry -> ticks(entry.fields.getValue("Verification boundary")) } +
            entries("Seven defects found in 0.1.0-alpha.1 and what changed").flatMap { ticks(it.fields["Pinned by"].orEmpty()) }
        val missing = named.toSet().filter { it !in testClasses }.sorted()
        assertTrue(named.isNotEmpty(), "the page names no test class")
        assertTrue(missing.isEmpty(), "docs/guarantees.md names test classes that do not exist: $missing")
    }

    @Test
    fun `every enforcement boundary links files that exist and names what they declare`() {
        val link = Regex("""\]\(([^)#]+)\)""")
        for (entry in guarantees) {
            val boundary = entry.fields.getValue("Enforcement boundary")
            val files = link.findAll(boundary).map { File(page.parentFile, it.groupValues[1]).normalize() }.toList()
            assertTrue(files.isNotEmpty(), "'${entry.heading}' links no source file")
            files.forEach { assertTrue(it.isFile, "'${entry.heading}' links ${it.path}, which does not exist") }
            val sources = files.map { it.readText() }
            for (token in ticks(boundary).filter { Regex("""^[A-Z][A-Za-z0-9]*$""").matches(it) }) {
                assertTrue(
                    sources.any { Regex("""\b$token\b""").containsMatchIn(it) },
                    "'${entry.heading}' names $token, which none of its linked files mentions",
                )
            }
            for ((function, linked) in functionsByLink(boundary)) {
                val without = linked.filterNot { path ->
                    Regex("""\bfun\b[^(=]*?\b$function\s*\(""").containsMatchIn(File(page.parentFile, path).readText())
                }
                assertTrue(linked.isNotEmpty(), "'${entry.heading}' names $function() before it links a file")
                assertTrue(without.isEmpty(), "'${entry.heading}' names $function(), which $without does not declare")
            }
        }
    }

    /** Each `name()` or `Type.name()` of [boundary] with the links it follows: the last one, or the last few in a row. */
    private fun functionsByLink(boundary: String): List<Pair<String, List<String>>> {
        val mark = Regex("""\[`[^`]+`]\(([^)#]+)\)|`(?:\w+\.)?(\w+)\(\)`|`[A-Z]\w*`""")
        val found = mutableListOf<Pair<String, List<String>>>()
        var links = emptyList<String>()
        var named = false
        for (match in mark.findAll(boundary)) {
            val (link, function) = match.destructured
            if (function.isNotEmpty()) found += function to links
            if (link.isNotEmpty()) links = if (named) listOf(link) else links + link
            named = link.isEmpty()
        }
        return found
    }

    @Test
    fun `the page claims no stronger evidence than it has`() {
        val claims = Regex("""\b(proven|verified|model-checked|formally)\b""", RegexOption.IGNORE_CASE).findAll(text).map { it.value }.toList()
        assertTrue(claims.isEmpty(), "docs/guarantees.md uses words that claim more than tests show: $claims")
    }
}
