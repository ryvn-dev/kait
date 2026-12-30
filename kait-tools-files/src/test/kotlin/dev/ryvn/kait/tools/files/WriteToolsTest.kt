@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.files

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolsBuilder
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CountDownLatch
import kotlin.io.path.createDirectory
import kotlin.io.path.exists
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/** What the write tools do to a folder, and what they leave as it is. */
class WriteToolsTest {
    @TempDir
    lateinit var directory: Path

    private val folder: Path by lazy { directory.resolve("work").createDirectory() }

    private fun writer(
        root: Path = folder,
        maxReadBytes: Long = 16_777_216,
        maxWriteBytes: Long = 1_000_000,
        timeout: Duration = 1.minutes,
        allowWrite: suspend (FileChange, Unit) -> ToolDecision = { _, _ -> ToolDecision.Allow },
    ) = Kit(Unit) { fileTools(maxReadBytes = maxReadBytes, maxWriteBytes = maxWriteBytes, timeout = timeout, allowWrite = allowWrite) { root } }

    private fun drafts(): List<Path> = Files.walk(folder).use { paths -> paths.filter { it.name.startsWith(".kait-") }.toList() }

    @Test
    fun `a new file is written with the folders it is in and nothing else is left behind`() = runBlocking {
        val kit = writer()
        assertEquals("Wrote \"reports/2024/q3.md\", a new file of 6 bytes.", kit.write("reports/2024/q3.md", "third\n"))
        assertEquals(
            mapOf("" to "folder", "reports" to "folder", "reports/2024" to "folder", "reports/2024/q3.md" to "74686972640a"),
            folder.snapshot(),
        )
        assertEquals("Wrote \"empty.txt\", a new file of 0 bytes.", kit.write("empty.txt", ""))
        assertEquals("", folder.resolve("empty.txt").readText())
    }

    @Test
    fun `a file that is there is replaced only when the call says so`() = runBlocking {
        folder.text("q3.md", "old")
        val kit = writer()
        val before = folder.snapshot()
        assertEquals(
            "Nothing was written: there is a file \"q3.md\" already, with another text. Change a part of it with file_edit, or call again with " +
                "overwrite = true to replace all of it.",
            kit.writeRefusal("q3.md", "new"),
        )
        assertEquals(before, folder.snapshot())
        assertEquals("Replaced the text of \"q3.md\", which has 3 bytes now.", kit.write("q3.md", "new", overwrite = true))
        assertEquals("new", folder.resolve("q3.md").readText())
    }

    @Test
    fun `a write that the file shows already writes nothing`() = runBlocking {
        val moves = mutableListOf<Path>()
        val kit = writer(Disk { operation, path -> if (operation == "move") moves.add(path) }.on(folder))
        kit.write("q3.md", "third")
        assertEquals(1, moves.size)
        for (overwrite in listOf(false, true)) {
            assertEquals("\"q3.md\" has exactly this text already, so nothing was written now.", kit.write("q3.md", "third", overwrite))
        }
        assertEquals(1, moves.size)
    }

    @Test
    fun `an edit replaces one place and leaves every other byte as it is`() = runBlocking {
        val kit = writer()
        folder.text("a.txt", "\uFEFFone\r\ntwo é\r\nthree")
        assertEquals("Edited \"a.txt\" at line 2.", kit.edit("a.txt", "two é", "2"))
        assertEquals("\uFEFFone\r\n2\r\nthree", folder.resolve("a.txt").readText())
        assertEquals("Edited \"a.txt\" at line 3.", kit.edit("a.txt", "three", "3\n"))
        assertEquals("Edited \"a.txt\" at line 1.", kit.edit("a.txt", "one\r\n", ""))
        assertEquals("\uFEFF2\r\n3\n", folder.resolve("a.txt").readText())
    }

