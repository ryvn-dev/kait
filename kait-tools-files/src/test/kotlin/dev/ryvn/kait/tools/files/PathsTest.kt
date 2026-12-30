@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.files

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createDirectory
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** Which file or folder a path of the model names, and which it never does. */
class PathsTest {
    @TempDir
    lateinit var directory: Path

    private val folder: Path by lazy { directory.resolve("work").createDirectory() }
    private val outside: Path by lazy { directory.resolve("outside").createDirectory().also { it.text("secret.txt", "secret\n") } }

    private val tools = listOf("file_list", "file_read", "file_search")

    private suspend fun Kit<*>.refusalOf(tool: String, path: String): String = refusal(tool) {
        put("path", path)
        if (tool == "file_search") put("pattern", "secret")
    }

    @Test
    fun `a path that is no path from the top of the folder is refused before the application is asked for the folder`() = runBlocking {
        var asked = 0
        val kit = Kit(Unit) {
            fileTools {
                asked++
                folder
            }
        }
        val refused = mapOf(
            "../secret.txt" to "\"../secret.txt\" has \"..\" in it. Give the path from the top of the folder without it, such as \"reports/q3.md\".",
            "a/./../../x" to "\"a/./../../x\" has \"..\" in it.",
            "reports/.." to "\"reports/..\" has \"..\" in it.",
            "/etc/passwd" to "\"/etc/passwd\" is an absolute path. Give one from the top of the folder, such as \"reports/q3.md\".",
            "a\u0000b" to "the path has a NUL character. Leave it out.",
            "a\uD83D" to "the path has half a character: a surrogate without its other half. Send the whole character, or leave it out.",
            "a".repeat(4_097) to "the path has 4097 characters, and 4096 is the most. Give a shorter one.",
            List(256) { "a" }.joinToString("/") to "the path has 256 names, and 255 is the most. Give a shorter one.",
        )
        for ((path, why) in refused) for (tool in tools) assertContains(kit.refusalOf(tool, path), "Nothing was returned: $why")
        for (path in listOf("", ".", "./")) {
            assertEquals("Nothing was returned: the path names no file. Give the path of one, such as \"reports/q3.md\".", kit.refusalOf("file_read", path))
        }
        assertEquals(0, asked)
    }

    @Test
    fun `a path is taken from the top of the folder wherever the process runs`() = runBlocking {
        folder.text("reports/q3.md", "third\n")
        val kit = kit(folder)
        for (path in listOf("reports/q3.md", "./reports//q3.md")) assertEquals("1 line, all there is.\n1\tthird", kit.read(path))
        assertEquals("1 entry, all there is.\n[\"reports/q3.md\",\"file\",6]", kit.list("reports"))
        assertEquals("1 matching line, all there is.\n[\"reports/q3.md\",1,\"third\"]", kit.search("ird", "reports/q3.md"))
    }

    @Test
    fun `what is not there is said, and so is a file taken for a folder`() = runBlocking {
        folder.text("q3.md", "x")
        val kit = kit(folder)
        for (tool in tools) for (path in listOf("q4.md", "none/q3.md", "q3.md/x")) {
            assertEquals("Nothing was returned: there is nothing at \"$path\". List the folder to see what there is.", kit.refusalOf(tool, path))
        }
        folder.resolve("reports").createDirectory()
        assertEquals("Nothing was returned: \"reports\" is a folder. List it to see the files in it.", kit.refusalOf("file_read", "reports"))
        assertContains(kit.refusalOf("file_list", "q3.md"), "\"q3.md\" is a file, not a folder.")
    }

    @Test
    fun `a link that leads out of the folder is refused, and so is one that leads nowhere`() = runBlocking {
        folder.link("file", outside.resolve("secret.txt"))
        folder.link("folder", outside)
        folder.link("up", Path.of(".."))
        folder.link("gone", outside.resolve("none"))
        folder.link("loop", folder.resolve("loop"))
        var chain = folder.text("end.txt", "end")
        repeat(45) { chain = folder.link("chain$it", chain) }
        val kit = kit(folder)
        for (tool in tools) for (path in listOf("file", "folder", "folder/secret.txt", "folder/none", "up/outside/secret.txt", "gone", "gone/x", "loop", "chain44")) {
            val link = path.substringBefore('/')
            assertEquals("Nothing was returned: \"$path\" goes through the link \"$link\", which this tool does not follow. Give a path without it.", kit.refusalOf(tool, path))
        }
    }

