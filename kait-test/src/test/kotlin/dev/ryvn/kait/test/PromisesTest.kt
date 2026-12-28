@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.childAgent
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.toolCallLimitMiddleware
import dev.ryvn.kait.manifest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Path
import java.time.LocalDate
import kotlin.io.path.createDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The configuration of an agent that has every kind of setting a manifest shows. */
internal fun everySetting(): JsonObject {
    val store = InMemoryExecutionStore()
    val clerk = createAgent {
        model = FakeModel.scripted("x")
        executionStore = store
    }
    return createAgent {
        model = FakeModel.scripted("x")
        executionStore = store
        checkpointer = InMemoryCheckpointer()
        timeout = 30.seconds
        middleware { use(toolCallLimitMiddleware("refund", 3)) }
        restrictTools("open-hours") { _, _ -> ToolDecision.Allow }
        tools {
            readTool<Refund>("look_up", "Finds an \"open\" order\nby its number", timeout = 5.seconds) { "none" }
            writeTool<Refund>(
                "refund", "Refunds an order",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { refund, _ -> refund.order },
                approval = requireApproval({ _, _ -> "shop" }, { _, _ -> "acme" }, { _, _ -> "1" }, { _, _ -> true }, 30.minutes, onlyWhen = { refund, _ -> refund.amount > 50 }),
                limits = listOf(limitTotal(100, key = { _, _ -> "shop" }, amount = { refund, _ -> refund.amount.toLong() }, "Too much.")),
            ) { _, _, _ -> "refunded" }
        }
        childAgent("clerk", clerk, "Knows what is due.") { _, _ -> ToolDecision.Allow }
    }.manifest()
}

internal fun searched(
    configurations: List<JsonObject>,
    rules: List<String> = WriteRules.all,
    faults: List<String> = FaultKind.entries.map { it.id },
): Searched = Searched(configurations, null, rules, faults, histories = 12, seed = 0, notSearched = listOf(LAMBDAS_NOT_EXAMINED))

/** The file of promises, version 2. */
class PromisesTest {
    @TempDir
    lateinit var directory: Path

    private val file: Path get() = directory.resolve("promises.txt")

    private fun promises(vararg lines: String): Promises = parsePromises((listOf("kait-promises 2") + lines).joinToString("\n"), "promises.txt")

    private fun refusal(text: String): String {
        val refused = assertFailsWith<KaitConfigurationException> { parsePromises(text, "desk/promises.txt") }
        assertEquals("KAIT-E258", refused.code)
        assertContains(refused.message.orEmpty(), "The promises in desk/promises.txt were not compared and not written over: ")
        return refused.message.orEmpty()
    }

    // ---- The format ----

    @Test
    fun `each fact is a line, and the lines of an agent read as its tools, settings and limits`() {
        val lines = promisesOf("refund-desk", searched(listOf(everySetting())), listOf("5c1e")).toString().lines()

        assertTrue(lines[0].startsWith("# The promises of this application."), lines[0])
        assertEquals("kait-promises 2", lines[1])
        for (line in listOf(
            "agent refund-desk  tool refund  approval  conditional",
            "agent refund-desk  tool refund  approval-counts  call",
            "agent refund-desk  tool refund  idempotency-key  yes",
            "agent refund-desk  tool refund  parameter amount  {\"type\":\"integer\"}",
            "agent refund-desk  tool look_up  approval  none",
            "agent refund-desk  tool look_up  timeout-seconds  5",
            "agent refund-desk  tool look_up  description  \"Finds an \\\"open\\\" order\\nby its number\"",
            "agent refund-desk  tool clerk  delegates-to  clerk",
            "agent refund-desk  limit maxSteps  8/turn",
            "agent refund-desk  limit modelCallTimeoutSeconds  none",
            "agent refund-desk  limit total:refund#1  100/storedKey",
            "agent refund-desk  limit total:refund#1  because  \"Too much.\"",
            "agent refund-desk  limit toolCalls:refund#1  3/turn",
            "agent refund-desk  restriction open-hours  set",
            "agent refund-desk  store execution  InMemoryExecutionStore",
            "agent refund-desk  model provider-kind  fake",
            "agent refund-desk  schema-version  2",
            "fault  asked-again  searched",
            "rule  \"One idempotency key takes effect once\"  searched",
            "history  5c1e  kept",
        )) {
            assertContains(lines, line)
        }
        val middleware = lines.single { it.startsWith("agent refund-desk  middleware  \"") }
        assertContains(middleware, "ToolCallLimitMiddleware (kait)")
        assertEquals(lines.drop(2).dropLast(1).size, lines.drop(2).dropLast(1).toSet().size)
    }