    @Test
    fun `an edit that names no place or more than one is refused`() = runBlocking {
        folder.text("a.txt", "one\r\ntwo\r\none\r\naaa")
        folder.resolve("b.bin").writeBytes(byteArrayOf(1, -1))
        folder.text("mixed.txt", "one\r\ntwo\n")
        val before = folder.snapshot()
        val kit = writer()
        suspend fun refused(old: String, new: String, why: String, path: String = "a.txt") =
            assertEquals("Nothing was written: $why", kit.editRefusal(path, old, new))
        refused("four", "4", "oldText is not in \"a.txt\". Read the file with file_read and copy the text exactly, without the line numbers.")
        refused("one\ntwo", "1", "oldText is not in \"a.txt\". Its lines end in \\r\\n, so write them so in oldText and newText. Read the file with file_read and copy the text exactly, without the line numbers.")
        refused(
            "one\ntwo",
            "1",
            "oldText is not in \"mixed.txt\". Some of its lines end in \\r\\n, so write those so in oldText and newText, and the others with \\n. " +
                "Read the file with file_read and copy the text exactly, without the line numbers.",
            path = "mixed.txt",
        )
        refused("one", "1", "oldText is in \"a.txt\" at 2 places. Take in more of the lines around the one you mean.")
        refused("aa", "b", "oldText is in \"a.txt\" at 2 places. Take in more of the lines around the one you mean.")
        assertEquals(
            "Error: tool call denied: Nothing was written: oldText is empty. Give the text to replace, and put it into newText too when it is to stay.",
            kit.answers("file_edit", """{"path":"a.txt","oldText":"","newText":"b"}"""),
        )
        assertEquals(
            "Error: tool call denied: Nothing was written: oldText and newText are the same, so there is nothing to change.",
            kit.answers("file_edit", """{"path":"a.txt","oldText":"two","newText":"two"}"""),
        )
        refused("x", "y", "there is no file \"c.txt\" to edit. List the folder to see what there is.", path = "c.txt")
        refused("x", "y", "\"b.bin\" is not UTF-8 text (2 bytes). These tools edit text only.", path = "b.bin")
        for (arguments in listOf("""{"path":"a.txt","oldText":"two"}""", """{"path":"a.txt","oldText":"two","newText":null}""")) {
            assertContains(kit.answers("file_edit", arguments), "Error: ")
        }
        assertEquals(before, folder.snapshot())
    }

    @Test
    fun `the advice on mixed line ends is right for both kinds of line`() = runBlocking {
        folder.text("mixed.txt", "one\r\ntwo\nthree\r\nfour\n")
        val kit = writer()
        val advice = "Some of its lines end in \\r\\n, so write those so in oldText and newText, and the others with \\n."
        assertContains(kit.editRefusal("mixed.txt", "one\ntwo\nthree", "1"), "Nothing was written: oldText is not in \"mixed.txt\". $advice Read")
        assertTrue(kit.edit("mixed.txt", "one\ntwo", "").endsWith(" $advice"))
        assertEquals("Edited \"mixed.txt\" at line 1.", kit.edit("mixed.txt", "one\r\ntwo\nthree", "1\r\n2\n3"))
        assertEquals("1\r\n2\n3\r\nfour\n", folder.resolve("mixed.txt").readText())
    }

    @Test
    fun `an edit asked again finds itself in the file and writes nothing`() = runBlocking {
        val kit = writer()
        folder.text("list.txt", "apples\npears\n")
        assertEquals("Edited \"list.txt\" at line 1.", kit.edit("list.txt", "apples\n", "apples\nplums\n"))
        val once = folder.snapshot()
        assertEquals(
            "\"list.txt\" has newText already and no oldText outside it, so nothing was written now. $DONE_OR_MISTAKEN",
            kit.edit("list.txt", "apples\n", "apples\nplums\n"),
        )
        assertEquals("Edited \"list.txt\" at line 3.", kit.edit("list.txt", "pears\n", ""))
        assertEquals("\"list.txt\" does not have oldText, so nothing was written now. $DONE_OR_MISTAKEN", kit.edit("list.txt", "pears\n", ""))
        assertEquals("apples\nplums\n", folder.resolve("list.txt").readText())
        assertTrue(once != folder.snapshot())
    }

