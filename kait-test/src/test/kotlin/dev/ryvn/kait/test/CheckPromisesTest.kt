@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test

import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.manifest
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.LocalDate
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.hours

/** [checkPromises]: the promises of an agent without a search. */
class CheckPromisesTest {
    @TempDir
    lateinit var directory: Path

    private val folder: Path get() = directory.resolve("payouts")
    private val promises: Path get() = folder.resolve("promises.txt")

    private fun here(reason: String? = null, ci: Boolean = false) = Keeping(ci, reason) { LocalDate.parse("2026-12-28") }

    /** The agent on a store of another class than the search has, as an application builds it for production. */
    private fun agent(approved: Boolean = true): SimpleAgent {
        val store = object : ExecutionStore by InMemoryExecutionStore() {}
        return Payouts(store, CountingSystem(), approved = approved).agent
    }

    private fun check(vararg agents: SimpleAgent, keeping: Keeping = here()): String = checkPromisesIn(keeping, folder, agents.map { it.manifest() })

    private suspend fun search(): String {
        val printed = StringBuilder()
        verifyWritesIn(
            null, { clock -> InMemoryExecutionStore(clock = clock) }, { Payouts(store, system) }, keyLifetime = 24.hours, budget = 12,
            print = { printed.appendLine(it) }, replayVariable = null, keeping = here(),
        ) {
            keep(folder)
            call("request") { it.request("p1") }
            call("approve") { it.approve("p1", by = "ann") }
            recover { it.recover() }
        }
        return printed.toString()
    }

    /** The lines about the search, and about what it built the agent on. */
    private fun ofTheSearch(): List<String> =
        promises.readText().lines().filter { it.startsWith("fault") || it.startsWith("rule") || "  store " in it || "  model " in it }

    @Test
    fun `the agent of production keeps the promises of the search, on another store`() = runTest {
        search()
        val written = promises.readText()

        assertContains(check(agent(), keeping = here(ci = true)), "The promises in $promises hold: none changed.")
        val message = assertFailsWith<AssertionError> { check(agent(approved = false)) }.message.orEmpty()
        assertContains(message.lines().first(), "checkPromises: a promise of this application got looser: nobody has to approve \"pay\" any more.")
        assertEquals(written, promises.readText())
    }

    @Test
    fun `accepting keeps what the search wrote about itself, and the comments`() = runTest {
        search()
        promises.writeText("# Owner: the payments team.\n" + promises.readText())
        val searched = ofTheSearch()

        check(agent(approved = false), keeping = here("Finance decided it."))

        assertEquals(searched, ofTheSearch())
        assertContains(promises.readText().lines(), "# Owner: the payments team.")
        assertContains(promises.readText().lines(), "agent payouts  tool pay  approval  none")
    }

    @Test
    fun `without a file it writes one that a search can go on with, and fails where CI is set`() = runTest {
        val absent = assertFailsWith<AssertionError> { check(agent(), keeping = here(ci = true)) }.message.orEmpty()
        assertContains(absent, "checkPromises: there is no $promises to compare with")
        assertFalse(promises.exists())

        assertContains(check(agent()), "The promises of this application were written to $promises.")

        assertEquals(emptyList(), ofTheSearch())
        assertContains(search(), "hold: none changed. Not in the file yet: ")
    }

    @Test
    fun `an agent that is new or gone is a change, and none at all is refused`() {
        check(agent())

        val two = assertFailsWith<AssertionError> { check(agent(), agent()) }.message.orEmpty()
        assertContains(two, "looser: there is a new agent, and it writes (agent payouts/2)")
        check(agent(), agent(), keeping = here("The night shift has a desk of its own."))
        val one = assertFailsWith<AssertionError> { check(agent()) }.message.orEmpty()
        assertContains(one, "tighter: no run has the agent \"payouts/2\" that the file names")
        assertContains(assertFailsWith<IllegalArgumentException> { check() }.message.orEmpty(), "checkPromises got no agent.")
    }

    @Test
    fun `the public function compares with the file in the folder it is given`() {
        check(agent())

        checkPromises(folder, agent())

        val message = assertFailsWith<AssertionError> { checkPromises(folder, agent(approved = false)) }.message.orEmpty()
        assertContains(message, "nobody has to approve \"pay\" any more")
    }

    @Test
    fun `a change is said in words`() {
        fun said(was: String?, now: String?): String {
            fun file(line: String?) = parsePromises("kait-promises 2\nagent desk  kind  a\nagent desk  tool pay  writes  yes\n${line.orEmpty()}\n", "promises.txt")
            return inWords(promiseChanges(file(was), file(now)).single())
        }
        val pay = "agent desk  tool pay"

        assertEquals("a person has to approve \"pay\" only in some calls now", said("$pay  approval  always", "$pay  approval  conditional"))
        assertEquals("a person has to approve \"pay\" in some calls now", said("$pay  approval  none", "$pay  approval  conditional"))
        assertEquals("\"pay\" has no allow rule any more", said("$pay  allow  yes", "$pay  allow  no"))
        assertEquals("\"pay\" makes no idempotency key from the request any more, so a repeat is a new write", said("$pay  idempotency-key  yes", "$pay  idempotency-key  no"))
        assertEquals("\"pay\" is tried up to 3 times now, and was up to 1", said("$pay  retry-max-attempts  1", "$pay  retry-max-attempts  3"))
        assertEquals("the limit maxSteps is 9/turn now and was 8/turn", said("agent desk  limit maxSteps  8/turn", "agent desk  limit maxSteps  9/turn"))
        assertEquals("the limit maxSteps is gone", said("agent desk  limit maxSteps  8/turn", null))
        assertEquals("the restriction \"open hours\" is gone", said("agent desk  restriction \"open hours\"  set", null))
        assertEquals("the setting description of \"pay\" changed", said("$pay  description  \"Pays\"", "$pay  description  \"Pays now\""))
        assertEquals("the setting middleware of the agent changed", said("agent desk  middleware  none", "agent desk  middleware  \"Retry (kait)\""))
    }
}
