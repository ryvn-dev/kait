@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import java.io.IOException
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs

/** What a [ToolContract] card says of a stored step and a resume is what a turn that stops and goes on does. */
class ToolContractResumeTest {
    @Serializable
    private class Order(val id: String)

    private val store = InMemoryExecutionStore()
    private val owner = TurnOwner(principal = "alice", tenant = "acme")
    private var reads = 0
    private var payments = 0

    private fun ToolsBuilder<Unit>.orderTools() {
        readTool<Order>("look_up", "Look up an order") { _ -> "open".also { reads++ } }
        writeTool<Order>(
            "pay", "Pay an order", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { order, _ -> order.id },
        ) { _, _, _ ->
            payments++
            throw IOException("connection reset")
        }
    }

    private fun agent() = createAgent<Unit> {
        model = FakeModel { request ->
            val answered = request.messages.any { it is Message.ToolOutput }
            val arguments = buildJsonObject { put("id", "order-7") }
            ModelResponse(
                if (answered) {
                    Message.Assistant("done")
                } else {
                    Message.Assistant("", listOf(ToolCall("c1", "look_up", arguments), ToolCall("c2", "pay", arguments)))
                },
            )
        }
        maxRetries = 0
        executionStore = store
        tools { orderTools() }
    }

    @Test
    fun `a resumed turn does with a read and a write what their card says`() = runBlocking {
        val card = ToolContract(
            "order-tools", reads = listOf("look_up"), writes = listOf("pay"),
            guarantees = listOf("An order is paid once."), notGuaranteed = listOf("A refund."),
        ).card(ToolsBuilder<Unit>().apply { orderTools() }.build())
        assertContains(card, "look_up: read\n- Stored step: no, except")
        assertContains(card, "pay: write\n- Stored step: yes in a turn")

        assertFailsWith<ExecutionConflictException> { agent().start("Pay order-7", Unit, "r1", owner = owner) }
        assertEquals(listOf(StepKey("tool-call:0:1", 0)), store.loadRun("r1")!!.steps.map { it.step })

        val open = assertFailsWith<ExecutionConflictException> { agent().resume("r1", Unit, owner) }
        assertEquals("KAIT-E126", open.code)
        assertEquals(1 to 1, reads to payments)

        store.reconcileCompleted("r1", StepKey("tool-call:0:1", 0), "paid")
        assertIs<Turn.Completed>(agent().resume("r1", Unit, owner))
        assertEquals(2 to 1, reads to payments)

        val record = store.runRecord("r1").toString()
        for (kept in listOf("look_up", "\"pay\"", "order-7", "paid")) assertFalse(kept in record, kept)
    }
}