    @Test
    fun `an edit with a mistaken old text is not told as made`() = runBlocking {
        folder.text("count.md", "Stock: 7\r\nShelf: 2\r\n")
        val before = folder.snapshot()
        assertEquals(
            "\"count.md\" has newText already and no oldText outside it, so nothing was written now. $DONE_OR_MISTAKEN",
            writer().edit("count.md", "Stock: 9", "2"),
        )
        val ends = " Its lines end in \\r\\n, so write them so in oldText and newText."
        assertEquals("\"count.md\" does not have oldText, so nothing was written now. $DONE_OR_MISTAKEN$ends", writer().edit("count.md", "7\nShelf: 2", ""))
        assertEquals("\"count.md\" does not have oldText, so nothing was written now. $DONE_OR_MISTAKEN", writer().edit("count.md", "9\r\nShelf: 2", ""))
        assertEquals(before, folder.snapshot())
    }

    @Test
    fun `an edit whose repeat could not be told is refused`() = runBlocking {
        folder.text("a.txt", "aab")
        assertEquals(
            "Nothing was written: oldText would be in \"a.txt\" again after this edit. Take in more of the lines around it, in oldText and in newText.",
            writer().editRefusal("a.txt", "ab", "b"),
        )
        assertEquals("aab", folder.resolve("a.txt").readText())
    }

    @Test
    fun `an old text is counted up to 1000 places, and told as more only when there are more`() = runBlocking {
        for ((times, places) in listOf(999 to "999 places", 1_000 to "1000 places", 1_001 to "more than 1000 places")) {
            for (file in listOf("open;\n".repeat(times), "open;\n".repeat(times) + "shut;\n".repeat(1_200))) {
                folder.text("a.txt", file)
                assertEquals(
                    "Nothing was written: oldText is in \"a.txt\" at $places. Take in more of the lines around the one you mean.",
                    writer().editRefusal("a.txt", "open", "shut"),
                )
            }
        }
    }

    @Test
    fun `an old text that is there once is replaced however often the new one stands in the file`() = runBlocking {
        val key = writer().declaredKey("file_edit", """{"path":"a.txt","oldText":"opne","newText":"open"}""")
        for (times in listOf(998, 999, 1_000, 1_001, 1_200)) {
            folder.text("a.txt", "open;\n".repeat(times) + "opne;\n")
            assertFalse(fileWriteLanded(folder, key))
            assertEquals("Edited \"a.txt\" at line ${times + 1}.", writer().edit("a.txt", "opne", "open"), "$times")
            assertEquals("open;\n".repeat(times + 1), folder.resolve("a.txt").readText())
            assertTrue(fileWriteLanded(folder, key), "$times")
            assertContains(writer().edit("a.txt", "opne", "open"), "so nothing was written now.")
        }
    }

    @Test
    fun `every edit of small files is found done when it is asked again, unless its old text is left elsewhere`() {
        val texts = (0..4).flatMap { length -> strings("ab", length) }
        var done = 0
        for (file in (0..6).flatMap { strings("ab", it) }) for (old in texts.filter { it.isNotEmpty() }) for (new in texts) {
            if (old == new) continue
            fun String.edited() = editIn(toByteArray(), Print.of(old.toByteArray()), Print.of(new.toByteArray()))
            val at = file.edited() as? Edit.At ?: continue
            assertEquals(1, file.windowed(old.length).count { it == old }, "\"$old\" is once in \"$file\"")
            assertEquals(file.indexOf(old), at.start)

            val after = file.replaceRange(at.start, at.start + old.length, new)
            val covered = after.indices.filter { after.startsWith(new, it) }.map { it..it + new.length - old.length }
            val leftElsewhere = after.indices.any { place -> after.startsWith(old, place) && covered.none { place in it } }
            assertEquals(!leftElsewhere, after.edited() == Edit.Done, "\"$old\" to \"$new\" in \"$file\"")
            if (!leftElsewhere) done++
        }
        assertTrue(done > 1_000, "$done edits")
    }

