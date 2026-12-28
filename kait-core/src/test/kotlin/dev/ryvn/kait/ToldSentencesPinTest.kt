@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.ChildCharge
import dev.ryvn.kait.core.ChildReceipt
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.InMemoryFileStore
import dev.ryvn.kait.core.TurnCheckpoint
import dev.ryvn.kait.core.childRunId
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.serializer
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@Serializable
private data class PinQuote(val amount: Int, val currency: String)

@Serializable
private data class PinLookup(val q: String = "")

@Serializable
private data class PinRefund(val order: String, val amount: Long)

@Serializable
private data class PinOrder(val id: String)

@Serializable
private data class PinDump(val of: String, val offset: Int = 0)

@Serializable
private data class PinDraw(val what: String)

private fun FakeModel.lastToolOutput(): String =
    requests.last().messages.filterIsInstance<Message.ToolOutput>().last().text

private fun TurnScript.lastToolOutput(): String =
    requests.last().messages.filterIsInstance<Message.ToolOutput>().last().text

private fun FakeModel.repairAt(index: Int): String =
    requests[index].messages.filterIsInstance<Message.User>().last().text

/** Exact text of the sentences Kait itself tells the model, one pin per sentence. */
class ToldSentencesPinTest {
    private val alice = Customer("alice")

    @Test
    fun `structured repair after a reply with no JSON object`() = runTest {
        val model = FakeModel.scripted("not json", """{"amount":3,"currency":"EUR"}""")
        val agent = createAgent { this.model = model }

        agent.invoke<PinQuote>("Quote")

        assertEquals(
            "Your previous reply contained no JSON object. Reply with only the JSON object matching the " +
                "required schema, no other text and no tool calls.",
            model.repairAt(1),
        )
    }

    @Test
    fun `structured repair after a reply that is not valid JSON`() = runTest {
        val model = FakeModel.scripted(
            """{"amount":3,"currency":"EUR"} {"amount":4,"currency":"EUR"}""",
            """{"amount":3,"currency":"EUR"}""",
        )
        val agent = createAgent { this.model = model }

        agent.invoke<PinQuote>("Quote")

        assertEquals(
            "Your previous reply was not valid JSON (several JSON objects in the reply; reply with one JSON " +
                "object). Reply with only the JSON object, using quoted keys and double-quoted strings, no other " +
                "text and no tool calls.",
            model.repairAt(1),
        )
    }

    @Test
    fun `structured repair after a domain validation failure`() = runTest {
        val output = StructuredOutput(serializer<PinQuote>()) { quote ->
            if (quote.amount < 0) "amount must not be negative" else null
        }
        val model = FakeModel.scripted("""{"amount":-1,"currency":"EUR"}""", """{"amount":3,"currency":"EUR"}""")
        val agent = createAgent { this.model = model }

        agent.invokeStructuredOutput("Quote", Unit, output)

        assertEquals(
            "Your previous reply was valid JSON but failed validation (domain validation failed: amount must " +
                "not be negative). Correct the values and reply with only the JSON object, no other text and no " +
                "tool calls.",
            model.repairAt(1),
        )
    }

    @Test
    fun `structured repair after a truncated reply`() = runTest {
        val model = FakeModel.ofSteps(
            FakeStep.Reply("""{"amount":3""", finishReason = FinishReason.Length),
            FakeStep.Reply("""{"amount":3,"currency":"EUR"}"""),
        )
        val agent = createAgent { this.model = model }

        agent.invoke<PinQuote>("Quote")

        assertEquals(
            "Your previous reply was truncated before the JSON object was complete. Reply again with only the " +
                "complete JSON object, as compactly as possible, no other text and no tool calls.",
            model.repairAt(1),
        )
    }

