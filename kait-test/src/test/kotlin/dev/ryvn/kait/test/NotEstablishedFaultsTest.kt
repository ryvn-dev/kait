@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test

import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.ToolOrigin
import dev.ryvn.kait.ToolRetryPolicy
import dev.ryvn.kait.ToolsBuilder
import dev.ryvn.kait.WriteRepeat
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.manifest
import dev.ryvn.kait.start
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

/**
 * For each row of an agent's `notEstablished` that names faults, an application whose agent has the row and trusts what the
 * row says is open: each of those faults breaks a rule there.
 */
class NotEstablishedFaultsTest {
    private val covered = mutableSetOf<Pair<String, String>>()

    private fun faultsByRow(agent: SimpleAgent): Map<String, List<String>> =
        agent.manifest().getValue("notEstablished").jsonArray.map { it.jsonObject }.associate { row ->
            row.getValue("id").jsonPrimitive.content to row.getValue("faults").jsonArray.map { it.jsonPrimitive.content }
        }

    private suspend fun <A> breaks(
        row: String,
        history: String,
        rule: String,
        agent: (A) -> SimpleAgent,
        app: (ExecutionStore, CountingSystem) -> A,
        keyLifetime: Duration? = null,
        scenario: WriteScenario<A>.() -> Unit,
    ) {
        val fault = history.substringBefore('@')
        val rows = faultsByRow(agent(app(InMemoryExecutionStore(), CountingSystem())))
        assertContains(rows.keys, row)
        assertContains(rows.getValue(row), fault, row)
        val found = assertFailsWith<AssertionError>("$history breaks nothing for $row") {
            verifyWrites(
                { clock -> InMemoryExecutionStore(clock = clock) }, { app(store, system) }, keyLifetime,
                replay = listOf(history), budget = 0, scenario = scenario,
            )
        }
        assertContains(found.message.orEmpty(), "Broken rule: $rule.", message = row)
        covered += row to fault
    }

    private suspend fun till(
        row: String,
        history: String,
        rule: String,
        keyLifetime: Duration? = null,
        kept: Boolean = true,
        scenario: WriteScenario<Till>.() -> Unit = { call("pay") { it.pay() } },
        pay: ToolsBuilder<Unit>.(CountingSystem) -> Unit,
    ) = breaks(row, history, rule, Till::agent, { store, system -> Till(store, kept) { pay(system) } }, keyLifetime, scenario)

    @Test
    fun `each fault a row names breaks a rule in an application that trusts what is open there`() = runTest {
        for (history in listOf("lost@act#1", "late@act#1", "stop-in-flight@act#1")) {
            breaks("write-end-needs-a-person", history, FAILED_TOOK_EFFECT, PayoutsAssumingUnpaid::agent, ::PayoutsAssumingUnpaid) {
                call("request") { it.request("p1") }
                call("approve") { it.approve("p1", by = "ann") }
                recover { it.recover() }
            }
        }
        till("no-store", "stop-in-flight@act#1", ONE_KEY_TWICE, kept = false) { keyed(it) }
        for (history in listOf("again@pay#1", "asked-again@model#1")) {
            till("new-write-each-time", history, TWO_KEYS) { system ->
                writeTool<Payout>("pay", "Pays", { _, _ -> ToolDecision.Allow }, WriteRepeat.NewWrite) { _, _, key -> system.act(key, "paid") }
            }
        }
        till("key-lifetime", "again-later@pay#1", ONE_KEY_TWICE, keyLifetime = 24.hours) { keyed(it) }
        till(
            "key-lifetime", "key-over@pay again#1", ONE_KEY_TWICE, keyLifetime = 24.hours,
            scenario = {
                call("pay") { it.pay() }
                call("pay again") { it.pay() }
            },
        ) { keyed(it) }
        // The second request is of the same write here, so only a rule of the application's own sees it.
        till(
            "mcp-key-in-meta", "lost@act#1", PAID_ONCE,
            scenario = {
                call("pay") { it.pay() }
                invariant(PAID_ONCE) { assertEquals(1, system.effects.size) }
            },
        ) { importedFromServerWithoutKeys(it) }
        till("mcp-key-in-meta", "again@pay#1", TWO_KEYS) { importedFromServerWithoutKeys(it) }
        till("external-exceptions", "late@act#1", FAILED_TOOK_EFFECT) { system ->
            adapted { key ->
                try {
                    system.act(key, "paid")
                } catch (e: IOException) {
                    throw ToolException("pay", "not paid", e)
                }
            }
        }
        till("external-answers", "unsent@act#1", COMPLETED_TOOK_NONE) { system -> adapted { textOf(system, it) } }

        assertEquals(everyFaultOfARow(), covered.toSet(), "a row names a fault that no application here shows")
    }