    private fun strings(letters: String, length: Int): List<String> =
        if (length == 0) listOf("") else strings(letters, length - 1).flatMap { start -> letters.map { start + it } }

    @Test
    fun `without a check there are no write tools`() = runBlocking {
        val kit = kit(folder)
        assertEquals(listOf("file_list", "file_read", "file_search"), kit.names)
        assertEquals(listOf("file_list", "file_read", "file_search", "file_write", "file_edit"), writer().names)
        assertContains(kit.answers("file_write", """{"path":"a.txt","content":"x"}"""), "Error: ")
        assertEquals(mapOf("" to "folder"), folder.snapshot())
    }

    @Test
    fun `the check sees the change that is made and nothing is written without its yes`() = runBlocking {
        folder.text("a.txt", "one two")
        val before = folder.snapshot()
        val asked = mutableListOf<FileChange>()
        val denied = writer { change, _ ->
            asked += change
            ToolDecision.Deny("ask ann first")
        }
        for (arguments in listOf("""{"path":"./new//b.txt","content":"é"}""", """{"path":"a.txt","content":"x","overwrite":true}""")) {
            assertEquals("Error: tool call denied: ask ann first", denied.answers("file_write", arguments))
        }
        assertEquals("Error: tool call denied: ask ann first", denied.answers("file_edit", """{"path":"a.txt","oldText":"one","newText":"1"}"""))
        assertEquals(
            listOf(
                FileChange("new/b.txt", FileChange.Kind.Create, 2, null, "é"),
                FileChange("a.txt", FileChange.Kind.Replace, 1, null, "x"),
                FileChange("a.txt", FileChange.Kind.Edit, 1, "one", "1"),
            ),
            asked,
        )
        assertEquals("FileChange(path=new/b.txt, kind=Create, bytes=2)", asked.first().toString())
        val broken = writer { _, _ -> throw IllegalStateException("the rules are not there") }
        assertContains(broken.answers("file_write", """{"path":"b.txt","content":"x"}"""), "Error: ")
        assertEquals(before, folder.snapshot())
    }

    @Test
    fun `arguments that are refused reach neither the check nor the folder`() = runBlocking {
        var asked = 0
        val kit = Kit(Unit) {
            fileTools(
                maxWriteBytes = 10,
                allowWrite = { _, _ ->
                    asked++
                    ToolDecision.Allow
                },
            ) {
                asked++
                folder
            }
        }
        val refused = mapOf(
            """{"path":"../b.txt","content":"x"}""" to "\"../b.txt\" has \"..\" in it.",
            """{"path":"/b.txt","content":"x"}""" to "\"/b.txt\" is an absolute path.",
            """{"path":".","content":"x"}""" to "the path names no file.",
            """{"path":"b.txt","content":"${"é".repeat(6)}"}""" to "content has 12 bytes, and 10 is the most in one call. Change the file in smaller parts.",
            """{"path":"b.txt","content":"a\u0000"}""" to "content has a NUL character, which no text file has.",
            """{"path":"b.txt","content":"a\ud83d"}""" to "content has half a character: a surrogate without its other half.",
        )
        for ((arguments, why) in refused) assertContains(kit.answers("file_write", arguments), "Error: tool call denied: Nothing was written: $why")
        assertContains(kit.answers("file_edit", """{"path":"../b.txt","oldText":"x","newText":"y"}"""), "Nothing was written: \"../b.txt\" has \"..\" in it.")
        assertContains(kit.answers("file_edit", """{"path":"b.txt","oldText":"x","newText":"${"y".repeat(11)}"}"""), "Nothing was written: newText has 11 bytes")
        assertEquals(0, asked)
    }

