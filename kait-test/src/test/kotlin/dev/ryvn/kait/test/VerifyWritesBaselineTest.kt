@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test

import dev.ryvn.kait.AgentBuilder
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The baseline file of [verifyWrites], and the rows its report begins with. */
class VerifyWritesBaselineTest {
    @TempDir
    lateinit var directory: Path

    private val file: Path get() = directory.resolve("kait-verify.json")

    /** How the agent of [Payouts] is set up; each field changes one kind of thing the baseline holds. */
    private data class Setup(
        val description: String = "Pays a payout",
        val restricted: Boolean = false,
        val remembers: Boolean = false,
        val hooked: Boolean = false,
        val looksUp: Boolean = false,
        val lookupFirst: Boolean = false,
    )

    private fun CrashTest.Process.payouts(setup: Setup): Payouts {
        val lookUp: AgentBuilder<Unit>.() -> Unit = { tools { readTool<Payout>("look_up", "Finds a payout") { payout -> payout.id } } }
        return Payouts(
            store, system, setup.description,
            first = { if (setup.looksUp && setup.lookupFirst) lookUp() },
            last = {
                if (setup.remembers) checkpointer = InMemoryCheckpointer()
                if (setup.restricted) restrictTools("open-hours") { _, _ -> ToolDecision.Allow }
                if (setup.hooked) middleware { beforeModel { state -> state } }
                if (setup.looksUp && !setup.lookupFirst) lookUp()
            },
        )
    }

    /** Searches the payouts set up as [setup] and returns what the search printed. */
    private suspend fun search(
        setup: Setup = Setup(),
        mode: BaselineMode = BaselineMode.Compare,
        baseline: Path? = file,
        budget: Int = 12,
        rules: List<String> = listOf("at most one payout is made"),
    ): String {
        val printed = StringBuilder()
        verifyWritesIn(
            mode, { clock -> InMemoryExecutionStore(clock = clock) }, { payouts(setup) },
            budget = budget, print = { printed.appendLine(it) },
        ) {
            baseline?.let { baseline(it) }
            call("request") { it.request("p1") }
            call("approve") { it.approve("p1", by = "ann") }
            recover { it.recover() }
            rules.forEach { rule -> invariant(rule) { assertTrue(system.effects.size <= 1) } }
        }
        return printed.toString()
    }

    private suspend fun changed(setup: Setup): String {
        search(mode = BaselineMode.Write)
        return assertFailsWith<AssertionError> { search(setup) }.message.orEmpty()
    }

    // ---- The report ----

    @Test
    fun `the report begins with the rows of what is not established, before what was searched`() = runTest {
        val report = search(baseline = null)

        val lines = report.lines()
        assertTrue(lines[0].startsWith("Not established for this application"), report)
        assertTrue(lines[1].trimStart().startsWith("- write-end-needs-a-person (cannotBeVerified), pay:"), report)
        assertContains(report, "- outside-the-agent (lost):")
        assertContains(report, "A history with lost, late or stop-in-flight can show it.")
        assertTrue(report.indexOf("outside-the-agent") < report.indexOf("no counterexample found"), report)
    }

    @Test
    fun `the report names the store the application was given and not the one the search wraps it in`() = runTest {
        val report = search(baseline = null)

        assertFalse("Faulty" in report, report)
    }

    @Test
    fun `a configuration with nothing in the list says so in one line`() {
        val manifest = JsonObject(mapOf("tools" to JsonArray(emptyList()), "notEstablished" to JsonArray(emptyList())))

        assertEquals(
            listOf("Not established for this application: nothing that the list of this version of Kait has."),
            notEstablishedLines(listOf(manifest), null),
        )
    }

    @Test
    fun `code inside lambdas is listed as not examined`() = runTest {
        val report = search(mode = BaselineMode.Write)

        assertContains(report.substringAfter("Not searched:"), "code inside lambdas")
        assertContains(report.substringAfter("Not searched:"), "not examined")
        val notSearched = Json.parseToJsonElement(file.readText()).jsonObject.getValue("notSearched").jsonArray.map { it.jsonPrimitive.content }
        assertTrue(notSearched.any { "code inside lambdas" in it && "not examined" in it }, notSearched.toString())
    }

    // ---- Writing ----

    @Test
    fun `a baseline is written on request only, in the shape that has its own version`() = runTest {
        search()
        assertFalse(file.exists())

        val report = search(mode = BaselineMode.Write)

        val written = Json.parseToJsonElement(file.readText()).jsonObject
        assertEquals(listOf("kaitBaseline", "configuration", "searched", "notSearched"), written.keys.toList())
        assertEquals(JsonPrimitive(1), written["kaitBaseline"])
        assertEquals(JsonPrimitive(2), written.getValue("configuration").jsonObject["schemaVersion"])
        assertEquals("InMemoryExecutionStore", written.getValue("configuration").jsonObject.getValue("stores").jsonObject.getValue("execution").jsonPrimitive.content)
        val rule = written.getValue("searched").jsonArray.first { it.jsonObject.getValue("rule").jsonPrimitive.content == "at most one payout is made" }.jsonObject
        assertEquals(setOf("rule", "faults", "histories", "seed"), rule.keys)
        assertContains(rule.getValue("faults").jsonArray.map { it.jsonPrimitive.content }, "stop-after")
        assertContains(report, "The baseline was written to")
    }