    @Test
    fun `the text is read back as it was written, in whatever order and spacing the lines are`() {
        val accepted = Accepted(
            LocalDate.parse("2026-12-28"),
            PromiseChange(listOf("agent", "refund-desk", "tool", "refund", "approval"), "always", "conditional", PromiseDirection.Looser),
            quoted("Finance agreed:  under 50 euros \"no\" person.\nSee #12."),
        )
        val written = promisesOf("refund-desk", searched(listOf(everySetting(), everySetting()))).let { Promises(it.facts, listOf(accepted)) }
        val text = written.toString()

        assertEquals(text, parsePromises(text, "promises.txt").toString())
        assertEquals(1, parsePromises(text, "promises.txt").loosenings)
        assertEquals(
            "accepted 2026-12-28 looser  agent refund-desk  tool refund  approval  always -> conditional  " +
                "because \"Finance agreed:  under 50 euros \\\"no\\\" person.\\nSee #12.\"",
            text.trimEnd().lines().last(),
        )
        assertEquals(text, parsePromises(text.trimEnd().lines().shuffled(Random(7)).joinToString("\r\n"), "promises.txt").toString())
        val bare = "kait-promises 2\nagent  desk \t tool  refund approval   none"
        assertEquals("agent desk  tool refund  approval  none", parsePromises(bare, "promises.txt").toString().lines()[2])
    }

    @Test
    fun `the order of tools and of keys in a schema gives the same text, and that of middleware does not`() {
        val configuration = everySetting()
        fun reversed(key: String) = JsonObject(configuration + (key to JsonArray(configuration.getValue(key).jsonArray.reversed())))
        fun backwards(value: JsonElement): JsonElement = when (value) {
            is JsonObject -> JsonObject(value.entries.reversed().associate { it.key to backwards(it.value) })
            is JsonArray -> JsonArray(value.map(::backwards))
            else -> value
        }
        fun text(of: JsonObject) = promisesOf("desk", searched(listOf(of))).toString()

        assertEquals(text(configuration), text(reversed("tools")))
        assertEquals(text(configuration), text(backwards(configuration).jsonObject))
        assertEquals(
            listOf("agent desk  middleware"),
            promiseChanges(promisesOf("desk", searched(listOf(configuration))), promisesOf("desk", searched(listOf(reversed("middleware"))))).map { spaced(it.key) },
        )
    }

    @Test
    fun `names that hold spaces, quotes or nothing stay one word`() {
        val rules = listOf("at most \"one\"  payout", "", "back\\slash", "a -> b because c", "#1", "ราคา", "tab\tand\u2028line")
        val text = promisesOf("refund desk", searched(listOf(everySetting()), rules = rules)).toString()

        assertEquals(rules.size, parsePromises(text, "promises.txt").facts.keys.count { it[0] == "rule" })
        assertEquals(text, parsePromises(text, "promises.txt").toString())
        assertContains(text, "agent \"refund desk\"  tool refund  allow  yes")
    }

    // ---- What the baseline has ----

    /** [configuration] with one thing changed: every value, one at a time, and every key taken out. */
    private fun variants(value: JsonElement): List<JsonElement> = when (value) {
        is JsonObject -> value.keys.flatMap { key -> variants(value.getValue(key)).map { JsonObject(value + (key to it)) } + JsonObject(value - key) }
        is JsonArray -> value.indices.flatMap { at ->
            variants(value[at]).map { JsonArray(value.toMutableList().also { list -> list[at] = it }) } +
                listOf(JsonArray(value.filterIndexed { index, _ -> index != at }))
        }
        is JsonNull -> listOf(JsonPrimitive("something"))
        is JsonPrimitive -> listOf(
            when {
                value.isString -> JsonPrimitive(value.content + "x")
                value.content == "true" -> JsonPrimitive(false)
                value.content == "false" -> JsonPrimitive(true)
                else -> JsonPrimitive(value.content.toDouble() + 1)
            },
        )
    }