    @Test
    fun `no write goes through a link or to what is no file`() = runBlocking {
        val outside = directory.resolve("outside").createDirectory()
        outside.text("secret.txt", "secret")
        folder.text("inside/a.txt", "a")
        folder.link("file", outside.resolve("secret.txt"))
        folder.link("folder", outside)
        folder.link("gone", outside.resolve("none"))
        folder.link("stays", folder.resolve("inside"))
        folder.link("inside/link", outside)
        val before = directory.snapshot()
        val kit = writer()
        for (path in listOf("file", "folder", "folder/secret.txt", "folder/new.txt", "folder/new/new.txt", "gone", "gone/new.txt", "stays/a.txt", "stays/new.txt", "inside/link/a.txt")) {
            val link = if (path.startsWith("inside")) "inside/link" else path.substringBefore('/')
            val why = "Nothing was written: \"$path\" goes through the link \"$link\", which this tool does not follow. Give a path without it."
            assertEquals(why, kit.writeRefusal(path, "x", overwrite = true))
            assertEquals(why, kit.editRefusal(path, "a", "b"))
        }
        assertEquals("Nothing was written: \"inside\" is a folder. Give the path of a file.", kit.writeRefusal("inside", "x"))
        assertEquals("Nothing was written: \"inside/a.txt\" is a file, so there can be nothing in it. Give another path.", kit.writeRefusal("inside/a.txt/b", "x"))
        assertEquals(before, directory.snapshot())
    }

    @Test
    fun `a file is written only under the name it has`() = runBlocking {
        folder.text("Notes.md", "old")
        assumeTrue(folder.resolve("NOTES.MD").exists(), "this file system tells upper from lower case")
        val seen = mutableListOf<String>()
        val kit = writer { change, _ ->
            seen += change.path
            ToolDecision.Allow
        }
        assertEquals(
            "Nothing was written: the file system has \"notes.md\" under the name \"Notes.md\". Use that one.",
            kit.writeRefusal("notes.md", "new", overwrite = true),
        )
        assertEquals("old", folder.resolve("Notes.md").readText())
    }

    @Test
    fun `a process that stops before the move leaves the old text and the next write clears up after it`() = runBlocking {
        class Killed : VirtualMachineError("killed")
        folder.text("a.txt", "old")
        val stopping = Disk { operation, _ -> if (operation == "move") throw Killed() }
        assertFailsWith<Killed> { writer(stopping.on(folder)).write("a.txt", "new", overwrite = true) }
        assertEquals("old", folder.resolve("a.txt").readText())
        val left = drafts().single()

        writer().write("a.txt", "newer", overwrite = true)
        assertEquals(listOf(left), drafts(), "it may be of a process that still runs")
        Files.setLastModifiedTime(left, FileTime.fromMillis(System.currentTimeMillis() - 2.hours.inWholeMilliseconds))
        writer().write("b.txt", "other")
        assertEquals(listOf(left), drafts(), "it is not of this file")
        writer().write("a.txt", "newest", overwrite = true)
        assertEquals(emptyList(), drafts())
        assertEquals("newest", folder.resolve("a.txt").readText())
    }

    @Test
    fun `a file system without a move in one step is refused and nothing is written`() = runBlocking {
        folder.text("a.txt", "old")
        val before = folder.snapshot()
        val disk = Disk { operation, path -> if (operation == "move") throw AtomicMoveNotSupportedException("$path", "$path", "not here") }
        for (path in listOf("a.txt", "new/b.txt")) {
            assertEquals(
                "Nothing was written: the file system cannot replace a file in one step, and these tools write in no other way. Tell the user.",
                writer(disk.on(folder)).writeRefusal(path, "new", overwrite = true),
            )
        }
        assertEquals(before, folder.snapshot())
    }

    @Test
    fun `a disk that fails before the move wrote nothing`() = runBlocking {
        folder.text("a.txt", "old")
        val before = folder.snapshot()
        val disk = Disk { operation, path -> if (operation == "open" && path.name.startsWith(".kait-")) throw IOException("No space left on device: $path") }
        for (path in listOf("a.txt", "new/deep/b.txt")) {
            assertEquals(
                "Nothing was written: the file system failed. Try once more; if it fails again, tell the user that it does.",
                writer(disk.on(folder)).writeRefusal(path, "new", overwrite = true),
            )
        }
        assertEquals(before, folder.snapshot())
    }

