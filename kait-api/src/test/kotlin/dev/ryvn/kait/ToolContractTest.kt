@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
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

    private fun refusal(contract: ToolContract, tools: List<Tool>, manifest: JsonObject? = null): String =
        assertFailsWith<IllegalArgumentException> { contract.card(tools, manifest) }.message.orEmpty()

    @Test
    fun `the card says of a read and a write what follows from how they are registered`() {
        val card = contract(reads = listOf("find"), writes = listOf("cancel")).card(tools { find(); cancel() })
        assertEquals(
            """
            Tools of order-tools

            find: read
            - Stored step: no, except for a call made with callAfterApproval. A readStep or durableStep stores what its block returns, not the call.
            - On resume: the call runs again, unless the turn had saved its result.
            - In the block of a readStep: runs again whenever the block does, until the step has a stored end.
            - Run record: that a read was called and how it ended. Never the tool's name, arguments or result.

            cancel: write
            - Stored step: yes in a turn (start, resume, streamTurn) and with callAfterApproval, its start before the handler runs and its end after. No with invoke, stream or a run scope's tools port.
            - On resume, a call with a stored end: gives that result and does not run again.
            - On resume, a call that started and has no stored end: does not run again, and the turn does not complete until you reconcile the call (KAIT-E126).
            - In the block of a readStep: refused with KAIT-E146 before its allow check, since the block may run again.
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
        val card = contract(writes = listOf("asks", "retried", "new_write")).card(
            tools {
                cancel("asks", approval = approval(onlyWhen = null))
                cancel("retried", retry = ToolRetryPolicy.Transient(maxAttempts = 4))
                writeTool<Order>("new_write", "Note", allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite) { _, _, _ -> "ok" }
            },
        )
        val sections = card.split("\n\n").associateBy { it.substringBefore(":") }
        assertContains(sections.getValue("asks"), "asks: write, a person approves every call\n")
        assertContains(sections.getValue("asks"), "invoke, stream and a run scope's tools port refuse the call.")
        assertFalse("rule" in sections.getValue("asks"))
        assertContains(sections.getValue("retried"), "Retries: one call can run the handler up to 4 times.")
        assertContains(sections.getValue("new_write"), "Repeated call: a new write (WriteRepeat.NewWrite)")
    }

    @Test
    fun `the card of a write with a rule says that a rule decides, what it counts and where its reason is read`() {
        fun card(rule: ToolsBuilder<Unit>.() -> ToolApproval<Order, Unit>) =
            contract(writes = listOf("cancel")).card(tools { cancel(approval = rule()) }).split("\n\n")[1]

        val turnRule = card {
            requireApproval(
                { _, _ -> "ann" }, { _, _ -> "acme" }, { _, _ -> "1" }, { _, by -> by == "bob" }, 5.minutes,
                because = { _, earlier -> "Cancels ${earlier.size + 1} orders." }, onlyWhen = { _, _, earlier -> earlier.size > 2 },
            )
        }
        assertEquals(
            """
            cancel: write, a rule decides which calls a person approves
            - Approval: in a turn, a rule decides which calls need a person, counting the turn's earlier calls of this tool. A call it throws for needs one too. It writes its reason for each call: the approver reads it as PendingApproval.because.
            - Stored step: yes in a turn (start, resume, streamTurn) and with callAfterApproval, its start before the handler runs and its end after. invoke, stream and a run scope's tools port refuse the call.
            - On resume, a call with a stored end: gives that result and does not run again.
            - On resume, a call that started and has no stored end: does not run again, and the turn does not complete until you reconcile the call (KAIT-E126).
            - On resume, while a call of the reply waits for a person: no write of that reply runs, and the turn waits again.
            - On resume, a call a person was asked about: runs only under an approval that has not expired, and only for the principal, tenant and domain version it was given for.
            - On resume, a call the rule let through: the rule is asked again as long as no write of the reply has started. It can add a person and never takes one away.
            - In the block of a readStep: refused with KAIT-E146 before its allow check, since the block may run again.
            - Repeated call: the handler gets an idempotency key derived from the call. The system it writes to has to drop the repeat.
            - Run record: that a write was called and how it ended. Never its arguments, result or idempotency key, and the tool's name only for a write of a child agent.
            """.trimIndent(),
            turnRule,
        )

        val callRule = card { approval(onlyWhen = { _, _ -> true }) }
        assertContains(callRule, "from each call alone. A call it throws for needs one too. The approver gets no reason: PendingApproval.because is null.")
        assertContains(callRule, "On resume, a call the rule let through: the stored answer holds, and the rule is not asked again.")
    }

    private fun manifest(tools: String, limits: String): JsonObject =
        Json.parseToJsonElement("""{"tools":[$tools],"limits":{$limits}}""").jsonObject

    @Test
    fun `the card of a write with a limit over every run says what is counted and which calls do not run`() {
        fun section(approval: Boolean): String = contract(writes = listOf("pay")).card(
            tools {
                writeTool<Order>(
                    "pay", "Pay an order", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { order, _ -> order.id },
                    approval = if (approval) approval(onlyWhen = { _, _ -> false }) else null,
                    limits = listOf(limitTotal(10_000, key = { _, _ -> "today" }, amount = { _, _ -> 1 }), limitTotal(90_000, key = { _, _ -> "month" }, amount = { _, _ -> 1 })),
                ) { _, _, _ -> "paid" }
            },
        ).split("\n\n")[1]
        val counted = "- Limit over every run: at most 10000 (total:pay#1), at most 90000 (total:pay#2), each for one key. A call holds its " +
            "amount when it starts, uses it when it completes and gives it back when it fails; with an unknown outcome it keeps it " +
            "until the call is reconciled. "

        val alone = section(approval = false)
        assertContains(alone, counted + "A call that would go over does not run, and the model reads why.\n")
        assertContains(alone, "its end after. invoke, stream and a run scope's tools port refuse the call.\n")
        assertContains(
            section(approval = true),
            counted + "A call that would go over waits for a person, who reads that in PendingApproval.because.\n",
        )
    }

    @Test
    fun `a card given the agent's manifest names each limit that counts the tool's calls`() {
        val contract = contract(reads = listOf("find"), writes = listOf("cancel"))
        val registered = tools { find(); cancel() }
        val both = """{"name":"find"},{"name":"cancel"}"""
        fun limit(name: String, max: Int) = """{"name":"$name","scope":"turn","max":$max}"""

        assertFalse("Call limit" in contract.card(registered))

        val capped = contract.card(
            registered,
            manifest(both, """"declared":[${limit("maxSteps", 10)},${limit("toolCalls:cancel#1", 3)},${limit("toolCalls:cancelled#1", 4)}]"""),
        )
        assertContains(capped, "find: read\n- Call limit: none in the agent's manifest.\n")
        assertContains(
            capped,
            "cancel: write\n- Call limit: 3 of this tool in one turn (toolCalls:cancel#1), counted on over a resume. A call over " +
                "a limit does not run, and the turn ends with KAIT-E102.\n",
        )
        assertContains(
            contract.card(registered, manifest(both, """"declared":[${limit("toolCalls#1", 9)},${limit("toolCalls:find#2", 2)}]""")),
            "find: read\n- Call limit: 9 of all tools in one turn (toolCalls#1), 2 of this tool in one turn (toolCalls:find#2), counted",
        )
    }

    @Test
    fun `a card given the agent's manifest says when an approver may change the arguments`() {
        val contract = contract(writes = listOf("cancel"))
        val registered = tools { cancel(approval = approval(onlyWhen = null)) }
        fun withApproval(approval: String) = manifest("""{"name":"cancel"$approval}""", """"declared":[]""")

        assertFalse("Approver's changes" in contract.card(registered))
        assertContains(
            contract.card(registered, withApproval(""","approval":{"editable":true}""")),
            "- Approver's changes: an approver may approve the call with other arguments. They run in place of the model's, " +
                "once, for the same principal, tenant and domain version.\n",
        )
        assertContains(
            contract.card(registered, withApproval(""","approval":{"editable":false}""")),
            "- Approver's changes: none. An approval with other arguments is refused with KAIT-E140 and no decision is recorded.\n",
        )
        assertEquals(
            "The manifest lists tool 'cancel' without approval.editable, so no card was made. Pass agent.manifest() of the " +
                "agent the tools are registered in.",
            refusal(contract, registered, withApproval("")),
        )
        assertFalse(
            "Approver's changes" in contract(writes = listOf("cancel")).card(tools { cancel() }, withApproval("")),
        )
    }

    @Test
    fun `a manifest that says nothing of the tools gives no card and names the fix`() {
        val contract = contract(reads = listOf("find"))
        fun refused(manifest: JsonObject) =
            assertFailsWith<IllegalArgumentException> { contract.card(tools { find() }, manifest) }.message.orEmpty()

        assertEquals(
            "The manifest is of an agent without tool 'find', so no card was made. Pass agent.manifest() of the agent the " +
                "tools are registered in.",
            refused(manifest("""{"name":"other"}""", """"declared":[]""")),
        )
        assertContains(refused(manifest("""{"name":"find"}""", "")), "The manifest has no limits.declared, so no card was made.")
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
