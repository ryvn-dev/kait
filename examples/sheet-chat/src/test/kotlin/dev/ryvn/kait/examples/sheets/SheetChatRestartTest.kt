@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.examples.sheets

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/** A restart loses nothing that was reported done: each check uses a second `Uploads` and a new agent, as a new process has them. */
class SheetChatRestartTest {
    @TempDir
    lateinit var directory: Path

    private val ann = Caller("ann")
    private val stored: Path by lazy { Files.createDirectory(directory.resolve("stored")) }

    private fun sales(name: String, south: Int): Path = Files.writeString(directory.resolve(name), "region,amount\nNorth,10.5\nSouth,$south\nNorth,5\n")

    /** What a new agent over [uploads] reads when the model adds up the regions for [caller]. */
    private suspend fun totals(uploads: Uploads, caller: Caller = ann): Message.ToolOutput {
        val fake = FakeModel.ofSteps(FakeStep.toolCall("sql_query", buildJsonObject { put("sql", TOTALS) }), FakeStep.reply("Done."))
        sheetChat(fake, uploads).invoke("Which region sold the most?", context = caller)
        return fake.requests.last().messages.filterIsInstance<Message.ToolOutput>().single()
    }

    private fun folders(): Int = Files.walk(stored).use { all -> all.filter { it.fileName.toString() == "rows.db" }.count().toInt() }

    @Test
    fun `an import that was reported done answers a question after a restart`() = runBlocking<Unit> {
        val imports = Uploads(stored).store(ann, sales("first.csv", south = 20))
        assertEquals(3, imports.single().rows)

        val after = totals(Uploads(stored))

        assertContains(after.text, "[\"South\",20.0]\n[\"North\",15.5]")
    }

    @Test
    fun `an import that was cut before it was reported done is not in use after a restart`() = runBlocking<Unit> {
        val before = Uploads(stored)
        before.store(ann, sales("first.csv", south = 20))
        before.import(ann, sales("second.csv", south = 99))
        before.import(Caller("bob"), sales("third.csv", south = 99))

        val after = Uploads(stored)

        assertContains(totals(after).text, "[\"South\",20.0]")
        val nobody = totals(after, Caller("bob"))
        assertTrue(nobody.isError)
        assertContains(nobody.text, "The user has uploaded no file yet.")
        assertEquals(3, folders(), "the two cut imports are still on the disk")
        after.store(ann, sales("fourth.csv", south = 30))
        assertContains(totals(Uploads(stored)).text, "[\"South\",30.0]")
        assertEquals(2, folders(), "ann's next upload removed her earlier folders, the cut one too; bob's stays until his")
    }

    @Test
    @Timeout(value = 120, unit = TimeUnit.SECONDS)
    fun `a process killed in the middle of an import leaves the upload it reported done and no other`() = runBlocking<Unit> {
        val log = directory.resolve("child.log").toFile()
        val child = ProcessBuilder(
            File(System.getProperty("java.home"), "bin/java").path, "-cp", System.getProperty("java.class.path"), SheetChatChild::class.java.name,
            stored.toString(), sales("first.csv", south = 20).toString(), sales("second.csv", south = 99).toString(),
        ).redirectErrorStream(true).redirectOutput(log).start()
        try {
            while ("CUT" !in log.readLines()) {
                if (!child.isAlive) fail("the child ended with exit code ${child.exitValue()} before it was killed:\n${log.readText()}")
                Thread.sleep(50)
            }
        } finally {
            child.destroyForcibly().waitFor()
        }
        assertEquals(listOf("DONE 3", "CUT"), log.readLines().filter { it.startsWith("DONE") || it == "CUT" })

        val after = Uploads(stored)

        assertContains(totals(after).text, "[\"South\",20.0]\n[\"North\",15.5]")
        assertTrue(totals(after, Caller("bob")).isError, "bob's import was never reported done")
    }
}