    @Test
    fun `a move that fails leaves the outcome unknown`() = runBlocking {
        val disk = Disk { operation, _ -> if (operation == "move") throw IOException("The server did not answer.") }
        val kit = writer(disk.on(folder))
        assertFailsWith<MoveFailed> { kit.write("a.txt", "x") }
        val agent = agentWith(kit.register, FakeStep.toolCall("file_write", """{"path":"a.txt","content":"x"}"""), FakeStep.reply("Done."))
        val call = agent.invoke("Write it").toolCalls.single()
        assertEquals(ToolCallOutcome.Unknown, call.outcome)
        assertContains(call.content?.text.orEmpty(), "It is not known whether this was done")
        assertFalse(fileWriteLanded(disk.on(folder), assertNotNull(call.idempotencyKey)))
    }

    @Test
    fun `a file that changes between the look at it and the move is left as it is`() = runBlocking {
        for ((path, there) in listOf("a.txt" to "one", "new.txt" to null)) {
            if (there != null) folder.text(path, there)
            val disk = Disk { operation, opened -> if (operation == "open" && opened.name.startsWith(".kait-")) folder.text(path, "someone else") }
            assertEquals(
                "Nothing was written: something else changed \"$path\" during this call. Read it again, then decide.",
                writer(disk.on(folder)).writeRefusal(path, "mine", overwrite = true),
            )
            assertEquals("someone else", folder.resolve(path).readText())
        }
        assertEquals(emptyList(), drafts())
    }

    @Test
    fun `calls at the same time do not lose each other's changes`() = runBlocking {
        val names = (1..20).map { "name$it" }
        folder.text("list.txt", names.joinToString("") { "$it;\n" })
        withContext(Dispatchers.Default) {
            names.map { name -> async { writer().edit("list.txt", "$name;", "$name; done") } }.awaitAll()
        }
        assertEquals(names.joinToString("") { "$it; done\n" }, folder.resolve("list.txt").readText())
    }

    @Test
    fun `two edits in one answer of the model are both made`() = runBlocking {
        folder.text("a.txt", "one\ntwo\n")
        val agent = agentWith(
            writer().register,
            FakeStep.toolCalls(
                FakeStep.toolCall("file_edit", """{"path":"a.txt","oldText":"one","newText":"1"}"""),
                FakeStep.toolCall("file_edit", """{"path":"a.txt","oldText":"two","newText":"2"}"""),
            ),
            FakeStep.reply("Done."),
        )
        agent.invoke("Use digits")
        assertEquals("1\n2\n", folder.resolve("a.txt").readText())
    }

    @Test
    fun `a write waits no longer than the timeout for another one`() = runBlocking {
        val reached = CountDownLatch(1)
        val answers = CountDownLatch(1)
        val disk = Disk { operation, _ ->
            if (operation == "move") {
                reached.countDown()
                answers.await()
            }
        }
        val first = launch(Dispatchers.IO) { writer(disk.on(folder)).write("a.txt", "first") }
        withContext(Dispatchers.IO) { reached.await() }
        try {
            // On some file systems the second name is the same file, so its write waits on every one.
            for (name in listOf("a.txt", "A.txt")) {
                assertEquals(
                    "Nothing was written: the write to \"$name\" waited 100ms for another one, which was still going on. Try again later.",
                    writer(timeout = 100.milliseconds).writeRefusal(name, "second"),
                )
            }
        } finally {
            answers.countDown()
        }
        first.join()
        assertEquals("first", folder.resolve("a.txt").readText())
    }

