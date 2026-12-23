@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.minutes

class ToolContractTest {
    @Serializable
    private class Order(val id: String)

    private fun contract(reads: List<String> = emptyList(), writes: List<String> = emptyList()) = ToolContract(
        module = "order-tools", reads = reads, writes = writes,
        guarantees = listOf("Another customer's order is never shown."), notGuaranteed = listOf("That a cancelled order is refunded."),
    )

    private fun ToolsBuilder<Unit>.find() = readTool<Order>("find", "Find an order") { _ -> "found" }

    private fun ToolsBuilder<Unit>.cancel(
        name: String = "cancel",
        retry: ToolRetryPolicy = ToolRetryPolicy.Never,
        approval: ToolApproval<Order, Unit>? = null,
    ) = writeTool<Order>(
        name, "Cancel an order",
        allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { order, _ -> order.id }, approval = approval, retry = retry,
    ) { _, _, _ -> "cancelled" }

    private fun ToolsBuilder<Unit>.approval(onlyWhen: (suspend (Order, Unit) -> Boolean)?): ToolApproval<Order, Unit> {
        val principal = { _: Order, _: Unit -> "ann" }
        val approvers: suspend (ApprovalRecord, String) -> Boolean = { _, by -> by == "bob" }
        return if (onlyWhen == null) {
            requireApproval(principal, principal, principal, approvers, 5.minutes)
        } else {
            requireApproval(principal, principal, principal, approvers, 5.minutes, onlyWhen = onlyWhen)
        }
    }

    private fun tools(register: ToolsBuilder<Unit>.() -> Unit): List<Tool> = ToolsBuilder<Unit>().apply(register).build()

    private fun refusal(contract: ToolContract, tools: List<Tool>): String =
        assertFailsWith<IllegalArgumentException> { contract.card(tools) }.message.orEmpty()

    @Test
    fun `the card says of a read and a write what follows from how they are registered`() {
        val card = contract(reads = listOf("find"), writes = listOf("cancel")).card(tools { find(); cancel() })
        assertEquals(
            """
            Tools of order-tools

            find: read
            - Stored step: no, except for a call made with callAfterApproval.
            - On resume: the call runs again, unless the turn had saved its result.
            - Run record: that a read was called and how it ended. Never the tool's name, arguments or result.

            cancel: write
            - Stored step: yes in a turn (start, resume, streamTurn), its start before the handler runs and its end after. No with invoke or stream.
            - On resume: a call with a stored end gives that result and does not run again. One that started and has no stored end does not run again either: the turn fails with KAIT-E126 until you reconcile it.
            - Repeated call: the handler gets an idempotency key derived from the call. The system it writes to has to drop the repeat.
            - Run record: that a write was called and how it ended. Never its arguments, result or idempotency key, and the tool's name only for a write of a child agent.

            Guaranteed by the module (its own word, not checked by Kait):
            - Another customer's order is never shown.

            Not guaranteed:
            - That a cancelled order is refunded.
            """.trimIndent(),
            card,
        )
    }

    @Test
    fun `the card follows the approval, the retries and the key choice the tool was registered with`() {
        val card = contract(writes = listOf("asks", "asks_some", "retried", "new_write")).card(
            tools {
                cancel("asks", approval = approval(onlyWhen = null))
                cancel("asks_some", approval = approval(onlyWhen = { _, _ -> true }))
                cancel("retried", retry = ToolRetryPolicy.Transient(maxAttempts = 4))
                writeTool<Order>("new_write", "Note", allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite) { _, _, _ -> "ok" }
            },
        )
        val sections = card.split("\n\n").associateBy { it.substringBefore(":") }
        assertContains(sections.getValue("asks"), "asks: write, a person approves every call\n")
        assertContains(sections.getValue("asks"), "invoke and stream refuse the call.")
        assertContains(sections.getValue("asks_some"), "asks_some: write, a person approves the calls its condition selects\n")
        assertContains(sections.getValue("retried"), "Retries: one call can run the handler up to 4 times.")
        assertContains(sections.getValue("new_write"), "Repeated call: a new write (WriteRepeat.NewWrite)")
    }

    @Test
    fun `a contract that disagrees with the registered tools gives no card and names the fix`() {
        assertEquals(
            "The tools do not match the contract of order-tools, so no card was made. Tool 'cancel' is a write, but the " +
                "contract lists it under reads: move it to writes, or register it with readTool if it changes nothing.",
            refusal(contract(reads = listOf("cancel")), tools { cancel() }),
        )
        assertContains(
            refusal(contract(writes = listOf("find")), tools { find() }),
            "Tool 'find' is a read, but the contract lists it under writes: move it to reads, or register it with writeTool",
        )
        val both = refusal(contract(reads = listOf("lookup")), tools { find() })
        assertContains(both, "Tool 'find' is not in the contract: add it to reads or writes")
        assertContains(both, "Tool 'lookup' is in the contract and was not passed: register it, or take it out of the contract.")
    }

    @Test
    fun `a contract that says too little or names a tool twice is not built`() {
        fun refused(build: () -> ToolContract) = assertFailsWith<IllegalArgumentException> { build() }.message.orEmpty()

        assertContains(refused { contract() }, "names no tool")
        assertContains(refused { contract(reads = listOf("find"), writes = listOf("find")) }, "names 'find' more than once")
        assertContains(refused { contract(reads = listOf(" ")) }, "blank entry")
        assertContains(refused { ToolContract(" ", listOf("find"), emptyList(), listOf("a"), listOf("b")) }, "needs module")
        assertContains(
            refused { ToolContract("m", reads = listOf("find"), guarantees = listOf("All is well."), notGuaranteed = emptyList()) },
            "one in notGuaranteed",
        )
    }
}
