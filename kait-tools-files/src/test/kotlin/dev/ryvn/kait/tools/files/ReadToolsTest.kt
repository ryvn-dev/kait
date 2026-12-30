@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.files

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.ToolsBuilder
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CountDownLatch
import kotlin.io.path.createDirectory
import kotlin.io.path.writeBytes
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class ReadToolsTest {
    @TempDir
    lateinit var folder: Path

    private val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

    private val cut = " Lines that were too long are cut where marked, so not all of the text is here. Do not say that something is not in it: " +
        "search for it with file_search, which shows such a line around its first match."

    @Test
    fun `the model lists a folder, reads a file and searches`() = runBlocking {
        folder.text("reports/q1.md", "# Q1\nSales were 10.\n")
        folder.text("reports/q2.md", "# Q2\nSales were 12.\n")
        folder.text("notes.txt", "")
        val kit = kit(folder)

        assertEquals(listOf("file_list", "file_read", "file_search"), kit.names)
        assertEquals("2 entries, all there are.\n[\"notes.txt\",\"file\",0]\n[\"reports\",\"folder\",null]", kit.list())
        assertEquals("2 lines, all there are.\n1\t# Q1\n2\tSales were 10.", kit.read("reports/q1.md"))
        assertEquals(
            "2 matching lines, all there are.\n[\"reports/q1.md\",2,\"Sales were 10.\"]\n[\"reports/q2.md\",2,\"Sales were 12.\"]",
            kit.search("Sales were \\d+"),
        )
        assertEquals("0 lines.", kit.read("notes.txt"))
        assertEquals("0 matching lines.", kit.search("profit"))
    }

    @Test
    fun `an answer that is full says what comes next and the next call goes on there`() = runBlocking {
        folder.text("long.txt", (1..1_200).joinToString("\n") { "line $it" })
        repeat(5) { folder.text("many/f$it.txt", "x") }
        val kit = Kit(Unit) { fileTools(maxEntries = 2) { folder } }

        assertContains(kit.read("long.txt"), "Lines 1 to 500; more follow. For the next ones call again with the same arguments and fromLine = 501.\n1\tline 1\n")
        assertContains(kit.read("long.txt", fromLine = 1_001), "Lines 1001 to 1200, the last ones.\n1001\tline 1001\n")
        assertEquals("0 lines from line 1201 on: there are 1200.", kit.read("long.txt", fromLine = 1_201))

        assertEquals(
            "Entries 1 to 2; more follow. For the next ones call again with the same arguments and fromEntry = 3.\n[\"many/f0.txt\",\"file\",1]\n[\"many/f1.txt\",\"file\",1]",
            kit.list("many"),
        )
        assertEquals("Entries 5 to 5, the last ones.\n[\"many/f4.txt\",\"file\",1]", kit.call("file_list") { put("path", "many"); put("fromEntry", 5) })
        assertEquals(
            "Matching lines 3 to 4; more follow. For the next ones call again with the same arguments and fromMatch = 5.\n[\"many/f2.txt\",1,\"x\"]\n[\"many/f3.txt\",1,\"x\"]",
            kit.call("file_search") { put("pattern", "x"); put("path", "many"); put("fromMatch", 3) },
        )
        for ((tool, from) in listOf("file_list" to "fromEntry", "file_read" to "fromLine", "file_search" to "fromMatch")) {
            val refusal = kit.refusal(tool) {
                put("path", "long.txt")
                put(from, 0)
                if (tool == "file_search") put("pattern", "x")
            }
            assertEquals("Nothing was returned: $from counts from 1, but was 0.", refusal)
        }
    }

    @Test
    fun `the characters of an answer are limited and a long line is cut and marked`() = runBlocking {
        folder.text("wide.txt", "a".repeat(1_000_000) + "needle" + "b".repeat(1_000_000) + "\nshort")
        folder.text("rows.txt", (1..100).joinToString("\n") { "r".repeat(99) })
        val kit = Kit(Unit) { fileTools(maxCharacters = 1_000, maxLineCharacters = 100) { folder } }

        assertEquals("2 lines.$cut\n1\t${"a".repeat(100)}[cut, 2000006 characters]\n2\tshort", kit.read("wide.txt"))
        val found = kit.search("needle")
        assertContains(found, "[cut]" + "a".repeat(25) + "needle" + "b".repeat(69) + "[cut, 2000006 characters]")
        val rows = kit.read("rows.txt")
        assertContains(rows, "Lines 1 to 9; more follow.")
        assertTrue(rows.length < 1_200, "${rows.length} characters")
        assertEquals("😀[cut, 4 characters]", cutLine("😀😀", 3))
    }

    @Test
    fun `an answer with a cut line does not say all, and names a way to the rest that works`() = runBlocking {
        folder.text("a.md", "short\n" + "a".repeat(150) + "needle" + "b".repeat(144) + "\n" + "c".repeat(100))
        val kit = Kit(Unit) { fileTools(maxLines = 2, maxLineCharacters = 100, namePrefix = "plan_") { folder } }
        suspend fun read(from: Long) = kit.call("plan_read") { put("path", "a.md"); put("fromLine", from) }
        val told = cut.replace("file_search", "plan_search")
        assertEquals(
            "Lines 1 to 2; more follow. For the next ones call again with the same arguments and fromLine = 3.$told\n" +
                "1\tshort\n2\t${"a".repeat(100)}[cut, 300 characters]",
            read(1),
        )
        assertEquals("Lines 3 to 3, the last ones.\n3\t${"c".repeat(100)}", read(3))
        assertEquals(
            "1 matching line.$told\n[\"a.md\",2,\"[cut]${"a".repeat(25)}needle${"b".repeat(69)}[cut, 300 characters]\"]",
            kit.call("plan_search") { put("pattern", "needle") },
        )
        assertEquals("1 matching line, all there is.\n[\"a.md\",1,\"short\"]", kit.call("plan_search") { put("pattern", "short") })
    }

    @Test
    fun `a line that did not fit on the page is not told as cut`() = runBlocking {
        folder.text("a.md", ("a".repeat(400) + "\n").repeat(2) + "b".repeat(600))
        val kit = Kit(Unit) { fileTools(maxCharacters = 1_000, maxLineCharacters = 500) { folder } }
        assertContains(kit.read("a.md"), "Lines 1 to 2; more follow. For the next ones call again with the same arguments and fromLine = 3.\n1\ta")
        assertContains(kit.read("a.md", fromLine = 3), "Lines 3 to 3, the last ones.$cut\n3\tb")
    }

    @Test
    fun `a file that is not UTF-8 text is refused and a search says that it left it out`() = runBlocking {
        folder.resolve("logo.png").writeBytes(png)
        folder.resolve("wide.txt").writeBytes("needle".toByteArray(Charsets.UTF_16))
        folder.resolve("nul.txt").writeBytes("needle".toByteArray(Charsets.UTF_16LE))
        folder.text("large.txt", "needle".repeat(200))
        folder.text("plain.txt", "needle")
        val kit = Kit(Unit) { fileTools(maxReadBytes = 1_000) { folder } }

        assertEquals("Nothing was returned: \"logo.png\" is not UTF-8 text (8 bytes). These tools read text only.", kit.refusal("file_read") { put("path", "logo.png") })
        for (name in listOf("wide.txt", "nul.txt")) assertContains(kit.refusal("file_read") { put("path", name) }, "\"$name\" is not UTF-8 text")
        assertEquals("Nothing was returned: \"large.txt\" has more than 1000 bytes, the most that these tools read.", kit.refusal("file_read") { put("path", "large.txt") })
        assertEquals(
            "1 matching line. Not searched: 3 files not in UTF-8 text, 1 file of more than 1000 bytes.\n[\"plain.txt\",1,\"needle\"]",
            kit.search("needle"),
        )
    }

    @Test
    fun `a character that lies across two pieces of a file is read whole`() = runBlocking {
        val text = "a".repeat(65_535) + "é" + "\nend"
        folder.text("edge.txt", text)
        assertEquals("1 matching line.$cut\n[\"edge.txt\",1,\"[cut]${"a".repeat(1_999)}é[cut, 65536 characters]\"]", kit(folder).search("é"))
    }

    @Test
    fun `lines that end in a carriage return are shown without it and the answer says so`() = runBlocking {
        folder.text("dos.txt", "one\r\ntwo\r\n\r\n")
        assertEquals("3 lines, all there are. Its lines end in \\r\\n.\n1\tone\n2\ttwo\n3\t", kit(folder).read("dos.txt"))
        folder.text("mixed.txt", "one\r\ntwo\n")
        assertEquals("2 lines, all there are. Some of its lines end in \\r\\n.\n1\tone\n2\ttwo", kit(folder).read("mixed.txt"))
    }

    @Test
    fun `a glob fits a name at any depth, or a path from the listed folder on`() = runBlocking {
        for (name in listOf("a.md", "b.md", "docs/a.md", "docs/2024/c.md", "docs/2024/c.txt")) folder.text(name, "x")
        val kit = kit(folder)
        fun paths(answer: String) = answer.lines().drop(1).map { it.substringAfter("[\"").substringBefore('"') }

        assertEquals(listOf("a.md", "b.md", "docs/2024/c.md", "docs/a.md"), paths(kit.list(glob = "*.md")))
        assertEquals(listOf("b.md", "docs", "docs/2024", "docs/2024/c.md", "docs/2024/c.txt"), paths(kit.list(glob = "[!a]*")))
        assertEquals(listOf("a.md", "b.md", "docs/2024/c.md", "docs/a.md"), paths(kit.list(glob = "**/*.md")))
        assertEquals(listOf("docs/2024/c.md", "docs/a.md"), paths(kit.list(glob = "docs/**/*.md")))
        assertEquals(listOf("docs/2024/c.md"), paths(kit.list("docs", glob = "2024/*.md")))
        assertEquals(listOf("docs/2024/c.md"), paths(kit.search("x", glob = "docs/{2024,2025}/*.md")))
        assertEquals(listOf("a.md", "b.md"), paths(kit.list(glob = "*.md", depth = 1)))
        assertContains(kit.refusal("file_list") { put("glob", "{a") }, "Nothing was returned: the glob \"{a\" is not valid: ")
        assertContains(kit.refusal("file_list") { put("glob", "a".repeat(257)) }, "the glob has 257 characters, and 256 is the most.")
        assertContains(kit.refusal("file_list") { put("depth", 0) }, "depth counts from 1, but was 0.")
    }

    @Test
    fun `a search of one file says that its glob was not used`() = runBlocking {
        folder.text("in/a.txt", "x")
        val kit = kit(folder)
        val unused = " The glob was not used: it picks files of a folder, and path names no folder."
        for (glob in listOf("*.md", "*.txt", "{")) {
            assertEquals("1 matching line, all there is.$unused\n[\"in/a.txt\",1,\"x\"]", kit.search("x", "in/a.txt", glob))
            assertEquals("0 matching lines.$unused", kit.search("y", "in/a.txt", glob))
        }
        assertEquals("1 matching line, all there is.\n[\"in/a.txt\",1,\"x\"]", kit.search("x", "in/a.txt"))
        assertEquals("0 matching lines.", kit.search("x", "in", "*.md"))
    }

    @Test
    fun `a search can ignore case and refuses a pattern that it cannot use`() = runBlocking {
        folder.text("a.txt", "Übung")
        val kit = kit(folder)
        assertEquals("0 matching lines.", kit.search("übung"))
        assertContains(kit.call("file_search") { put("pattern", "übung"); put("ignoreCase", true) }, "Übung")
        assertContains(kit.refusal("file_search") { put("pattern", "(") }, "Nothing was returned: the pattern is not a valid regular expression: ")
        assertContains(kit.refusal("file_search") { put("pattern", "") }, "the pattern is empty.")
        assertContains(kit.refusal("file_search") { put("pattern", "a".repeat(257)) }, "the pattern has 257 characters, and 256 is the most.")
        folder.text("deep.txt", "ab".repeat(200_000))
        assertContains(kit.refusal("file_search") { put("pattern", "(a|b)*c") }, "the pattern is too deep for a long line of \"deep.txt\".")
    }

    @Test
    fun `one folder that cannot be read does not end a list or a search`() = runBlocking {
        folder.text("a/1.txt", "needle")
        val closed = folder.text("b/2.txt", "needle").parent
        folder.text("c/3.txt", "needle")
        val closedFile = folder.text("c/4.txt", "needle")
        Files.setPosixFilePermissions(closed, PosixFilePermissions.fromString("---------"))
        Files.setPosixFilePermissions(closedFile, PosixFilePermissions.fromString("---------"))
        try {
            assumeFalse(Files.isReadable(closed), "this user reads every folder")
            val kit = kit(folder)
            assertEquals(
                "6 entries. 1 folder could not be read.\n[\"a\",\"folder\",null]\n[\"a/1.txt\",\"file\",6]\n[\"b\",\"folder\",null]\n" +
                    "[\"c\",\"folder\",null]\n[\"c/3.txt\",\"file\",6]\n[\"c/4.txt\",\"file\",6]",
                kit.list(depth = 2),
            )
            assertEquals(
                "2 matching lines. Not searched: 1 file that could not be read. 1 folder could not be read.\n" +
                    "[\"a/1.txt\",1,\"needle\"]\n[\"c/3.txt\",1,\"needle\"]",
                kit.search("needle"),
            )
            assertEquals(
                "Nothing was returned: the file system does not let these tools read \"c/4.txt\". No other call changes that: tell the user that " +
                    "it cannot be read.",
                kit.refusal("file_read") { put("path", "c/4.txt") },
            )
        } finally {
            Files.setPosixFilePermissions(closed, PosixFilePermissions.fromString("rwx------"))
        }
    }

    @Test
    fun `a search and a list with a glob say how many entries do not show what they are`() = runBlocking {
        folder.text("a.txt", "needle")
        val closed = folder.text("closed/1.txt", "needle").parent
        folder.text("closed/2.txt", "needle")
        // The names in it can be read, and nothing else about them.
        Files.setPosixFilePermissions(closed, PosixFilePermissions.fromString("r--------"))
        try {
            assumeFalse(runCatching { attributesOf(closed.resolve("1.txt")) }.isSuccess, "this user reads every entry")
            val kit = kit(folder)
            assertContains(kit.list(depth = 2), "[\"closed/1.txt\",\"unreadable\",null]")
            assertEquals("1 matching line. Not searched: 2 entries that could not be read.\n[\"a.txt\",1,\"needle\"]", kit.search("needle"))
            assertEquals("${notKnown("matching lines")} Not searched: 2 entries that could not be read.", kit.search("needle", glob = "*.md"))
            assertEquals("${notKnown("entries")} Not listed: 2 entries that could not be read.", kit.list(glob = "*.md"))
        } finally {
            Files.setPosixFilePermissions(closed, PosixFilePermissions.fromString("rwx------"))
        }
    }

    @Test
    fun `a walk that met as many entries as it takes says so`() {
        repeat(3) { folder.text("a/$it.txt", "x") }
        fun walked(most: Int): Pair<Int, String> {
            var visited = 0
            val walk = Walk(most) {}
            walk.through(folder, Int.MAX_VALUE) { ++visited > 0 }
            return visited to walk.leftOut()
        }
        assertEquals(4 to "", walked(4))
        assertEquals(3 to " Only 3 entries were looked at, so some are left out: name a smaller part of the folder with path.", walked(3))
    }

    @Test
    fun `a pattern that goes on without end is stopped at the timeout and keeps no thread`() = runBlocking {
        folder.text("a.txt", "a".repeat(60) + "b")
        val kit = Kit(Unit) { fileTools(timeout = 50.milliseconds) { folder } }
        repeat(20) {
            assertEquals(
                "Nothing was returned: the call was stopped after 50ms. Ask for less: one file or a smaller folder, or a simpler pattern.",
                kit.refusal("file_search") { put("pattern", "(a+)+\\1c") },
            )
        }
        assertContains(kit(folder).read("a.txt"), "1 line, all there is.")
    }

    @Test
    fun `a pattern that never asks for a character ends at the timeout too`() = runBlocking {
        folder.text("a.txt", "a")
        val kit = Kit(Unit) { fileTools(timeout = 100.milliseconds) { folder } }
        assertContains(kit.refusal("file_search") { put("pattern", "(?:(?:){2000}){2000000}x") }, "the call was stopped after 100ms.")
    }

    @Test
    fun `a disk that does not answer ends no read tool later than the timeout`() = runBlocking {
        folder.text("a.txt", "x")
        val advice = mapOf(
            "file_list" to "Ask for less: a smaller folder, or fewer levels with depth.",
            "file_read" to "Try once more; if it is stopped again, tell the user that the file cannot be read in this time.",
            "file_search" to "Ask for less: one file or a smaller folder, or a simpler pattern.",
        )
        for ((tool, operation) in listOf("file_list" to "list", "file_read" to "open", "file_search" to "open")) {
            val answers = CountDownLatch(1)
            val disk = Disk { asked, _ -> if (asked == operation) answers.await() }
            val kit = Kit(Unit) { fileTools(timeout = 100.milliseconds) { disk.on(folder) } }
            try {
                val refusal = withTimeout(30.seconds) {
                    kit.refusal(tool) {
                        if (tool != "file_list") put("path", "a.txt")
                        if (tool == "file_search") put("pattern", "x")
                    }
                }
                assertEquals("Nothing was returned: the call was stopped after 100ms. ${advice[tool]}", refusal)
                assertEquals(1, answers.count, "the disk had not answered")
            } finally {
                answers.countDown()
            }
        }
    }

    @Test
    fun `the virtual time of a test does not stop a call`() = runTest(timeout = 1.minutes) {
        folder.text("a.txt", "x")
        assertEquals("1 line, all there is.\n1\tx", Kit(Unit) { fileTools(timeout = 24.hours) { folder } }.read("a.txt"))
    }

    @Test
    fun `a cancelled run does not wait for the disk`() = runBlocking {
        folder.text("a.txt", "x")
        val reached = CompletableDeferred<Unit>()
        val answers = CountDownLatch(1)
        val disk = Disk { asked, _ ->
            if (asked == "open") {
                reached.complete(Unit)
                answers.await()
            }
        }
        val call = launch { Kit(Unit) { fileTools(timeout = 24.hours) { disk.on(folder) } }.read("a.txt") }
        reached.await()
        call.cancelAndJoin()
        assertEquals(1, answers.count)
        answers.countDown()
    }

    @Test
    fun `a refused call is a result the model reads and the run goes on`() = runBlocking {
        folder.text("q3.md", "third")
        val model = FakeModel.byRound(
            FakeStep.toolCall("file_read", """{"path":"../q3.md"}"""),
            FakeStep.toolCall("file_read", """{"path":"q3.md"}"""),
            FakeStep.reply("It says third."),
        )
        val agent = createAgent {
            this.model = model
            tools { fileTools { folder } }
        }
        assertEquals("It says third.", agent.invoke("What does q3 say?").text)
        val read = model.requests.last().messages.filterIsInstance<dev.ryvn.kait.Message.ToolOutput>().map { it.text }
        assertContains(read.first(), "Error: KAIT-E104: Nothing was returned: \"../q3.md\" has \"..\" in it.")
        assertEquals("1 line, all there is.\n1\tthird", read.last())
    }

    @Test
    fun `a limit out of its range is refused when the tools are registered`() {
        fun refused(problem: String, register: ToolsBuilder<Unit>.() -> Unit) {
            val builder = ToolsBuilder<Unit>()
            val refusal = assertFailsWith<KaitConfigurationException> { builder.register() }
            assertEquals("KAIT-E216", refusal.code)
            assertContains(refusal.message.orEmpty(), "fileTools: $problem. No file tool was registered.")
            assertTrue(builder.build().isEmpty())
        }
        refused("maxLines must be 1 to 10,000, but was 0") { fileTools(maxLines = 0) { folder } }
        refused("maxCharacters must be 1,000 to 1,000,000, but was 999") { fileTools(maxCharacters = 999) { folder } }
        refused("maxLineCharacters must be 100 to 1,000,000, but was 99") { fileTools(maxLineCharacters = 99) { folder } }
        refused("maxEntries must be 1 to 10,000, but was 10001") { fileTools(maxEntries = 10_001) { folder } }
        refused("maxReadBytes must be 1 to 1,000,000,000, but was 0") { fileTools(maxReadBytes = 0) { folder } }
        refused("timeout must be 1 millisecond to 24 hours, but was 0s") { fileTools(timeout = Duration.ZERO) { folder } }
        refused("timeout must be 1 millisecond to 24 hours, but was 1d 0h 0m 1s") { fileTools(timeout = 24.hours + 1.seconds) { folder } }
    }

    @Test
    fun `a pipe is listed and never opened`() = runBlocking {
        val made = runCatching { ProcessBuilder("mkfifo", folder.resolve("pipe").toString()).start().waitFor() }.getOrNull() == 0
        org.junit.jupiter.api.Assumptions.assumeTrue(made, "mkfifo makes no pipe here")
        folder.resolve("sub").createDirectory()
        val kit = kit(folder)
        assertContains(kit.list(), "[\"pipe\",\"other\",null]")
        assertEquals("${notKnown("matching lines")} Not searched: 1 entry that is no regular file.", kit.search("x"))
        assertEquals("0 matching lines.", kit.search("x", glob = "*.md"))
        assertContains(kit.refusal("file_read") { put("path", "pipe") }, "\"pipe\" is no regular file.")
        assertFalse("pipe" in kit.search("."))
        assertEquals("${notKnown("matching lines")} Not searched: 1 entry that is no regular file.", kit.search("x", "pipe"), "a pipe that the path names")
        assertEquals("Nothing was returned: \"pipe\" is neither a folder nor a regular file. Give another path.", kit.refusal("file_list") { put("path", "pipe") })
    }
}