    @Test
    fun `structured repair after a tool call during repair`() = runTest {
        val model = FakeModel.ofSteps(
            FakeStep.Reply("bad"),
            FakeStep.toolCall("lookup"),
            FakeStep.Reply("""{"amount":3,"currency":"EUR"}"""),
        )
        val agent = createAgent {
            this.model = model
            structuredRepairAttempts = 2
            tools { readTool<PinLookup>("lookup", "Lookup") { "found" } }
        }

        agent.invoke<PinQuote>("Quote")

        assertEquals(
            "Your previous reply did not match the required schema (tool calls are not allowed while repairing " +
                "structured output). Reply with only the JSON object matching the schema, no other text and no " +
                "tool calls.",
            model.repairAt(2),
        )
    }

    @Test
    fun `tool calls of a rejected answer are told they were not executed`() = runTest {
        val model = FakeModel.ofSteps(FakeStep.toolCall("lookup"), FakeStep.reply("ok"))
        val agent = createAgent {
            this.model = model
            tools { readTool<PinLookup>("lookup", "Lookup") { "found" } }
            middleware {
                afterModel { state ->
                    val answer = state.messages.lastOrNull() as? Message.Assistant
                    if (answer != null && answer.toolCalls.isNotEmpty()) reask("do not call tools")
                    state
                }
            }
        }

        agent.invoke("q")

        assertEquals("Not executed: the answer was rejected. Answer the feedback first.", model.lastToolOutput())
    }

    @Test
    fun `a tool call of a truncated reply is refused in the loop`() = runTest {
        val model = FakeModel.ofSteps(
            FakeStep.ToolCallStep(name = "lookup", finishReason = FinishReason.Length),
            FakeStep.reply("done"),
        )
        val agent = createAgent {
            this.model = model
            tools { readTool<PinLookup>("lookup", "Lookup") { "found" } }
        }

        agent.invoke("q")

        assertEquals(
            "Error: Model output was truncated (finishReason=LENGTH) during tool call 'lookup', so it was not " +
                "executed. Call the tool again with complete arguments.",
            model.lastToolOutput(),
        )
    }

