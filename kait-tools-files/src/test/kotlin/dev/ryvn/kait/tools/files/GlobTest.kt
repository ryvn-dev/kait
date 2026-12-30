package dev.ryvn.kait.tools.files

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

/** Which paths a glob of the model fits. */
class GlobTest {
    @TempDir
    lateinit var folder: Path

    private class Row(val glob: String, val fits: List<String>, val others: List<String> = emptyList())

    private fun globOf(text: String): Glob? = try {
        Glob(text, folder)
    } catch (_: RefusedCall) {
        null
    }

    @Test
    fun `two stars before a slash stand for any number of folders, none included, inside braces too`() {
        val table = listOf(
            Row("*.md", listOf("a.md", "x/a.md", "x/y/a.md"), listOf("a.txt", "x/a.txt")),
            Row("**/*.md", listOf("a.md", "x/a.md", "x/y/a.md"), listOf("a.txt")),
            Row("in/**/*.md", listOf("in/a.md", "in/x/a.md", "in/x/y/a.md"), listOf("a.md", "in.md", "x/in/a.md", "in/a.txt")),
            Row("in/**", listOf("in/a.md", "in/x/a.md"), listOf("in", "a.md")),
            Row("a/**/b/**/c", listOf("a/b/c", "a/x/b/c", "a/b/x/c", "a/x/y/b/z/c"), listOf("a/c", "a/x/c")),
            Row("**/**/a", listOf("a", "x/a", "x/y/a")),
            Row("{in/**/*.md,out/**/*.md}", listOf("in/a.md", "in/x/a.md", "out/a.md", "out/x/y/a.md"), listOf("a.md", "x/a.md", "in/a.txt")),
            Row("{in,out}/**/*.{md,txt}", listOf("in/a.md", "out/a.txt", "out/x/a.md"), listOf("in/a.csv", "a.md")),
            Row("{**/a,b}.md", listOf("a.md", "x/a.md", "b.md"), listOf("x/b.md")),
            Row("{a,b/{c,**/d}}.md", listOf("a.md", "b/c.md", "b/d.md", "b/x/y/d.md"), listOf("c.md", "d.md", "b/x/c.md")),
            Row("a/{**,x}/c", listOf("a/c", "a/x/c", "a/y/z/c"), listOf("c")),
            Row("a/{**/,}c", listOf("a/c", "a/x/c"), listOf("c")),
            Row("{,x/}a", listOf("a", "x/a"), listOf("y/a")),
            Row("{*.md,in/*.txt}", listOf("a.md", "in/a.txt"), listOf("x/a.md", "a.txt")),
            Row("x**/b", listOf("x/b", "xy/b", "x/y/b"), listOf("xb", "b")),
            Row("\\**/b", listOf("*/b", "*x/b"), listOf("b", "x/b")),
            Row("\\{a,b}/**/c", listOf("{a,b}/c", "{a,b}/x/c"), listOf("a/c", "b/c")),
            Row("[{]a/**/c", listOf("{a/c", "{a/x/c"), listOf("a/c")),
            Row("{[,]x,y}/**/c", listOf(",x/c", "y/c", "y/z/c"), listOf("x/c")),
            Row("a,b/**/c", listOf("a,b/c", "a,b/x/c"), listOf("a/c")),
        )
        val wrong = table.flatMap { row ->
            val glob = globOf(row.glob)
            row.fits.filter { glob?.fits(folder.resolve(it)) != true }.map { "${row.glob} does not fit $it" } +
                row.others.filter { glob?.fits(folder.resolve(it)) != false }.map { "${row.glob} fits $it" }
        }
        assertEquals(emptyList(), wrong)
    }

    @Test
    fun `braces fit what one of their alternatives fits alone`() {
        val alone = listOf("a/**/b", "**/b", "a/**", "a/*/b", "x**/b", "[ab]/**/x", "a/b")
        val paths = (1..4).flatMap { depth -> pathsOf(depth) }
        for (one in alone) for (other in alone) {
            val fitting = paths.filter { path -> listOf(one, other).any { checkNotNull(globOf(it)).fits(folder.resolve(path)) } }
            for (glob in listOf("{$one,$other}", "{{$one},$other}", "{$one,{$other,$one}}")) {
                val written = globOf(glob)
                assertEquals(fitting, paths.filter { written?.fits(folder.resolve(it)) == true }, glob)
            }
        }
    }

    private fun pathsOf(depth: Int): List<String> =
        if (depth == 1) listOf("a", "b", "x") else pathsOf(depth - 1).flatMap { above -> listOf("a", "b", "x").map { "$above/$it" } }

    @Test
    fun `a list and a search with two stars in braces leave out no file`() = runBlocking {
        val names = listOf("drafts/2026/d.md", "drafts/c.md", "reports/2026/b.md", "reports/a.md")
        for (name in names) folder.text(name, "x")
        val glob = "{reports/**/*.md,drafts/**/*.md}"
        assertEquals("4 entries, all there are." + names.joinToString("") { "\n[\"$it\",\"file\",1]" }, kit(folder).list(glob = glob))
        assertEquals("4 matching lines, all there are." + names.joinToString("") { "\n[\"$it\",1,\"x\"]" }, kit(folder).search("x", glob = glob))
    }

    @Test
    fun `a glob that is not valid, stands for too many or can fit nothing is refused`() = runBlocking {
        val such = "Write one such as \"*.md\" or \"reports/**/*.md\"."
        suspend fun refused(glob: String) = kit(folder).refusal("file_list") { put("glob", glob) }
        for (glob in listOf("{a", "{a/**/b", "a{b,{c}", "{a,b}{")) {
            assertEquals("Nothing was returned: the glob ${quoted(glob)} is not valid: Missing '}'. $such", refused(glob))
        }
        assertContains(refused("[a"), "the glob \"[a\" is not valid: Missing ']. $such")

        assertEquals("0 entries.", kit(folder).list(glob = "{a,b}".repeat(9)))
        for (glob in listOf("{a,b}".repeat(10), "{**/a,b}".repeat(30))) {
            assertEquals("Nothing was returned: the glob ${quoted(glob)} stands for more than 1000 globs, one for each choice in its braces. Give one with fewer braces.", refused(glob))
        }
        for (glob in listOf("", "/a.md", "./a.md", "../a.md", "a//b.md", "reports/", "reports/**/", "{a.md,/b.md}")) {
            assertEquals(
                "Nothing was returned: the glob asks for ${quoted(if ("{" in glob) "/b.md" else glob)}, which fits no path here: a path has no " +
                    "slash at its start or end, and no empty name, \".\" or \"..\" in it. $such",
                refused(glob),
            )
        }
    }
}