    /** Each row and fault that the manifests of two agents name, one with everything a write can come from and one without a store. */
    private fun everyFaultOfARow(): Set<Pair<String, String>> {
        val system = CountingSystem()
        val brought = Till(InMemoryExecutionStore()) {
            importedFromServerWithoutKeys(system)
            writeTool<Payout>("anew", "Pays", { _, _ -> ToolDecision.Allow }, WriteRepeat.NewWrite) { _, _, _ -> "paid" }
        }
        val adapted = Till(InMemoryExecutionStore(), kept = false) { adapted { textOf(system, it) } }
        return listOf(brought.agent, adapted.agent).flatMap { faultsByRow(it).entries }
            .flatMapTo(mutableSetOf()) { (row, faults) -> faults.map { row to it } }
    }

    private fun ToolsBuilder<Unit>.keyed(system: CountingSystem) =
        writeTool<Payout>("pay", "Pays", { _, _ -> ToolDecision.Allow }, idempotencyKey = { payout, _ -> "pay-${payout.id}" }) { _, _, key ->
            system.act(key, "paid")
        }

    /** A write of a server that gives each request it gets a number of its own, and never reads the key sent with it. */
    private fun ToolsBuilder<Unit>.importedFromServerWithoutKeys(system: CountingSystem) {
        val requests = AtomicInteger()
        val imported = ToolsBuilder<Unit>().apply {
            externalTool("pay", "Pays", INPUT, true, ALLOW, KEY, ToolRetryPolicy.Transient()) { _, _, _ ->
                system.act("request-${requests.incrementAndGet()}", "paid")
            }
        }.build().single()
        add(imported.withOrigin(ToolOrigin.Mcp))
    }

    private fun ToolsBuilder<Unit>.adapted(send: suspend (String) -> String) =
        externalTool("pay", "Pays", INPUT, true, ALLOW, KEY) { _, _, key -> send(key) }

    /** An adapter that hands a failure on as a text, as many clients do. */
    private suspend fun textOf(system: CountingSystem, key: String): String = try {
        system.act(key, "paid")
    } catch (e: IOException) {
        "Error: ${e.message}"
    }

    private companion object {
        const val FAILED_TOOK_EFFECT = "A write stored as failed took no effect"
        const val COMPLETED_TOOK_NONE = "A write stored as completed took effect"
        const val ONE_KEY_TWICE = "One idempotency key takes effect once"
        const val PAID_ONCE = "p1 is paid once"
        const val TWO_KEYS = "The same business write is not made under two keys"

        val INPUT = buildJsonObject { put("type", "object") }
        val ALLOW: suspend (JsonObject, Unit) -> ToolDecision = { _, _ -> ToolDecision.Allow }
        val KEY: (JsonObject, Unit) -> String = { payout, _ -> "pay-${payout.getValue("id").jsonPrimitive.content}" }
    }
}

/**
 * Pays p1 each time it is asked to, in a run of its own. When it is not [kept], the agent has no store: the application
 * notes there what it was asked for, once, and that says nothing of the write.
 */
private class Till(private val store: ExecutionStore, private val kept: Boolean = true, pay: ToolsBuilder<Unit>.() -> Unit) {
    val agent: SimpleAgent = createAgent {
        model = FakeModel.byRound(FakeStep.toolCall("pay", """{"id":"p1"}"""), FakeStep.reply("Done."))
        if (kept) executionStore = store
        tools(pay)
    }

    suspend fun pay(): String {
        if (kept) {
            var request = 1
            while (store.loadRun("p1-$request") != null) request++
            agent.start("Pay p1.", runId = "p1-$request", owner = null)
        } else {
            val noted = store.loadRun("p1")?.run
            if (noted?.status == RunStatus.Finished) return "asked"
            val version = noted?.version ?: store.saveRun("p1", RunStatus.Running, JsonNull, RunSnapshot.NO_VERSION)
            agent.invoke("Pay p1.")
            store.saveRun("p1", RunStatus.Finished, JsonNull, version)
        }
        return "asked"
    }
}

/** Records an open payment as not made, without asking anyone. */
private class PayoutsAssumingUnpaid(store: ExecutionStore, system: CountingSystem) : Payouts(store, system) {
    override suspend fun settle(id: String, step: StepKey) = store.reconcileFailed(id, step, "not paid")
}
