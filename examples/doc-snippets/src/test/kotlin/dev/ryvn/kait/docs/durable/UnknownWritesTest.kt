@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.durable

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.settledBy
import dev.ryvn.kait.test.CountingSystem
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.PrintStream
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** The lines that durable-steps.md shows for a write whose outcome is not known, run against a turn. */
class UnknownWritesTest {
    @Serializable
    data class Payment(val order: String)

    private var now = Instant.parse("2026-01-05T10:00:00Z")
    private val store = InMemoryExecutionStore(
        clock = object : Clock() {
            override fun getZone(): ZoneId = ZoneOffset.UTC

            override fun withZone(zone: ZoneId?): Clock = this

            override fun instant(): Instant = now
        },
    )
    private val bank = CountingSystem()
    private val owner = TurnOwner("ann", "acme")
    private val step = StepKey("tool-call:0:0", 0)
    private val model = FakeModel { request ->
        val output = request.messages.filterIsInstance<Message.ToolOutput>().lastOrNull()
        if (output == null) {
            ModelResponse(Message.Assistant("", listOf(ToolCall("c1", "pay", buildJsonObject { put("order", "7") }))))
        } else {
            ModelResponse(Message.Assistant(output.text))
        }
    }
    private val agent = createAgent {
        model = this@UnknownWritesTest.model
        executionStore = store
        tools {
            writeTool<Payment>("pay", "Pays an order", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { payment, _ -> "pay:${payment.order}" }) { _, _, key ->
                bank.act(key, "receipt 7")
            }
        }
    }

    private suspend fun printed(block: suspend () -> Unit): List<String> {
        val bytes = ByteArrayOutputStream()
        val out = System.out
        System.setOut(PrintStream(bytes, true, Charsets.UTF_8))
        try {
            block()
        } finally {
            System.setOut(out)
        }
        return bytes.toString(Charsets.UTF_8).lines().filter { it.isNotBlank() }
    }

    @Test
    fun `a payment whose answer was lost is read, told, listed and settled as done`() = runTest {
        bank.loseNextAnswer()

        assertEquals(listOf("Not confirmed: pay:7, sent at 2026-01-05T10:00:00Z, NoCheck"), printed { pay(agent, "r1", owner) })
        assertTold(model)
        assertEquals(listOf("2026-01-05T10:00:00Z pay pay:7 of run r1"), printed { listOpen(store) })

        settleAsDone(agent, store, "r1", step, owner)

        val run = store.loadRun("r1")!!
        assertEquals(RunStatus.Finished, run.run.status)
        val settled = assertNotNull(run.steps.single { it.step == step }.settledBy)
        assertEquals(listOf<Any?>("ann@acme", "On the bank's list of today.", now), listOf(settled.by, settled.note, settled.at))
        assertEquals(1, bank.effects.size)
        assertEquals(emptyList(), printed { listOpen(store) })
    }

    @Test
    fun `a payment the bank never got is settled as not done once its lease is over`() = runTest {
        bank.failNext(IOException("connection reset"))
        printed { pay(agent, "r1", owner) }
        now = now.plus(Duration.ofHours(1))

        settleAsNotDone(store, "r1", step)

        assertEquals("ann@acme", store.loadRun("r1")!!.steps.single().settledBy?.by)
        assertEquals(emptyList(), store.loadRun("r1")!!.outcomeUnknown)
    }
}