    @Test
    fun `a link that the path names is followed when it stays in the folder, and one met on the way is not`() = runBlocking {
        folder.text("2024/q3.md", "third")
        folder.text("2023/q3.md", "third too")
        folder.link("latest", folder.resolve("2024"))
        folder.link("2024/before", folder.resolve("2023"))
        val kit = kit(folder)
        assertEquals("1 line, all there is.\n1\tthird", kit.read("latest/q3.md"))
        assertEquals("2 entries, all there are.\n[\"2024/before\",\"link\",null]\n[\"2024/q3.md\",\"file\",5]", kit.list("latest", depth = 9))
        assertEquals("1 matching line. Not searched: 1 link.\n[\"2024/q3.md\",1,\"third\"]", kit.search("third", "latest"))
        assertEquals("1 matching line, all there is.\n[\"2023/q3.md\",1,\"third too\"]", kit.search("third", "latest/before"))
    }

    @Test
    fun `a path through a link that stays in the folder is told for what is wrong with it`() = runBlocking {
        folder.text("2024/q3.md", "third")
        folder.link("latest", folder.resolve("2024"))
        folder.link("2024/out", outside)
        val kit = kit(folder)
        for (tool in tools) {
            for (path in listOf("latest/none.md", "latest/q3.md/x")) {
                assertEquals("Nothing was returned: there is nothing at \"$path\". List the folder to see what there is.", kit.refusalOf(tool, path))
            }
            assertEquals(
                "Nothing was returned: \"latest/out/secret.txt\" goes through the link \"latest/out\", which this tool does not follow. Give a path without it.",
                kit.refusalOf(tool, "latest/out/secret.txt"),
            )
        }
    }

    @Test
    fun `a list shows a link, a search says how many it met, and neither goes through one`() = runBlocking {
        folder.link("a-file", outside.resolve("secret.txt"))
        folder.link("b-folder", outside)
        folder.link("c-loop", folder)
        folder.text("inside/d.txt", "no secret here")
        val kit = kit(folder)
        assertEquals(
            """
            5 entries, all there are.
            ["a-file","link",null]
            ["b-folder","link",null]
            ["c-loop","link",null]
            ["inside","folder",null]
            ["inside/d.txt","file",14]
            """.trimIndent(),
            kit.list(depth = 9),
        )
        val found = "[\"inside/d.txt\",1,\"no secret here\"]"
        assertEquals("1 matching line. Not searched: 3 links.\n$found", kit.search("secret"))
        assertEquals("1 matching line. Not searched: 3 links.\n$found", kit.search("secret", glob = "*.txt"), "a link may lead to a folder with such files")
        assertEquals("1 matching line, all there is.\n$found", kit.search("secret", "inside"))
    }

    @Test
    fun `a list with a glob says which links it did not list`() = runBlocking {
        folder.text("a.md", "x")
        folder.link("docs", outside)
        folder.link("inside/more", outside)
        val kit = kit(folder)
        val found = "[\"a.md\",\"file\",1]"
        assertEquals("1 entry. Not listed: 2 links.\n$found", kit.list(glob = "*.md"))
        assertEquals("1 entry. Not listed: 1 link.\n$found", kit.list(glob = "*.md", depth = 1))
        assertEquals("${notKnown("entries")} Not listed: 2 links.", kit.list(glob = "*.txt"))
        assertEquals("1 entry. Not listed: 1 link.\n[\"docs\",\"link\",null]", kit.list(glob = "docs"))
        assertEquals("1 entry, all there is.\n[\"inside/more\",\"link\",null]", kit.list("inside", glob = "m*"))
    }

    @Test
    fun `a list that finds nothing says that this is not known only when a link may hide something`() = runBlocking {
        folder.text("in/a.md", "x")
        folder.link("in/more", outside)
        val kit = kit(folder)
        assertEquals("0 entries. Not listed: 1 link.", kit.list("in", glob = "*.txt", depth = 1))
        assertEquals("0 entries. Not listed: 1 link.", kit.list(glob = "*.txt", depth = 2), "what is behind the link is on the third level")
        assertEquals("${notKnown("entries")} Not listed: 1 link.", kit.list(glob = "*.txt", depth = 3))
        assertEquals("${notKnown("entries")} Not listed: 1 link.", kit.list("in", glob = "*.txt"))
    }