    @Test
    fun `every fact of the baseline has a line, so a change that the baseline shows is a change of the promises`() {
        val configuration = everySetting()
        val before = searched(listOf(configuration, configuration))
        val configurations = variants(JsonArray(before.configurations!!)).map { it.jsonArray.map { document -> document.jsonObject } }
        val searches = configurations.map { searched(it) } +
            before.rules.map { gone -> searched(before.configurations, rules = before.rules - gone) } +
            before.faults.map { gone -> searched(before.configurations, faults = before.faults - gone) }

        val shownByBaseline = searches.associateWith { baselineChanges(baselineOf(before), baselineOf(it)).map { change -> change.says } }.filterValues { it.isNotEmpty() }
        val missed = shownByBaseline.filterKeys { promiseChanges(promisesOf("desk", before), promisesOf("desk", it)).isEmpty() }.values.flatten()

        assertTrue(shownByBaseline.size > 200, "${shownByBaseline.size} of ${searches.size}")
        // The document has these limits twice, as a setting and under `declared`: with one of the two gone the limit still stands.
        val twice = configuration.getValue("limits").jsonObject.let { limits ->
            limits.getValue("declared").jsonArray.map { it.jsonObject.getValue("name").jsonPrimitive.content }.filter { it in limits }
        }
        assertEquals(twice.toSet(), missed.map { it.substringAfter("limits.").substringBefore(" was removed; it was ") }.toSet())
        assertEquals(2 * twice.size, missed.size)
    }

    @Test
    fun `another version of Kait and another number of histories are no change`() {
        val configuration = everySetting()
        val other = JsonObject(configuration + ("kaitVersion" to JsonPrimitive("9.9.9")) + ("notEstablished" to JsonArray(emptyList())))
        val more = Searched(listOf(other), null, WriteRules.all, FaultKind.entries.map { it.id }, histories = 99, seed = 5, notSearched = emptyList())

        assertEquals(promisesOf("desk", searched(listOf(configuration))).toString(), promisesOf("desk", more).toString())
    }

    @Test
    fun `a search that read no configuration or searched nothing has no promises`() {
        val unread = Searched(null, "The store keeps no run records.", emptyList(), emptyList(), 1, 0, emptyList())
        val nothing = Searched(listOf(everySetting()), null, emptyList(), emptyList(), 1, 0, emptyList(), nothing = "budget = 0")

        assertContains(assertFailsWith<IllegalArgumentException> { promisesOf("desk", unread) }.message.orEmpty(), "keeps no run records")
        assertContains(assertFailsWith<IllegalArgumentException> { promisesOf("desk", nothing) }.message.orEmpty(), "budget = 0")
    }

    // ---- After a merge ----

    private val base = arrayOf(
        "agent desk  tool pay  allow  yes",
        "agent desk  tool pay  approval  always",
        "agent desk  tool pay  description  \"Pays\"",
        "agent desk  tool pay  idempotency-key  yes",
        "agent desk  tool pay  writes  yes",
    )

    /** What `git merge-file` makes of [ours] and [theirs], which both began as [base]. */
    private fun merged(base: Promises, ours: Promises, theirs: Promises): String {
        val sides = listOf("ours" to ours, "base" to base, "theirs" to theirs).map { (name, content) -> directory.resolve(name).also { it.writeText(content.toString()) } }
        val git = try {
            ProcessBuilder(listOf("git", "merge-file", "-p") + sides.map { it.toString() }).directory(directory.toFile()).start()
        } catch (_: IOException) {
            null
        }
        assumeTrue(git != null, "git is not on the path")
        return git!!.inputStream.bufferedReader().readText().also { git.waitFor() }
    }

    @Test
    fun `a file that git merged from two branches is read, whichever branch is merged into which`() {
        val ours = promises(*base, "agent desk  tool ask  writes  no")
        val theirs = promises(*base, "fault  late  searched")
        val both = promises(*base, "agent desk  tool ask  writes  no", "fault  late  searched")

        assertEquals(both.toString(), parsePromises(merged(promises(*base), ours, theirs), "promises.txt").toString())
        assertEquals(both.toString(), parsePromises(merged(promises(*base), theirs, ours), "promises.txt").toString())
    }

    @Test
    fun `a merge that git left to a person is refused with what to do, and read once both sides are kept`() {
        fun loosened(reason: String, fact: String) = promises(*base).accepting(promises(*base.filter { fact !in it }.toTypedArray()), LocalDate.parse("2026-12-28"), reason)
        val conflict = merged(promises(*base), loosened("The bank drops repeats by order.", "idempotency-key"), loosened("Ann signs the list each evening.", "approval"))

        val message = refusal(conflict)
        assertContains(message, "is \"<<<<<<<\", a mark that git leaves where two branches changed the same lines")
        assertContains(message, "delete the marks and keep the lines of both sides")
        val finished = parsePromises(conflict.lines().filterNot { it.startsWith("<<<<") || it.startsWith("====") || it.startsWith(">>>>") }.joinToString("\n"), "promises.txt")
        assertEquals(2, finished.loosenings)
    }