    @Test
    fun `a baseline written twice is the same bytes`() = runTest {
        search(mode = BaselineMode.Write)
        val first = file.readBytes()

        search(mode = BaselineMode.Write)

        assertContentEquals(first, file.readBytes())
    }

    // ---- Comparing ----

    @Test
    fun `an application that did not change passes`() = runTest {
        search(mode = BaselineMode.Write)

        assertContains(search(), "The baseline")
        assertContains(search(mode = BaselineMode.Require), "matches")
    }

    @Test
    fun `tools in another order are the same configuration`() = runTest {
        search(Setup(looksUp = true), mode = BaselineMode.Write)

        assertContains(search(Setup(looksUp = true, lookupFirst = true)), "matches")
    }

    @Test
    fun `a changed description fails as a change of the configuration`() = runTest {
        val message = changed(Setup(description = "Pays a payout at once"))

        assertContains(message, "configuration: tools[pay].description")
        assertContains(message, "KAIT_VERIFY_BASELINE=write")
        assertContains(message, "undo")
    }

    @Test
    fun `a new restriction fails as a change of the execution policy`() = runTest {
        assertContains(changed(Setup(restricted = true)), "execution policy: restrictions")
    }

    @Test
    fun `another conversation store fails as a change of state ownership`() = runTest {
        assertContains(changed(Setup(remembers = true)), "state ownership: stores.conversation")
    }

    @Test
    fun `new middleware fails as a change of the execution model`() = runTest {
        assertContains(changed(Setup(hooked = true)), "execution model: middleware[]")
    }

    @Test
    fun `a new tool fails as a change of the capability boundary`() = runTest {
        val message = changed(Setup(looksUp = true))

        assertContains(message, "capability boundary: tools[look_up] was added")
        assertFalse("tools[look_up]." in message, message)
    }

    @Test
    fun `a rule that is no longer searched fails and is named`() = runTest {
        search(mode = BaselineMode.Write)

        val message = assertFailsWith<AssertionError> { search(rules = emptyList()) }.message.orEmpty()

        assertContains(message, "no longer searched: searched[\"at most one payout is made\"]")
    }

    @Test
    fun `a fault that is no longer tried for a rule fails and is named`() {
        fun searchedWith(vararg faults: String) = baselineOf(Searched(listOf(JsonObject(emptyMap())), null, listOf("r"), faults.toList(), 3, 0, emptyList()))

        val changes = baselineChanges(searchedWith("late", "lost"), searchedWith("lost"))

        assertEquals(listOf("no longer searched: searched[\"r\"].faults: late is no longer tried"), changes.map { "${it.kind}: ${it.says}" })
        assertEquals(emptyList(), baselineChanges(searchedWith("lost"), searchedWith("late", "lost")).map { it.says })
    }

    @Test
    fun `another version of Kait alone is no change`() {
        fun with(version: String) = baselineOf(Searched(listOf(JsonObject(mapOf("kaitVersion" to JsonPrimitive(version)))), null, listOf("r"), emptyList(), 1, 0, emptyList()))

        assertEquals(emptyList(), baselineChanges(with("0.2.0"), with("0.3.0")).map { it.says })
    }

    @Test
    fun `a configuration that could not be read is said in the first line with the reason`() {
        assertEquals(
            listOf("Not established for this application: not read. The store keeps no run records."),
            notEstablishedLines(null, "The store keeps no run records."),
        )
    }

    @Test
    fun `a rule that is searched in addition does not fail and is said`() = runTest {
        search(mode = BaselineMode.Write, rules = emptyList())

        assertContains(search(), "does not have")
    }

    // ---- A baseline that is missing or cannot be read ----

    @Test
    fun `a missing baseline is no failure and says how to write one`() = runTest {
        val report = search()

        assertContains(report, "There is no baseline at")
        assertContains(report, "KAIT_VERIFY_BASELINE=write")
    }

    @Test
    fun `a missing baseline fails when the check was asked for`() = runTest {
        val message = assertFailsWith<AssertionError> { search(mode = BaselineMode.Require) }.message.orEmpty()

        assertContains(message, "There is no baseline at")
    }

    @Test
    fun `a baseline of a newer version is refused and not read`() = runTest {
        search(mode = BaselineMode.Write)
        file.writeText(file.readText().replace("\"kaitBaseline\": 1", "\"kaitBaseline\": 2"))
        val before = file.readText()

        for (mode in BaselineMode.entries) {
            val refused = assertFailsWith<KaitConfigurationException> { search(mode = mode) }
            assertEquals("KAIT-E256", refused.code)
            assertContains(refused.message.orEmpty(), "version 2")
        }
        assertEquals(before, file.readText())
    }

    @Test
    fun `a file that is no baseline is refused`() = runTest {
        file.writeText("{\"name\": \"something else\"}")

        assertEquals("KAIT-E256", assertFailsWith<KaitConfigurationException> { search() }.code)
    }

    @Test
    fun `the variable takes write and require and refuses anything else`() {
        assertEquals(BaselineMode.Compare, baselineMode(null))
        assertEquals(BaselineMode.Compare, baselineMode(""))
        assertEquals(BaselineMode.Write, baselineMode("write"))
        assertEquals(BaselineMode.Require, baselineMode("require"))
        assertContains(assertFailsWith<IllegalArgumentException> { baselineMode("yes") }.message.orEmpty(), "write")
    }
}