    @Test
    fun `a write that a disk holds up keeps no write to another file waiting`() = runBlocking {
        val others = (1..500).map { "other/$it.md" }
        for (name in others) folder.text(name, "x")
        val reached = CountDownLatch(1)
        val answers = CountDownLatch(1)
        val disk = Disk { operation, _ ->
            if (operation == "move") {
                reached.countDown()
                answers.await()
            }
        }
        val first = launch(Dispatchers.IO) { writer(disk.on(folder)).write("stock/count.md", "first") }
        withContext(Dispatchers.IO) { reached.await() }
        try {
            val kit = writer(timeout = 100.milliseconds)
            val said = others.map { name -> runCatching { kit.write(name, "x") }.getOrElse { it.message.orEmpty() } }
            assertEquals(emptyList(), said.filterNot { it.endsWith(" has exactly this text already, so nothing was written now.") })
            assertEquals("Wrote \"stock/list.md\", a new file of 1 byte.", kit.write("stock/list.md", "x"))
        } finally {
            answers.countDown()
        }
        first.join()
    }

    @Test
    fun `the lock of a file is one for all calls that need it and gone with the last of them`() {
        val locks = FileLocks()
        val first = locks.join("a")
        assertEquals(first, locks.join("a"))
        assertTrue(first !== locks.join("b"))
        assertEquals(2, locks.size)
        locks.leave("a")
        assertEquals(first, locks.join("a"))
        repeat(2) { locks.leave("a") }
        assertEquals(1, locks.size)
        locks.leave("b")
        assertEquals(0, locks.size)
    }

    @Test
    fun `the virtual time of a test does not end the wait for another write`() = runTest(timeout = 1.minutes) {
        val names = (1..5).map { "n$it" }
        folder.text("list.txt", names.joinToString("") { "$it;" })
        names.map { name -> async { writer(timeout = 24.hours).edit("list.txt", "$name;", "$name.") } }.awaitAll()
        assertEquals(names.joinToString("") { "$it." }, folder.resolve("list.txt").readText())
    }

    @Test
    fun `a file keeps its permissions and a read-only one its text`() = runBlocking {
        val secret = folder.text("secret.txt", "old")
        val closed = folder.text("closed.txt", "old")
        assumeTrue("posix" in secret.fileSystem.supportedFileAttributeViews(), "this file system has no permissions")
        Files.setPosixFilePermissions(secret, PosixFilePermissions.fromString("rw-r-----"))
        Files.setPosixFilePermissions(closed, PosixFilePermissions.fromString("r--r--r--"))
        val kit = writer()
        kit.write("secret.txt", "new", overwrite = true)
        assertEquals("rw-r-----", PosixFilePermissions.toString(Files.getPosixFilePermissions(secret)))
        assumeTrue(!Files.isWritable(closed), "this user writes every file")
        assertEquals(
            "Nothing was written: the file system does not let these tools write \"closed.txt\". Tell the user that the file is read-only.",
            kit.writeRefusal("closed.txt", "new", overwrite = true),
        )
        assertEquals("old", closed.readText())
    }

    @Test
    fun `an edit that makes a file larger than a read takes is refused`() = runBlocking {
        folder.text("a.txt", "123456789")
        val kit = writer(maxReadBytes = 10)
        assertEquals("Nothing was written: \"a.txt\" would have 12 bytes then, and 10 is the most that these tools read.", kit.editRefusal("a.txt", "9", "9abc"))
        folder.text("b.txt", "12345678901")
        assertEquals("Nothing was written: \"b.txt\" has more than 10 bytes, the most that these tools edit.", kit.editRefusal("b.txt", "9", "x"))
    }

    @Test
    fun `a limit of the write tools out of its range is refused when they are registered`() {
        for (most in listOf(0L, 4_000_001L)) {
            val builder = ToolsBuilder<Unit>()
            val refusal = assertFailsWith<KaitConfigurationException> { builder.fileTools(maxWriteBytes = most) { folder } }
            assertEquals("KAIT-E216", refusal.code)
            assertContains(refusal.message.orEmpty(), "fileTools: maxWriteBytes must be 1 to 4,000,000, but was $most. No file tool was registered.")
            assertTrue(builder.build().isEmpty())
        }
    }

