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
    private fun processAgent(bank: DedupingBank, idempotencyKey: ((Transfer, Unit) -> String)? = null) =
        createAgent {
            model = FakeModel.scripted()
            tools {
                readTool<Transfer>("quote", "Quote a transfer") { input -> "fee for ${input.amount}" }
                if (idempotencyKey == null) {
                    writeTool<Transfer>(
                        "transfer", "Send money",
                        allow = { _, _ -> ToolDecision.Allow },
                        repeat = WriteRepeat.NewWrite,
                    ) { input, _, key -> bank.transfer(input, key) }
                } else {
                    writeTool<Transfer>(
                        "transfer", "Send money",
                        allow = { _, _ -> ToolDecision.Allow },
                        idempotencyKey = idempotencyKey,
                    ) { input, _, key -> bank.transfer(input, key) }
                }
            }
        }

    @Test fun `a store backed scope refuses a NewWrite write outside durableStep before it runs`() = runTest {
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
            assertTrue("declares repeat = WriteRepeat.NewWrite" in message, message)
            assertTrue("pass idempotencyKey = { input, context -> ... }" in message, message)
            assertTrue("or call the write inside durableStep" in message, message)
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

    @Test fun `a NewWrite write inside durableStep and a read outside it still run in a store backed scope`() = runTest {
        val bank = DedupingBank()
        val store = InMemoryExecutionStore()
        val receipt = processAgent(bank).runScope(store, "run-42") {
            assertEquals("fee for 100", tools.call(ToolCall("q1", "quote", transfer("alice", 100)), 0, 1).text)
            durableStep("pay-alice", 1, boundTo = "pay-alice") { tools.call(ToolCall("c1", "transfer", transfer("alice", 100)), 0, 0).text }
        }
        assertEquals("receipt:alice:100", receipt)
        assertEquals(listOf("run-42:pay-alice@1:0:0"), bank.keys)
    }

    @Test fun `a write in a durableStep of an outer scope is still refused in an inner store backed scope`() = runTest {
        val bank = DedupingBank()
        val store = InMemoryExecutionStore()
        val outer = processAgent(bank)
        val refused = assertFailsWith<KaitConfigurationException> {
            outer.runScope(store, "outer") {
                durableStep("nested", 1, boundTo = "nested") {
                    processAgent(bank).runScope(store, "inner") {
                        tools.call(ToolCall("c1", "transfer", transfer("alice", 100)), 0, 0).text
                    }
                }
            }
        }
        assertEquals("KAIT-E218", refused.code)
        assertEquals(emptyList<Transfer>(), bank.executed)
    }

    @Test fun `a scope without a store keeps running a NewWrite write under its operation id`() = runTest {
        val bank = DedupingBank()
        var scopeRunId = ""
        val receipt = processAgent(bank).runScope {
            scopeRunId = runId
            tools.call(ToolCall("c1", "transfer", transfer("alice", 100)), 0, 0).text
        }
        assertEquals("receipt:alice:100", receipt)
        assertEquals(listOf("$scopeRunId:0:0"), bank.keys)
    }

    @Test fun `a durableStep rerun under a new version keys its write by the new version`() = runTest {
        val bank = DedupingBank()
        val store = InMemoryExecutionStore()
        assertFailsWith<UnknownToolOutcomeException> {
            processAgent(bank).runScope(store, "run-42") {
                durableStep<String>("pay", 1, boundTo = "pay") {
                    tools.call(ToolCall("c1", "transfer", transfer("alice", 100)), 0, 0)
                    error("crash before the step records its result")
                }
            }
        }
        val resumed = processAgent(bank).runScope(store, "run-42") {
            durableStep("pay", 2, boundTo = "pay") { tools.call(ToolCall("c9", "transfer", transfer("bob", 250)), 0, 0).text }
        }
        assertEquals(listOf("run-42:pay@1:0:0", "run-42:pay@2:0:0"), bank.keys)
        assertEquals("receipt:bob:250", resumed)
        assertEquals(listOf(Transfer("alice", 100), Transfer("bob", 250)), bank.executed)
    }

    @Test fun `two durableSteps calling a write at the same step and index get their own operation ids`() = runTest {
        val bank = DedupingBank()
        val store = InMemoryExecutionStore()
        val receipts = processAgent(bank).runScope(store, "run-42") {
            listOf(
                durableStep("pay-alice", 1, boundTo = "pay-alice") { tools.call(ToolCall("c1", "transfer", transfer("alice", 100)), 0, 0).text },
                durableStep("pay-bob", 1, boundTo = "pay-bob") { tools.call(ToolCall("c2", "transfer", transfer("bob", 250)), 0, 0).text },
            )
        }
        assertEquals(listOf("receipt:alice:100", "receipt:bob:250"), receipts)
        assertEquals(listOf("run-42:pay-alice@1:0:0", "run-42:pay-bob@1:0:0"), bank.keys)
        assertEquals(listOf(Transfer("alice", 100), Transfer("bob", 250)), bank.executed)
    }

    @Test fun `a declared key inside durableStep is passed on unchanged under the step's operation id`() = runTest {
        val bank = DedupingBank()
        val store = InMemoryExecutionStore()
        val key: (Transfer, Unit) -> String = { input, _ -> "transfer:${input.to}:${input.amount}" }
        val operationIds = mutableListOf<String>()
        val agent = createAgent {
            model = FakeModel.scripted()
            tools {
                writeTool<Transfer>(
                    "transfer", "Send money",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = key,
                ) { input, _, idempotencyKey -> bank.transfer(input, idempotencyKey) }
            }
            middleware {
                wrapToolCall { request, handler ->
                    operationIds += request.operationId
                    handler(request)
                }
            }
        }
        agent.runScope(store, "run-42") {
            durableStep("pay", 3, boundTo = "pay") { tools.call(ToolCall("c1", "transfer", transfer("alice", 100)), 2, 1).text }
        }
        assertEquals(listOf("transfer:alice:100"), bank.keys)
        assertEquals(listOf("run-42:pay@3:2:1"), operationIds)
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