    @Test
    fun `each mark of an unfinished merge is refused, also where the version line is inside it`() {
        for (mark in listOf("<<<<<<< HEAD", "||||||| 1a2b3c4", "=======", ">>>>>>> feature")) {
            assertContains(refusal("kait-promises 2\n$mark\nfault  late  searched\n"), "line 2 is \"${mark.take(7)}\"")
        }
        assertContains(refusal("<<<<<<< HEAD\nkait-promises 2\n=======\nkait-promises 3\n>>>>>>> feature\n"), "line 1 is \"<<<<<<<\"")
    }

    @Test
    fun `a line that is there twice is one fact, and two that disagree are refused with both numbers`() {
        assertEquals(promises("fault  late  searched").toString(), parsePromises("kait-promises 2\nfault  late  searched\nkait-promises 2\nfault late searched\n", "promises.txt").toString())

        val message = refusal("kait-promises 2\nagent desk  tool pay  approval  always\n\nagent desk  tool pay  approval  none\n")
        assertContains(message, "lines 2 and 4 say two things about one fact, agent desk  tool pay  approval: always and none.")
        assertContains(message, "Keep the line that is true of the code")
    }

    // ---- What cannot be read ----

    @Test
    fun `a file of a newer version is refused before its lines are read`() {
        val message = refusal("# head\nkait-promises 3\nsomething this version has never seen\n")

        assertContains(message, "it is of version 3, and this version of kait-test reads version 2.")
        assertContains(message, "Use the kait-test that wrote it or a newer one")
        assertContains(refusal("kait-promises 2\nkait-promises 3\n"), "it is of version 3")
    }

    @Test
    fun `a file that is no file of promises is refused`() {
        for (text in listOf("", "# only a comment\n", "{\n  \"kaitBaseline\": 1\n}\n", "kait-promises 1\n", "kait-promises two\n", "kait-promises\n", "kait-promises 2 3\n")) {
            assertContains(refusal(text), "it has no line \"kait-promises 2\"")
        }
    }

    @Test
    fun `a line that cannot be read is refused with its number`() {
        for (line in listOf("tool pay  approval  none", "fault  late", "fault  late  searched  twice", "agent desk  writes", "promise  a  b")) {
            assertContains(refusal("kait-promises 2\n$line\n"), "line 2 is no fact that version 2 has: $line.")
        }
        assertContains(refusal("kait-promises 2\nrule  \"open  searched\n"), "line 2 has a quote that is not closed")
        for (line in listOf(
            "accepted 2026-12-28 looser",
            "accepted 28.12.2026 looser  fault  late  searched -> absent  because \"No.\"",
            "accepted 2026-12-28 wider  fault  late  searched -> absent  because \"No.\"",
            "accepted 2026-12-28 looser  fault  late  searched -> absent  \"No.\"  x",
        )) {
            assertContains(refusal("kait-promises 2\n$line\n"), "line 2 is no accepted change")
        }
    }

    @Test
    fun `a file is written and read back, a missing one is null, and one that is no text is refused`() {
        assertNull(readPromises(file))
        val nested = directory.resolve("src/test/kait/desk/promises.txt")

        writePromises(nested, promises(*base))
        writePromises(nested, promises(*base, "fault  late  searched"))

        assertEquals(promises(*base, "fault  late  searched").toString(), nested.readText())
        assertEquals(nested.readText(), assertNotNull(readPromises(nested)).toString())
        file.writeBytes(byteArrayOf(0xC3.toByte(), 0x28))
        val folder = directory.resolve("folder").createDirectory()
        for (path in listOf(file, folder)) {
            val refused = assertFailsWith<KaitConfigurationException> { readPromises(path) }
            assertEquals("KAIT-E258", refused.code)
            assertContains(refused.message.orEmpty(), "it is no text file this process can read")
        }
        assertContains(assertFailsWith<AssertionError> { writePromises(nested.resolve("under-a-file"), promises()) }.message.orEmpty(), "could not be written")
    }
}