    @Test
    fun `a tool call of a truncated reply is denied through the tool port`() = runTest {
        val arguments = buildJsonObject { put("id", "order-7") }
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.ToolCallStep(name = "refund", arguments = arguments, finishReason = FinishReason.Length),
            )
            tools {
                writeTool<PinOrder>(
                    "refund", "Refund an order",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { input, _ -> "refund:${input.id}" },
                ) { _, _, _ -> "refunded" }
            }
        }

        val result = agent.runScope(Unit) {
            val response = model.complete(ModelPortRequest(listOf(Message.User("refund"))).withTools(tools.tools))
            tools.call(response.message.toolCalls.single(), step = 0, index = 0)
        }

        assertEquals(
            "Error: tool call denied: the model reply that made this call was truncated (finishReason=LENGTH), " +
                "so its arguments may be incomplete; ask the model again",
            result.text,
        )
    }

    @Test
    fun `an unknown tool call is refused with the tools on offer`() = runTest {
        val model = FakeModel.ofSteps(FakeStep.toolCall("nope"), FakeStep.reply("done"))
        val agent = createAgent {
            this.model = model
            tools { readTool<PinLookup>("lookup", "Lookup") { "found" } }
        }

        agent.invoke("q")

        assertEquals("Error: Unknown tool 'nope'. Tools you can call: lookup.", model.lastToolOutput())
    }

    @Test
    fun `a read tool that times out inside itself`() = runBlocking {
        val model = FakeModel.ofSteps(FakeStep.toolCall("lookup"), FakeStep.reply("done"))
        val agent = createAgent {
            this.model = model
            tools {
                readTool<PinLookup>("lookup", "Lookup") {
                    withTimeout(10.milliseconds) {
                        delay(1.seconds)
                        "found"
                    }
                }
            }
        }

        agent.invoke("q")

        assertEquals(
            "Error: Tool 'lookup' timed out (Timed out waiting for 10 ms). Call it again with arguments that " +
                "make it do less, such as a smaller range: the same request is likely to time out again.",
            model.lastToolOutput(),
        )
    }

    @Test
    fun `a read tool cancelled while its run is still active`() = runTest {
        val model = FakeModel.ofSteps(FakeStep.toolCall("lookup"), FakeStep.reply("done"))
        val agent = createAgent {
            this.model = model
            tools {
                readTool<PinLookup>("lookup", "Lookup") {
                    throw CancellationException("socket closed by the client library")
                }
            }
        }

        agent.invoke("q")

        assertEquals(
            "Error: Tool 'lookup' was cancelled while its run was still active (socket closed by the client library).",
            model.lastToolOutput(),
        )
    }

    @Test
    fun `a call over its stored limit is refused`() = runBlocking {
        val store = InMemoryExecutionStore(clock = TestClock(at("10:00")))
        fun refund(id: String, amount: Long) =
            ToolCall(id, "refund", buildJsonObject { put("order", id); put("amount", amount) })
        val script = TurnScript(calls(refund("a", 60), refund("b", 60)))
        val agent = createAgent<Customer> {
            model = script.model()
            executionStore = store
            tools {
                writeTool<PinRefund>(
                    "refund", "Refund an order",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { input, _ -> "refund:${input.order}" },
                    limits = listOf(
                        limitTotal(100, key = { _, customer -> "refunds/${customer.principal}" }, amount = { input, _ -> input.amount }),
                    ),
                ) { input, _, _ -> "refunded ${input.amount}" }
            }
        }

        val turn = assertIs<Turn.Completed>(agent.start("Refund them", alice, "r1", owner = aliceOwner))

        assertEquals(
            "Error: tool call denied: the call did not run and nothing was done. It counts 60 toward a limit of " +
                "100 over every run, and less than 60 of the limit is left. Tell the user that it was not done. " +
                "Do not call again with a smaller amount or with several smaller ones: every call counts toward " +
                "the same limit.",
            turn.result.messages.filterIsInstance<Message.ToolOutput>().last().text,
        )
    }

    private suspend fun pausedBooking(
        desk: TurnDesk,
        store: ExecutionStore,
        script: TurnScript,
        editable: Boolean = true,
    ): PendingApproval = assertIs<Turn.AwaitingApproval>(
        desk.agent(script.model(), store, lease = 2.minutes, editable = editable)
            .start("Book", context = alice, runId = "r1", owner = aliceOwner),
    ).approvals.single()

    @Test
    fun `a call run with an approver's changed arguments says so first`() = runBlocking {
        val desk = TurnDesk()
        val store = InMemoryExecutionStore(clock = TestClock(at("10:00")))
        val script = TurnScript(calls(book("c1", hotel = "hotel-1")))
        val pending = pausedBooking(desk, store, script)

        desk.agent(script.model(), store, lease = 2.minutes, editable = true).resume(
            "r1", alice, aliceOwner,
            ApprovalDecision.approve(pending.approvalId, by = "manager-bob", arguments = bookingArguments("hotel-2", 200)),
        )

        assertEquals(
            "Note: an approver changed this call's arguments before approving it, so the tool ran with " +
                "{\"hotel\":\"hotel-2\",\"price\":200} instead of the arguments in your call. This was intended; " +
                "do not repeat your original call.\n\nbooked hotel-2 for 200",
            script.lastToolOutput(),
        )
    }

    @Test
    fun `a changed call that is refused says so first`() = runBlocking {
        val desk = TurnDesk()
        val store = InMemoryExecutionStore(clock = TestClock(at("10:00")))
        val script = TurnScript(calls(book("c1", hotel = "hotel-1")))
        val pending = pausedBooking(desk, store, script)
        desk.allowBooking = { request ->
            if (request.hotel == "hotel-2") ToolDecision.Deny("hotel-2 is closed") else ToolDecision.Allow
        }

        desk.agent(script.model(), store, lease = 2.minutes, editable = true).resume(
            "r1", alice, aliceOwner,
            ApprovalDecision.approve(pending.approvalId, by = "manager-bob", arguments = bookingArguments("hotel-2", 200)),
        )

        assertEquals(
            "Note: an approver changed this call's arguments to {\"hotel\":\"hotel-2\",\"price\":200} before " +
                "approving it, and the call with them was refused, so nothing ran.\n\n" +
                "Error: tool call denied: hotel-2 is closed",
            script.lastToolOutput(),
        )
    }

    @Test
    fun `an approval whose binding an earlier write moved no longer matches`() = runBlocking {
        val desk = TurnDesk()
        desk.bookingChangesCatalog = true
        val store = InMemoryExecutionStore(clock = TestClock(at("10:00")))
        val script = TurnScript(calls(book("c1", hotel = "hotel-1"), book("c2", hotel = "hotel-2")))
        val paused = assertIs<Turn.AwaitingApproval>(
            desk.agent(script.model(), store).start("Book both", context = alice, runId = "r1", owner = aliceOwner),
        )
        paused.approvals.forEach { store.decideApproval("r1", it.approvalId, approved = true, decidedBy = "manager-bob") }

        val done = assertIs<Turn.Completed>(desk.agent(script.model(), store).resume("r1", alice, aliceOwner))

        assertEquals(
            "Error: tool call denied: KAIT-E126: the approval of this call no longer matches it: its principal, " +
                "tenant or domain version changed after an earlier write of this step ran, so it did not run. Ask " +
                "for it again if it is still wanted.",
            done.result.messages.filterIsInstance<Message.ToolOutput>().last().text,
        )
    }

    @Test
    fun `changed arguments for a tool not declared editable are refused`() = runBlocking {
        val desk = TurnDesk()
        val store = InMemoryExecutionStore(clock = TestClock(at("10:00")))
        val script = TurnScript(calls(book("c1")))
        val pending = pausedBooking(desk, store, script)
        desk.agent(script.model(), store, lease = 2.minutes, editable = true)
            .decide(
                "r1", aliceOwner,
                ApprovalDecision.approve(pending.approvalId, by = "manager-bob", arguments = bookingArguments("hotel-2", 200)),
            )

        desk.agent(script.model(), store, lease = 2.minutes, editable = false).resume("r1", alice, aliceOwner)

        assertEquals(
            "Error: tool call denied: approval '${pending.approvalId}' was given with changed arguments, but tool " +
                "'create_booking' is not declared editable here, so the call did not run. Ask for it again if it " +
                "is still wanted.",
            script.lastToolOutput(),
        )
    }

    @Test
    fun `changed arguments that act on another domain version are refused`() = runBlocking {
        val desk = TurnDesk()
        val store = InMemoryExecutionStore(clock = TestClock(at("10:00")))
        val script = TurnScript(calls(book("c1")))
        val pending = pausedBooking(desk, store, script)

        desk.agent(script.model(), store, lease = 2.minutes, editable = true).resume(
            "r1", alice, aliceOwner,
            ApprovalDecision.approve(pending.approvalId, by = "manager-bob", arguments = bookingArguments("hotel-1", 150)),
        )

        assertEquals(
            "Error: tool call denied: the arguments an approver gave in approval '${pending.approvalId}' make the " +
                "call act for another principal, tenant or domain version than the one approved, so it did not " +
                "run. Ask for it again if it is still wanted.",
            script.lastToolOutput(),
        )
    }

    @Test
    fun `a call whose approver the rule no longer accepts is refused once writes run`() = runBlocking {
        val store = InMemoryExecutionStore(clock = TestClock(at("10:00")))
        var managerAccepted = true
        val script = TurnScript(calls(note("c1", "first"), note("c2", "second")))
        val agent = createAgent<Customer> {
            model = script.model()
            executionStore = store
            tools {
                writeTool<TurnNote>(
                    "add_note", "Note something on the booking",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { input, _ -> "note:${input.text}" },
                    approval = requireApproval(
                        principal = { _, customer -> customer.principal },
                        tenant = { _, _ -> "acme" },
                        domainVersion = { _, _ -> "v1" },
                        approvers = { _, decidedBy -> managerAccepted && decidedBy == "manager" },
                        expiresIn = 30.minutes,
                    ),
                ) { input, _, _ ->
                    if (input.text == "first") managerAccepted = false
                    "noted ${input.text}"
                }
            }
        }
        val paused = assertIs<Turn.AwaitingApproval>(agent.start("Note both", alice, "r1", owner = aliceOwner))
        paused.approvals.forEach { store.decideApproval("r1", it.approvalId, approved = true, decidedBy = "manager") }

        val done = assertIs<Turn.Completed>(agent.resume("r1", alice, aliceOwner))

        assertEquals(
            listOf(
                "noted first",
                "Error: tool call denied: KAIT-E126: this call has no approval that permits it now, so it did not run.",
            ),
            done.result.messages.filterIsInstance<Message.ToolOutput>().map { it.text },
        )
    }

    @Test
    fun `a delegation without exactly one message is denied`() = runBlocking {
        val shop = Shop()
        val store = InMemoryExecutionStore()
        val script = TurnScript(calls(delegate("p1", message = " ")))

        shop.parent(store, shop.child(store), model = script.model()).start("Reserve", alice, "r1", owner = aliceOwner)

        assertEquals(
            "Error: tool call denied: call stock with exactly one field, a non-blank \"message\" holding the whole task",
            script.lastToolOutput(),
        )
    }

    @Test
    fun `the delegation message field is described to the parent model`() = runBlocking {
        val shop = Shop()
        val store = InMemoryExecutionStore()
        var captured: ModelRequest? = null
        shop.onParentModel = { captured = it }

        shop.parent(store, shop.child(store)).start("Reserve", alice, "r1", owner = aliceOwner)

        val spec = captured!!.tools.single { it.name == "stock" }
        assertEquals(
            "The whole task for the agent: it sees nothing else of this conversation.",
            spec.parameters["properties"]!!.jsonObject["message"]!!.jsonObject["description"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun `a delegation beside another call runs none of the step`() = runBlocking {
        val shop = Shop()
        val store = InMemoryExecutionStore()
        val script = TurnScript(calls(delegate("p1"), delegate("p2")))

        val turn = assertIs<Turn.Completed>(
            shop.parent(store, shop.child(store), model = script.model()).start("Reserve", alice, "r1", owner = aliceOwner),
        )

        val refusal = "Error: KAIT-E135: 'stock' hands work to another agent and must be the only tool call of its " +
            "step, so none of the 2 calls of this step ran. Call 'stock' again on its own, and the other tools " +
            "in a later step."
        assertEquals(
            listOf(refusal, refusal),
            turn.result.messages.filterIsInstance<Message.ToolOutput>().map { it.text },
        )
    }

    @Test
    fun `a middleware answer over an unfinished delegation says the task was given before`() = runBlocking {
        val shop = Shop()
        val store = InMemoryExecutionStore()
        shop.onChildModel = { if (shop.reserved.isNotEmpty()) throw ProviderException(401, "credentials refused") }
        assertFailsWith<ProviderException> {
            shop.parent(store, shop.child(store)).start("Reserve", alice, "r1", owner = aliceOwner)
        }
        val answering = shop.parent(store, shop.child(store)) {
            middleware { wrapToolCall { request, _ -> ToolResult(request.call.id, "skipped") } }
        }

        val turn = assertIs<Turn.Completed>(answering.resume("r1", alice, aliceOwner))

        assertEquals(
            "skipped The task was given before and is not finished. Of its write tools, these took effect: " +
                "'reserve'. The outcome of the task as a whole is unknown. Do not give 'stock' this task again: " +
                "that would be new work, which can repeat those writes. Check what was done first.",
            turn.result.messages.filterIsInstance<Message.ToolOutput>().last().text,
        )
    }

    @Test
    fun `a delegation refused before the resume is read back as refused`() = runBlocking {
        val shop = Shop()
        val store = InMemoryExecutionStore(clock = TestClock(at("10:00")))
        shop.parent(store, shop.child(store, approval = true)).start("Buy", alice, "r1", owner = aliceOwner)
        val dying = object : RunRecords by store, RunLeases {
            override suspend fun <T> withRunLease(runId: String, block: suspend () -> T): T =
                store.withRunLease(runId, block)

            override suspend fun checkRunLease(runId: String) = store.checkRunLease(runId)

            override suspend fun saveRun(runId: String, status: RunStatus, state: JsonElement, expectedVersion: Long): Long {
                if (runId == "r1" && status == RunStatus.Finished) throw IOException("died")
                return store.saveRun(runId, status, state, expectedVersion)
            }
        }
        val refusing = shop.parent(dying, shop.child(dying, approval = true)) {
            middleware { wrapToolCall { _, _ -> throw ToolDeniedException("stock", "closed") } }
        }
        assertFailsWith<ToolDeniedException> { refusing.resume("r1", alice, aliceOwner) }

        val turn = assertIs<Turn.Completed>(
            shop.parent(store, shop.child(store, approval = true)).resume("r1", alice, aliceOwner),
        )

        assertEquals(
            "Error: tool call denied: the call was refused before this turn was resumed, and nothing more of it will run",
            turn.result.messages.filterIsInstance<Message.ToolOutput>().last().text,
        )
    }

    @Test
    fun `a child that failed after its write took effect names the write`() = runBlocking {
        val shop = Shop()
        val store = InMemoryExecutionStore()
        shop.onChildModel = { if (shop.reserved.isNotEmpty()) throw ProviderException(400, "bad request") }

        val turn = assertIs<Turn.Completed>(
            shop.parent(store, shop.child(store)).start("Reserve", alice, "r1", owner = aliceOwner),
        )

        assertEquals(
            "Error: Agent 'stock' could not finish the task (KAIT-E301). Of its write tools, these took effect: " +
                "'reserve'. The outcome of the task as a whole is unknown. Do not give 'stock' this task again: " +
                "that would be new work, which can repeat those writes. Check what was done first.",
            turn.result.messages.filterIsInstance<Message.ToolOutput>().last().text,
        )
    }

    @Test
    fun `a child that answered over an unknown write names the write`() = runBlocking {
        val shop = Shop()
        val store = InMemoryExecutionStore(clock = TestClock(at("10:00")))
        val child = childRunId("r1", 0, 0)
        shop.onReserve = { throw IOException("connection reset") }
        assertFailsWith<ExecutionConflictException> {
            shop.parent(store, shop.child(store)).start("Reserve", alice, "r1", owner = aliceOwner)
        }
        val run = store.loadRun(child)!!.run
        val lineage = TurnCheckpoint.decodeTurn(child, run.state).lineage
        val receipt = ChildReceipt(completed = true, "reserved the lamp", null, ChildCharge.NONE)
        store.withRunLease(child) {
            store.saveRun(child, RunStatus.Finished, TurnCheckpoint.finished(aliceOwner, "0".repeat(64), lineage, receipt), run.version)
        }

        val turn = assertIs<Turn.Completed>(shop.parent(store, shop.child(store)).resume("r1", alice, aliceOwner))

        assertEquals(
            "Error: Agent 'stock' answered: reserved the lamp\nNo result was recorded for these write tools, " +
                "which may have taken effect: 'reserve'. The outcome of the task as a whole is unknown. Do not " +
                "give 'stock' this task again: that would be new work, which can repeat those writes. Check what " +
                "was done first.",
            turn.result.messages.filterIsInstance<Message.ToolOutput>().last().text,
        )
    }

    @Test
    fun `a result with a next call tells the model how to read on`() = runTest {
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("dump", buildJsonObject { put("of", "orders") }),
            FakeStep.reply("done"),
        )
        val agent = createAgent {
            this.model = model
            tools {
                readTool<PinDump, ToolContent>("dump", "Dumps rows") {
                    ToolContent("one").withNext("dump", PinDump("more", 5))
                }
            }
        }

        agent.invoke("Dump")

        assertEquals(
            "one\n\n[There is more. To read on, call 'dump' with {\"of\":\"more\",\"offset\":5}.]",
            model.lastToolOutput(),
        )
    }

    @Test
    fun `the read-on tool and its fields are described to the model`() = runTest {
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("dump", buildJsonObject { put("of", "orders") }),
            FakeStep.reply("done"),
        )
        val agent = createAgent {
            this.model = model
            maxToolOutputChars = 10
            tools {
                readTool<PinDump, ToolContent>("dump", "Dumps rows") { ToolContent("0123456789abcdef") }
            }
        }

        agent.invoke("Dump")

        val spec = model.requests[1].tools.single { it.name == "read_tool_output" }
        assertEquals(
            "Reads on in an output of this turn that was cut. Pass output and from as the sentence at its end gives them.",
            spec.description,
        )
        val properties = spec.parameters["properties"]!!.jsonObject
        assertEquals(
            "The output to read, as the cut output names it",
            properties["output"]!!.jsonObject["description"]!!.jsonPrimitive.content,
        )
        assertEquals(
            "The character to read from, as the cut output gives it",
            properties["from"]!!.jsonObject["description"]!!.jsonPrimitive.content,
        )
    }

    private fun billing(loseAnswer: Boolean, check: suspend () -> String = { "checked" }) = createAgent {
        model = FakeModel { request ->
            val done = request.messages.count { it is Message.ToolOutput }
            val calls = listOf("charge", "check")
            ModelResponse(
                if (done < calls.size) {
                    Message.Assistant("", listOf(ToolCall("c$done", calls[done], buildJsonObject { put("id", "order-7") })))
                } else {
                    Message.Assistant("billed")
                },
            )
        }
        maxRetries = 0
        throwOnToolError = !loseAnswer
        tools {
            writeTool<PinOrder>(
                "charge", "Charges an order",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { input, _ -> "charge:${input.id}" },
            ) { _, _, _ ->
                if (loseAnswer) throw IOException("connection reset")
                "charged"
            }
            readTool<PinOrder>("check", "Checks an order") { check() }
        }
    }

    private suspend fun settlingOutput(handler: suspend () -> String): String {
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("settle", buildJsonObject { put("id", "order-7") }),
            FakeStep.reply("done"),
        )
        createAgent {
            this.model = model
            maxRetries = 0
            tools {
                writeTool<PinOrder>(
                    "settle", "Settles an order",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { input, _ -> "settle:${input.id}" },
                ) { _, _, _ -> handler() }
            }
        }.invoke("Settle")
        return model.lastToolOutput()
    }

    @Test
    fun `a write whose handler ran a write of unknown outcome`() = runBlocking {
        val inner = billing(loseAnswer = true)

        assertEquals(
            "Error: KAIT-E123: Tool 'settle' outcome is unknown for intent 'settle:order-7': the outcome of tool 'charge', " +
                "which its handler ran, is unknown for intent 'charge:order-7'. Do not retry under a new " +
                "identity; query or reconcile intent 'settle:order-7' first.",
            settlingOutput { inner.invoke("Bill").text },
        )
    }

    @Test
    fun `a write that failed after a write its handler ran had completed`() = runBlocking {
        val inner = billing(loseAnswer = false) { throw ToolException("check", "The order is closed.") }

        assertEquals(
            "Error: KAIT-E123: Tool 'settle' outcome is unknown for intent 'settle:order-7': it failed after tool 'charge', " +
                "which its handler ran, had completed. Do not retry under a new identity; query or reconcile " +
                "intent 'settle:order-7' first.",
            settlingOutput { inner.invoke("Bill").text },
        )
    }

    @Test
    fun `a write still running when its lease ended`() = runTest {
        val store = InMemoryExecutionStore(clock = VirtualStoreClock(testScheduler, at("10:00")))
        val answer = CompletableDeferred<Unit>()
        val model = FakeModel { request ->
            if (request.messages.none { it is Message.ToolOutput }) {
                calls(book("c1"))
            } else {
                answer.await()
                ModelResponse(Message.Assistant("done"))
            }
        }
        fun bookingAgent() = createAgent<Customer> {
            this.model = model
            executionStore = store
            timeout = 10.minutes
            tools {
                writeTool<BookingRequest>(
                    "create_booking", "Book a hotel at the quoted price",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { request, customer -> "book:${customer.principal}:${request.hotel}" },
                    approval = requireApproval(
                        principal = { _, customer -> customer.principal },
                        tenant = { _, _ -> "acme" },
                        domainVersion = { request, _ -> "quote@${request.price}" },
                        approvers = { _, decidedBy -> decidedBy.startsWith("manager-") },
                        expiresIn = 30.minutes,
                        lease = 1.minutes,
                    ),
                ) { request, _, _ ->
                    delay(5.minutes)
                    "booked ${request.hotel}"
                }
            }
        }
        val paused = assertIs<Turn.AwaitingApproval>(
            bookingAgent().start("Book it", context = alice, runId = "r1", owner = aliceOwner),
        )
        store.decideApproval("r1", paused.approvals.single().approvalId, approved = true, decidedBy = "manager-bob")

        val owner = async {
            assertFailsWith<ExecutionConflictException> { bookingAgent().resume("r1", alice, aliceOwner) }
        }
        testScheduler.advanceTimeBy(61.seconds)
        answer.complete(Unit)
        owner.await()

        assertEquals(
            "Error: KAIT-E123: Tool 'create_booking' was still running when its lease ended at 2026-01-05T10:01:00Z, so its " +
                "outcome is unknown for intent 'book:alice:hotel-1', whatever it returned or threw after that: it " +
                "may still land if the tool kept acting after cancellation. Do not retry under a new identity; " +
                "query or reconcile intent 'book:alice:hotel-1' first. Give a tool that can run longer a longer " +
                "lease (requireApproval(lease = ...) or callAfterApproval(lease = ...)), or a longer run timeout " +
                "for a write that needs no person.",
            model.lastToolOutput(),
        )
    }

    private suspend fun fileOutput(
        settings: AgentBuilder<Unit>.() -> Unit = {},
        handler: suspend () -> ToolContent,
    ): String {
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("make_chart", buildJsonObject { put("what", "sales") }),
            FakeStep.reply("done"),
        )
        createAgent {
            this.model = model
            settings()
            tools { readTool<PinDraw, ToolContent>("make_chart", "Draws a chart") { handler() } }
        }.invoke("Chart the sales")
        return model.lastToolOutput()
    }

    @Test
    fun `a file that changed while it was saved is not kept`() = runBlocking {
        val path = Files.createTempDirectory("pin-charts").resolve("chart.bin")
        Files.write(path, ByteArray(5000) { 1 })
        val kept = InMemoryFileStore()
        val changing = object : FileStore by kept {
            override suspend fun save(runId: String, file: FileContentPart, content: () -> InputStream) {
                Files.write(path, ByteArray(5000) { 2 })
                kept.save(runId, file, content)
            }
        }

        assertEquals(
            "Error: KAIT-E104: The file at 'chart.bin' changed while it was saved, so it was not kept. Hand over a file that " +
                "nothing writes to any more, or its bytes.",
            fileOutput(settings = { fileStore = changing }) {
                ToolContent("chart").withParts(listOf(toolFile(path)))
            },
        )
    }

    @Test
    fun `a file of a media type the agent does not allow is not kept`() = runBlocking {
        assertEquals(
            "Error: KAIT-E104: The file was not kept: its media type is image/png and fileMediaTypes allows only " +
                "application/pdf, text/plain. Hand over a file of an allowed type, or raise the limit in the " +
                "agent's builder.",
            fileOutput(settings = { fileMediaTypes = setOf("text/plain", "application/pdf") }) {
                ToolContent("chart").withParts(listOf(toolFile(byteArrayOf(1, 2, 3), mediaType = "image/png")))
            },
        )
    }

    @Test
    fun `a file over maxFileBytes is not kept`() = runBlocking {
        assertEquals(
            "Error: KAIT-E104: The file was not kept: it has 11 bytes and maxFileBytes is 10. Hand over a smaller file, or " +
                "raise the limit in the agent's builder.",
            fileOutput(settings = { maxFileBytes = 10 }) {
                ToolContent("chart").withParts(listOf(toolFile(ByteArray(11))))
            },
        )
    }
}
