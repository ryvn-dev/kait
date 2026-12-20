@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@Serializable
private data class Transfer(val to: String, val amount: Int)

private class DedupingBank {
    val receipts = mutableMapOf<String, String>()
    val executed = mutableListOf<Transfer>()
    val keys = mutableListOf<String>()

    fun transfer(transfer: Transfer, key: String): String {
        keys += key
        receipts[key]?.let { return it }
        executed += transfer
        return "receipt:${transfer.to}:${transfer.amount}".also { receipts[key] = it }
    }
}

private fun transfer(to: String, amount: Int): JsonObject = buildJsonObject {
    put("to", to)
    put("amount", amount)
}

class ResumedOperationIdTest {
    private fun processAgent(bank: DedupingBank, idempotencyKey: ((Transfer, Unit) -> String)? = null) = createAgent {
        model = FakeModel.scripted()
        tools {
            readTool<Transfer>("quote", "Quote a transfer") { input -> "fee for ${input.amount}" }
            if (idempotencyKey == null) {
                writeTool<Transfer>("transfer", "Send money", allow = { _, _ -> ToolDecision.Allow }) { input, _, key ->
                    bank.transfer(input, key)
                }
            } else {
                writeTool<Transfer>(
                    "transfer", "Send money",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = idempotencyKey,
                ) { input, _, key -> bank.transfer(input, key) }
            }
        }
    }

    @Test fun `a store backed scope refuses an undeclared key write outside durableStep before it runs`() = runTest {
        val bank = DedupingBank()
        val store = InMemoryExecutionStore()
        val first = assertFailsWith<KaitConfigurationException> {
            processAgent(bank).runScope(store, "run-42") {
                tools.call(ToolCall("c1", "transfer", transfer("alice", 100)), 0, 0)
            }
        }
        val resumed = assertFailsWith<KaitConfigurationException> {
            processAgent(bank).runScope(store, "run-42") {
                tools.call(ToolCall("c9", "transfer", transfer("bob", 250)), 0, 0)
            }
        }
        for (refused in listOf(first, resumed)) {
            assertEquals("KAIT-E218", refused.code)
            val message = refused.message.orEmpty()
            assertTrue("declare idempotencyKey on the write tool or call it inside durableStep" in message, message)
            assertTrue("'transfer'" in message && "'run-42:0:0'" in message, message)
        }
        assertEquals(emptyList<String>(), bank.keys)
        assertEquals(emptyList<Transfer>(), bank.executed)
    }

    @Test fun `a declared key write in a store backed scope runs and a resumed run with other arguments gets its own key`() = runTest {
        val bank = DedupingBank()
        val store = InMemoryExecutionStore()
        val key: (Transfer, Unit) -> String = { input, _ -> "transfer:${input.to}:${input.amount}" }
        val first = processAgent(bank, key).runScope(store, "run-42") {
            tools.call(ToolCall("c1", "transfer", transfer("alice", 100)), 0, 0)
        }
        val resumed = processAgent(bank, key).runScope(store, "run-42") {
            tools.call(ToolCall("c9", "transfer", transfer("bob", 250)), 0, 0)
        }
        assertEquals("receipt:alice:100", first.text)
        assertEquals("receipt:bob:250", resumed.text)
        assertEquals(listOf(Transfer("alice", 100), Transfer("bob", 250)), bank.executed)
    }

    @Test fun `an undeclared key write inside durableStep and a read outside it still run in a store backed scope`() = runTest {
        val bank = DedupingBank()
        val store = InMemoryExecutionStore()
        val receipt = processAgent(bank).runScope(store, "run-42") {
            assertEquals("fee for 100", tools.call(ToolCall("q1", "quote", transfer("alice", 100)), 0, 1).text)
            durableStep("pay-alice", 1) { tools.call(ToolCall("c1", "transfer", transfer("alice", 100)), 0, 0).text }
        }
        assertEquals("receipt:alice:100", receipt)
        assertEquals(listOf("run-42:0:0"), bank.keys)
    }

    @Test fun `a write in a durableStep of an outer scope is still refused in an inner store backed scope`() = runTest {
        val bank = DedupingBank()
        val store = InMemoryExecutionStore()
        val outer = processAgent(bank)
        val refused = assertFailsWith<KaitConfigurationException> {
            outer.runScope(store, "outer") {
                durableStep("nested", 1) {
                    processAgent(bank).runScope(store, "inner") {
                        tools.call(ToolCall("c1", "transfer", transfer("alice", 100)), 0, 0).text
                    }
                }
            }
        }
        assertEquals("KAIT-E218", refused.code)
        assertEquals(emptyList<Transfer>(), bank.executed)
    }

    @Test fun `a scope without a store keeps running an undeclared key write under its operation id`() = runTest {
        val bank = DedupingBank()
        var scopeRunId = ""
        val receipt = processAgent(bank).runScope {
            scopeRunId = runId
            tools.call(ToolCall("c1", "transfer", transfer("alice", 100)), 0, 0).text
        }
        assertEquals("receipt:alice:100", receipt)
        assertEquals(listOf("$scopeRunId:0:0"), bank.keys)
    }

    @Test fun `current behaviour - a durableStep rerun under a new version reuses the old version's operation id`() = runTest {
        val bank = DedupingBank()
        val store = InMemoryExecutionStore()
        assertFailsWith<IllegalStateException> {
            processAgent(bank).runScope(store, "run-42") {
                durableStep<String>("pay", 1) {
                    tools.call(ToolCall("c1", "transfer", transfer("alice", 100)), 0, 0)
                    error("crash before the step records its result")
                }
            }
        }
        val resumed = processAgent(bank).runScope(store, "run-42") {
            durableStep("pay", 2) { tools.call(ToolCall("c9", "transfer", transfer("bob", 250)), 0, 0).text }
        }
        assertEquals(listOf("run-42:0:0", "run-42:0:0"), bank.keys)
        assertEquals("receipt:alice:100", resumed)
        assertEquals(listOf(Transfer("alice", 100)), bank.executed)
    }

    @Test fun `current behaviour - a declared key reused for other arguments after a restart is passed on unchanged`() = runTest {
        val bank = DedupingBank()
        val store = InMemoryExecutionStore()
        val key: (Transfer, Unit) -> String = { _, _ -> "order-7" }
        processAgent(bank, key).runScope(store, "run-42") {
            tools.call(ToolCall("c1", "transfer", transfer("alice", 100)), 0, 0)
        }
        val resumed = processAgent(bank, key).runScope(store, "run-42") {
            tools.call(ToolCall("c9", "transfer", transfer("bob", 250)), 0, 0)
        }
        assertEquals(listOf("order-7", "order-7"), bank.keys)
        assertEquals("receipt:alice:100", resumed.text)
        assertEquals(listOf(Transfer("alice", 100)), bank.executed)
    }
}