    @Test
    fun `a write that landed is found by its key and one that did not is not`() = runBlocking {
        val whole = writer().declaredKey("file_write", """{"path":"new/a|b.txt","content":"one\n"}""")
        val part = writer().declaredKey("file_edit", """{"path":"new/a|b.txt","oldText":"one\n","newText":"one\ntwo\n"}""")
        val out = writer().declaredKey("file_edit", """{"path":"new/a|b.txt","oldText":"one\n","newText":""}""")

        assertFalse(fileWriteLanded(folder, whole))
        assertFalse(fileWriteLanded(folder, part))
        folder.text("new/a|b.txt", "one\n")
        assertTrue(fileWriteLanded(folder, whole))
        assertFalse(fileWriteLanded(folder, part))
        assertFalse(fileWriteLanded(folder, out))
        folder.resolve("new/a|b.txt").writeText("one\ntwo\n")
        assertFalse(fileWriteLanded(folder, whole))
        assertTrue(fileWriteLanded(folder, part))
        folder.resolve("new/a|b.txt").writeText("two\n")
        assertTrue(fileWriteLanded(folder, out))

        assertFailsWith<IllegalArgumentException> { fileWriteLanded(folder, "order-7") }
        assertFailsWith<IllegalArgumentException> { fileWriteLanded(directory, whole) }
        val nowhere = folder.resolve("none")
        val lost = writer(nowhere).declaredKey("file_write", """{"path":"a","content":""}""")
        assertFalse(directory.toString() in assertFailsWith<IOException> { fileWriteLanded(nowhere, lost) }.message.orEmpty())
    }

    @Test
    fun `a key tells folders apart and holds neither the folder's path nor the text`() = runBlocking {
        val arguments = """{"path":"a.txt","content":"the text"}"""
        val here = writer().declaredKey("file_write", arguments)
        val there = writer(directory).declaredKey("file_write", arguments)
        assertTrue(here != there)
        assertTrue(here.endsWith("|a.txt"))
        assertFalse(directory.toString() in here || "the text" in here, here)
        assertEquals(here, writer().declaredKey("file_write","""{"path":"./a.txt","content":"the text","overwrite":true}"""))
    }

    @Test
    fun `no answer and no refusal has the path of the folder on the host`() = runBlocking {
        folder.text("a.txt", "one one")
        folder.link("link", directory)
        folder.resolve("sub").createDirectory()
        val root = directory.toRealPath().toString()
        val kits = listOf(writer(), writer(folder.resolve("gone")), writer(folder.resolve("a.txt")))
        val said = kits.flatMap { kit ->
            listOf("a.txt", "b/c.txt", "link", "sub", "none", "../a", "/a", "x".repeat(300)).flatMap { path ->
                val asJson = buildJsonObject { put("path", path) }.toString().removeSuffix("}")
                listOf(
                    kit.answers("file_list", "$asJson}"),
                    kit.answers("file_read", "$asJson}"),
                    kit.answers("file_search", "$asJson,\"pattern\":\"one\"}"),
                    kit.answers("file_edit", "$asJson,\"oldText\":\"one\",\"newText\":\"two\"}"),
                    kit.answers("file_write", "$asJson,\"content\":\"two\"}"),
                )
            }
        }
        assertTrue(said.count { it.startsWith("Error: ") } > 50)
        for (answer in said) assertFalse(directory.toString() in answer || root in answer, answer)
    }

    private fun agentWith(register: ToolsBuilder<Unit>.() -> Unit, vararg steps: FakeStep) = createAgent {
        model = FakeModel.byRound(*steps)
        tools(register)
    }

    private companion object {
        const val DONE_OR_MISTAKEN = "Either the change is there already and nothing is left to do, or oldText is not what the file has at the " +
            "place you mean: then read the file with file_read and copy that place exactly, with some of the lines around it."
    }

    /** What the model reads after it called [tool] with [arguments]. */
    private suspend fun Kit<Unit>.answers(tool: String, arguments: String): String {
        val model = FakeModel.byRound(FakeStep.toolCall(tool, arguments), FakeStep.reply("Done."))
        val agent = createAgent {
            this.model = model
            tools(register)
        }
        agent.invoke("Go on")
        return model.requests.last().messages.filterIsInstance<Message.ToolOutput>().single().text
    }
}