    @Test
    fun `a search counts a link to a file and a link to a folder, also when it finds nothing`() = runBlocking {
        folder.text("one/a.txt", "x")
        folder.link("one/file", folder.resolve("one/a.txt"))
        folder.text("two/a.txt", "x")
        folder.link("two/folder", folder.resolve("one"))
        val kit = kit(folder)
        for (name in listOf("one", "two")) {
            assertEquals("1 matching line. Not searched: 1 link.\n[\"$name/a.txt\",1,\"x\"]", kit.search("x", name))
            assertEquals("${notKnown("matching lines")} Not searched: 1 link.", kit.search("y", name))
        }
        assertEquals("1 matching line, all there is.\n[\"one/a.txt\",1,\"x\"]", kit.search("x", "one/file"), "a link that the path names is searched")
    }

    @Test
    fun `a folder that is not there is refused with one sentence`() = runBlocking {
        val file = directory.text("file", "x")
        for (root in listOf(directory.resolve("none"), file)) for (tool in tools) {
            assertEquals(
                "Nothing was returned: the folder that these tools work in is not there or cannot be opened. No other path helps: tell the user that " +
                    "the files cannot be reached.",
                kit(root).refusalOf(tool, if (tool == "file_read") "a.txt" else ""),
            )
        }
    }

    @Test
    fun `the folder itself may be a link and may lie below any name`() = runBlocking {
        val project = directory.resolve("build/target/.git/project").createDirectories()
        project.text("node_modules/a.txt", "found")
        val kit = kit(directory.link("project", project))
        assertEquals("2 entries, all there are.\n[\"node_modules\",\"folder\",null]\n[\"node_modules/a.txt\",\"file\",5]", kit.list(depth = 2))
        assertEquals("1 matching line, all there is.\n[\"node_modules/a.txt\",1,\"found\"]", kit.search("found"))
    }

    @Test
    fun `each run context reaches its own folder and no argument names one`() = runBlocking {
        val folders = listOf("ann", "bob").associateWith { user -> directory.resolve(user).createDirectory().also { it.text("own.txt", "of $user") } }
        val kit = Kit("ann") { fileTools(allowWrite = { _, _ -> ToolDecision.Allow }) { folders.getValue(it) } }
        for (user in folders.keys) {
            assertEquals("1 entry, all there is.\n[\"own.txt\",\"file\",6]", kit.call("file_list", user))
            assertEquals("1 line, all there is.\n1\tof $user", kit.call("file_read", user) { put("path", "own.txt") })
            assertEquals("1 matching line, all there is.\n[\"own.txt\",1,\"of $user\"]", kit.call("file_search", user) { put("pattern", "of ") })
        }
        for ((user, folder) in folders) {
            kit.call("file_write", user) {
                put("path", "new.txt")
                put("content", "by $user")
            }
            kit.call("file_edit", user) {
                put("path", "own.txt")
                put("oldText", "of")
                put("newText", "from")
            }
            assertEquals(listOf("by $user", "from $user"), listOf("new.txt", "own.txt").map { folder.resolve(it).readText() })
        }
        val arguments = kit.schemas.flatMap { (it.getValue("properties") as JsonObject).keys }.toSet()
        assertEquals(
            setOf("path", "glob", "depth", "fromEntry", "fromLine", "pattern", "ignoreCase", "fromMatch", "content", "overwrite", "oldText", "newText"),
            arguments,
        )
    }

    @Test
    fun `the application says in its own words why there is no folder`() = runBlocking {
        val kit = Kit(Unit) { fileTools { throw ToolException("file_read", "You have no folder yet.") } }
        assertEquals("You have no folder yet.", kit.refusal("file_read") { put("path", "a.txt") })
    }

    @Test
    fun `the folder can lie in a file system that is not the disk`() = runBlocking {
        FileSystems.newFileSystem(directory.resolve("files.zip"), mapOf("create" to "true")).use { zip ->
            Files.createDirectory(zip.getPath("/work"))
            Files.writeString(zip.getPath("/work/a.txt"), "one\ntwo\n")
            Files.writeString(zip.getPath("/secret.txt"), "secret")
            val kit = kit(zip.getPath("/work"))
            assertEquals("2 lines, all there are.\n1\tone\n2\ttwo", kit.read("a.txt"))
            assertEquals("1 entry, all there is.\n[\"a.txt\",\"file\",8]", kit.list())
            assertEquals("1 matching line, all there is.\n[\"a.txt\",2,\"two\"]", kit.search("t.o"))
            assertFalse("secret" in kit.search("."))
        }
    }
}
