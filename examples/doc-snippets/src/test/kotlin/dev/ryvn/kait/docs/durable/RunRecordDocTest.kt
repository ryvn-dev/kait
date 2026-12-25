@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.durable

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.runScope
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RunRecordDocTest {
    private val doc = File("../../docs/durable-steps.md").readText()

    @Test
    fun `durable steps doc prints the record of a run that stopped in a step, as the run shows it`() = runTest {
        val store = InMemoryExecutionStore(clock = Clock.fixed(Instant.parse("2027-03-01T09:00:00Z"), ZoneOffset.UTC))
        val agent = createAgent { model = FakeModel.scripted() }
        val entered = CompletableDeferred<Unit>()
        // The process stops while the card is charged: the step is started, and nothing ends it.
        val charging = launch {
            agent.runScope(store, "order-7") {
                durableStep<String>("charge-card", 1, boundTo = "order-7") {
                    entered.complete(Unit)
                    awaitCancellation()
                }
            }
        }
        entered.await()

        val printed = ByteArrayOutputStream()
        val out = System.out
        System.setOut(PrintStream(printed, true, Charsets.UTF_8))
        try {
            showRecord(store)
        } finally {
            System.setOut(out)
        }
        charging.cancelAndJoin()

        // The record's id is random, and the configuration holds the version of Kait: the page shows one of each.
        val recordId = store.runRecord("order-7")["recordId"]!!.jsonPrimitive.content
        val config = Regex("\"config\":\"([0-9a-f]{64})\"")
        val shown = Regex("```text\n(\\{\"summary\".*?)\n```", RegexOption.DOT_MATCHES_ALL).find(doc)?.groupValues?.get(1)
            ?: error("docs/durable-steps.md shows no printed record")
        val documentedId = Regex("\"recordId\":\"([0-9a-f-]{36})\"").find(shown)!!.groupValues[1]
        assertEquals(1, config.findAll(printed.toString(Charsets.UTF_8)).map { it.value }.toSet().size, "one agent has one configuration")
        val actual = printed.toString(Charsets.UTF_8).trimEnd().replace(recordId, documentedId).replace(config, config.find(shown)!!.value)
        assertEquals(shown, actual)
        assertTrue(doc.contains("println(store.runRecord(\"order-7\"))"))
    }

    @Test
    fun `durable steps doc says what to do for every next word the summary can show`() {
        val section = doc.substringAfter("## What happened to this run?").substringBefore("\n## ")
        listOf("reconcile", "wait", "inspect", "decide", "resume", "done").forEach { word ->
            assertTrue(section.contains("- `$word`:"), "no line for next word $word")
        }
    }
}
