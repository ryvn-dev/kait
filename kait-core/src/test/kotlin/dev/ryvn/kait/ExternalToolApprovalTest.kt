@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** `externalTool(..., approval = ...)`: a person approves a write registered from a JSON schema, by its arguments. */
class ExternalToolApprovalTest {
    private val store = InMemoryExecutionStore(clock = TestClock(at("10:00")))
    private val alice = Customer("alice")
    private val ops = CopyOnWriteArrayList<String>()
    private val schema = buildJsonObject { put("type", "object") }

    private fun ToolsBuilder<Customer>.approval(
        editable: Boolean = false,
        onlyWhen: (JsonObject, Customer) -> Boolean = { _, _ -> true },
    ): ToolApproval<JsonObject, Customer> = requireApproval(
        principal = { _, customer -> customer.principal },
        tenant = { _, _ -> "acme" },
        domainVersion = { arguments, _ -> "quote@${arguments.getValue("price").jsonPrimitive.int}" },
        approvers = { _, decidedBy -> decidedBy.startsWith("manager-") },
        expiresIn = 30.minutes,
        editable = editable,
        onlyWhen = onlyWhen,
    )

    private fun agent(script: TurnScript, approval: ToolsBuilder<Customer>.() -> ToolApproval<JsonObject, Customer>?): Agent<Customer> =
        createAgent<Customer> {
            model = script.model()
            executionStore = store
            tools {
                externalTool(
                    "create_booking", "Book a hotel", schema,
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { arguments, customer -> "book:${customer.principal}:${arguments["hotel"]}" },
                    approval = approval(),
                ) { arguments, _, key ->
                    ops += "$key at ${arguments["price"]}"
                    "booked"
                }
            }
        }

    @Test
    fun `an external write waits for a person who sees its arguments and runs once`() = runBlocking {
        val script = TurnScript(calls(book("c1", price = 900)))
        val pending = assertIs<Turn.AwaitingApproval>(agent(script) { approval() }.start("Book it", alice, "r1", owner = aliceOwner)).approvals.single()

        assertEquals(bookingArguments("hotel-1", 900), pending.arguments)
        assertEquals(listOf("alice", "acme", "quote@900"), pending.binding.run { listOf(principal, tenant, domainVersion) })
        assertEquals(emptyList(), ops)

        val done = agent(script) { approval() }.resume("r1", alice, aliceOwner, ApprovalDecision.approve(pending.approvalId, by = "manager-bob"))
        assertIs<Turn.Completed>(done)
        assertEquals(listOf("book:alice:\"hotel-1\" at 900"), ops)
    }

    @Test
    fun `a condition reads the arguments and no approval asks no one`() = runBlocking {
        val limit: ToolsBuilder<Customer>.() -> ToolApproval<JsonObject, Customer> =
            { approval { arguments, _ -> arguments.getValue("price").jsonPrimitive.int > 500 } }
        assertIs<Turn.Completed>(agent(TurnScript(calls(book("c1", price = 200))), limit).start("Book it", alice, "low", owner = aliceOwner))
        assertIs<Turn.AwaitingApproval>(agent(TurnScript(calls(book("c1", price = 900))), limit).start("Book it", alice, "high", owner = aliceOwner))
        assertIs<Turn.Completed>(agent(TurnScript(calls(book("c1", price = 900)))) { null }.start("Book it", alice, "none", owner = aliceOwner))
        assertEquals(2, ops.size)
    }

    @Test
    fun `an approver's changed arguments are the ones that run`() = runBlocking {
        val script = TurnScript(calls(book("c1", price = 900)))
        val editable: ToolsBuilder<Customer>.() -> ToolApproval<JsonObject, Customer> = {
            requireApproval(
                principal = { _, customer -> customer.principal },
                tenant = { _, _ -> "acme" },
                domainVersion = { _, _ -> "rates@1" },
                approvers = { _, _ -> true },
                expiresIn = 30.minutes,
                editable = true,
            )
        }
        val pending = assertIs<Turn.AwaitingApproval>(agent(script, editable).start("Book it", alice, "r1", owner = aliceOwner)).approvals.single()
        val decision = ApprovalDecision.approve(pending.approvalId, by = "manager-bob", arguments = bookingArguments("hotel-2", 400))
        assertIs<Turn.Completed>(agent(script, editable).resume("r1", alice, aliceOwner, decision))
        assertEquals(listOf("book:alice:\"hotel-2\" at 400"), ops)
    }

    @Test
    fun `an external write with an approval is refused by invoke`() = runBlocking {
        val refused = assertFailsWith<KaitConfigurationException> { agent(TurnScript(calls(book("c1")))) { approval() }.invoke("Book it", alice) }
        assertEquals("KAIT-E135", refused.code)
        assertEquals(emptyList(), ops)
    }

    @Test
    fun `an external read with an approval is refused when it is registered`() {
        val error = assertFailsWith<KaitConfigurationException> {
            ToolsBuilder<Customer>().apply {
                externalTool("search_hotels", "Find hotels", schema, writes = false, approval = approval()) { _, _, _ -> "hotel-1" }
            }
        }
        assertEquals("KAIT-E211", error.code)
        assertTrue("'search_hotels'" in error.message!!, error.message)
    }
}
