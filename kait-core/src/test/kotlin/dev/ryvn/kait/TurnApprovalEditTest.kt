@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

class TurnApprovalEditTest {
    private val clock = TestClock(at("10:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val desk = TurnDesk()
    private val alice = Customer("alice")
    private val requested = bookingArguments("hotel-1", 200)
    private val changed = bookingArguments("hotel-2", 200)

    private fun agent(script: TurnScript, on: ExecutionStore = store, editable: Boolean = true) =
        desk.agent(script.model(), on, lease = 2.minutes, editable = editable)

    private suspend fun paused(script: TurnScript, editable: Boolean = true): PendingApproval =
        assertIs<Turn.AwaitingApproval>(agent(script, editable = editable).start("Book", context = alice, runId = "r1", owner = aliceOwner))
            .approvals.single()

    private fun toolOutput(script: TurnScript): Message.ToolOutput =
        script.requests.last().messages.filterIsInstance<Message.ToolOutput>().single()

    /** The intent of a booking started with the arguments the model asked for, not those an approver changed them to. */
    private fun requestedIntent(pending: PendingApproval): JsonObject = buildJsonObject {
        put("v", 1)
        put("tool", "create_booking")
        put("argumentsHash", pending.binding.argumentsHash)
        put("approvalId", pending.approvalId)
    }

    /** Stores a step's result, then fails, as a process that stops right after recording that a write is done. */
    private class CrashAfterEnd(private val store: RunLeases) : RunLeases by store {
        override suspend fun completeStep(runId: String, step: StepKey, result: JsonElement, expectedVersion: Long): Long {
            store.completeStep(runId, step, result, expectedVersion)
            throw IllegalStateException("process stopped after recording the end")
        }
    }

    @Test
    fun `an approver's arguments run in place of the model's, and the model reads that a person changed them`(): Unit = runBlocking {
        val script = TurnScript(calls(book("c1", hotel = "hotel-1")))
        val pending = paused(script)

        val done = agent(script).resume("r1", alice, aliceOwner, ApprovalDecision.approve(pending.approvalId, by = "manager-bob", arguments = changed))

        assertIs<Turn.Completed>(done)
        assertEquals(listOf("book hotel-2"), desk.ops)
        assertEquals(listOf("book:alice:hotel-2:200"), desk.keys)
        val text = toolOutput(script).text
        assertTrue(text.startsWith("Note: an approver changed this call's arguments before approving it"), text)
        assertTrue(text.contains(changed.toString()) && text.endsWith("booked hotel-2 for 200"), text)
        val call = script.requests.last().messages.filterIsInstance<Message.Assistant>().single().toolCalls.single()
        assertEquals(requested, call.arguments, "the model's own call stays in the history as it made it")
        val record = store.loadApproval("r1", pending.approvalId)!!
        assertEquals(pending.binding, record.binding)
        assertEquals(changed, record.editedArguments)
        val step = assertIs<StepRecord.Completed>(store.loadRun("r1")!!.stepRecord(pending.binding.step))
        assertEquals(canonicalArgumentsHash(changed), (step.intent as JsonObject).getValue("argumentsHash").jsonPrimitive.content)
        assertEquals(text, (step.result as JsonObject).getValue("text").jsonPrimitive.content)
    }

    @Test
    fun `changed arguments recorded while a resume is settling the step run on the next pass and are never refused`(): Unit = runBlocking {
        val script = TurnScript(calls(book("c1", hotel = "hotel-1")))
        val pending = paused(script)
        var checks = 0
        // The third check is the gate's, after the resume read the approval still pending and before it decides.
        desk.allowBooking = {
            if (++checks == 3) store.approveWithArguments("r1", pending.approvalId, changed, decidedBy = "manager-bob")
            ToolDecision.Allow
        }

        val done = agent(script).resume("r1", alice, aliceOwner)

        assertIs<Turn.Completed>(done)
        assertTrue(checks > 3, "$checks")
        assertEquals(listOf("book hotel-2"), desk.ops)
        assertTrue(toolOutput(script).text.startsWith("Note: an approver changed"), toolOutput(script).text)
    }

    @Test
    fun `the tool's allow check and the agent's restrictions decide the changed arguments, and the model reads why`(): Unit = runBlocking {
        for (denies in listOf("allow", "restriction")) {
            val run = "r-$denies"
            val script = TurnScript(calls(book("c1", hotel = "hotel-1")))
            val pending = assertIs<Turn.AwaitingApproval>(
                agent(script).start("Book", context = alice, runId = run, owner = aliceOwner),
            ).approvals.single()
            desk.allowBooking = { request ->
                if (denies == "allow" && request.hotel == "hotel-2") ToolDecision.Deny("hotel-2 is closed") else ToolDecision.Allow
            }
            desk.restriction = { request ->
                val hotel = request.call.arguments["hotel"]?.jsonPrimitive?.content
                if (denies == "restriction" && hotel == "hotel-2") ToolDecision.Deny("hotel-2 is closed") else ToolDecision.Allow
            }

            val done = agent(script).resume(run, alice, aliceOwner, ApprovalDecision.approve(pending.approvalId, by = "manager-bob", arguments = changed))

            assertIs<Turn.Completed>(done)
            assertEquals(emptyList(), desk.ops, denies)
            val text = toolOutput(script).text
            assertTrue(text.startsWith("Note: an approver changed this call's arguments to $changed"), text)
            assertTrue(text.contains("Error: tool call denied: hotel-2 is closed"), text)
        }
    }

    @Test
    fun `an edit cannot name another tool's input, and the approval stays pending for a plain decision`(): Unit = runBlocking {
        val script = TurnScript(calls(book("c1", hotel = "hotel-1")))
        val pending = paused(script)
        val noteInput = buildJsonObject { put("text", "book hotel-9 instead") }

        val refused = assertFailsWith<KaitConfigurationException> {
            agent(script).resume("r1", alice, aliceOwner, ApprovalDecision.approve(pending.approvalId, by = "manager-bob", arguments = noteInput))
        }

        assertEquals("KAIT-E140", refused.code)
        val approval = store.loadApproval("r1", pending.approvalId)!!
        assertEquals(ApprovalState.Pending, approval.state)
        assertNull(approval.editedArguments)
        assertIs<Turn.Completed>(agent(script).resume("r1", alice, aliceOwner, ApprovalDecision.approve(pending.approvalId, by = "manager-bob")))
        assertEquals(listOf("book hotel-1"), desk.ops)
    }

    @Test
    fun `an edit after the approval expired is refused, records nothing, and the call ends expired`(): Unit = runBlocking {
        val script = TurnScript(calls(book("c1", hotel = "hotel-1")))
        val pending = paused(script)
        clock.set(at("10:31"))

        val refused = assertFailsWith<ExecutionConflictException> {
            agent(script).resume("r1", alice, aliceOwner, ApprovalDecision.approve(pending.approvalId, by = "manager-bob", arguments = changed))
        }
        val done = agent(script).resume("r1", alice, aliceOwner)

        assertEquals(ExecutionConflictReason.ApprovalExpired, refused.reason)
        assertNull(store.loadApproval("r1", pending.approvalId)!!.editedArguments)
        assertIs<Turn.Completed>(done)
        assertEquals(emptyList(), desk.ops)
        assertTrue(toolOutput(script).text.contains("expired before the call ran"), toolOutput(script).text)
    }

    @Test
    fun `a later step that reuses the call id asks a fresh approval for its own arguments, not the edit`(): Unit = runBlocking {
        val script = TurnScript(calls(book("c1", hotel = "hotel-1")), calls(book("c1", hotel = "hotel-3")))
        val pending = paused(script)

        val next = agent(script).resume("r1", alice, aliceOwner, ApprovalDecision.approve(pending.approvalId, by = "manager-bob", arguments = changed))

        val fresh = assertIs<Turn.AwaitingApproval>(next).approvals.single()
        assertEquals(listOf("book hotel-2"), desk.ops)
        assertEquals(bookingArguments("hotel-3", 200), fresh.arguments)
        assertEquals(canonicalArgumentsHash(bookingArguments("hotel-3", 200)), fresh.binding.argumentsHash)
        assertTrue(fresh.approvalId != pending.approvalId)
        assertNull(store.loadApproval("r1", fresh.approvalId)!!.editedArguments)
    }

    @Test
    fun `a started step is read back only when its intent names the arguments the approval permits`(): Unit = runBlocking {
        val script = TurnScript(calls(book("c1", hotel = "hotel-1")))
        val pending = paused(script)
        agent(script).decide("r1", aliceOwner, ApprovalDecision.approve(pending.approvalId, by = "manager-bob", arguments = changed))
        store.withRunLease("r1") { store.startStep("r1", pending.binding.step, requestedIntent(pending), store.loadRun("r1")!!.run.version) }

        val refused = assertFailsWith<ExecutionConflictException> { agent(script).resume("r1", alice, aliceOwner) }

        assertEquals(ExecutionConflictReason.ApprovalBindingMismatch, refused.reason)
        assertEquals(emptyList(), desk.ops)
    }

    @Test
    fun `a streamed resume shows the changed call starting and the notice in its result`(): Unit = runBlocking {
        val script = TurnScript(calls(book("c1", hotel = "hotel-1")))
        val pending = paused(script)
        agent(script).decide("r1", aliceOwner, ApprovalDecision.approve(pending.approvalId, by = "manager-bob", arguments = changed))

        val events = agent(script).streamResume("r1", alice, aliceOwner).toList()

        val progress = events.filterIsInstance<TurnEvent.Progress>().map { it.event }
        assertEquals(changed, progress.filterIsInstance<AgentEvent.ToolStarted>().single().arguments)
        val finished = progress.filterIsInstance<AgentEvent.ToolFinished>().single()
        assertEquals(toolOutput(script).text, finished.result)
        assertTrue(finished.result.startsWith("Note: an approver changed"), finished.result)
        assertIs<Turn.Completed>(events.last())
    }

    @Test
    fun `a tool not declared editable refuses a decision with arguments and records nothing`(): Unit = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val pending = paused(script, editable = false)
        val before = store.loadRun("r1")!!

        val refused = assertFailsWith<KaitConfigurationException> {
            agent(script, editable = false).resume("r1", alice, aliceOwner, ApprovalDecision.approve(pending.approvalId, by = "manager-bob", arguments = changed))
        }

        assertEquals("KAIT-E140", refused.code)
        assertTrue(refused.message!!.contains("editable"), refused.message)
        assertEquals(before, store.loadRun("r1"))
        assertEquals(emptyList(), desk.ops)
    }

    @Test
    fun `arguments that do not match the tool's schema are refused before anything is recorded`(): Unit = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val pending = paused(script)
        val before = store.loadRun("r1")!!
        val invalid = listOf(
            buildJsonObject { put("hotel", "hotel-2") },
            buildJsonObject { put("hotel", "hotel-2"); put("price", "two hundred") },
            buildJsonObject { put("hotel", "hotel-2"); put("price", 200); put("upgrade", true) },
        )

        invalid.forEach { arguments ->
            val refused = assertFailsWith<KaitConfigurationException>(arguments.toString()) {
                agent(script).decide("r1", aliceOwner, ApprovalDecision.approve(pending.approvalId, by = "manager-bob", arguments = arguments))
            }
            assertEquals("KAIT-E140", refused.code)
            assertTrue(refused.message!!.contains("create_booking"), refused.message)
        }

        assertEquals(before, store.loadRun("r1"))
        assertEquals(ApprovalState.Pending, store.loadApproval("r1", pending.approvalId)!!.state)
    }

    @Test
    fun `arguments equal to the requested ones are a plain approval`(): Unit = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val pending = paused(script)

        agent(script).resume("r1", alice, aliceOwner, ApprovalDecision.approve(pending.approvalId, by = "manager-bob", arguments = requested))

        assertNull(store.loadApproval("r1", pending.approvalId)!!.editedArguments)
        assertEquals(listOf("book hotel-1"), desk.ops)
        assertEquals("booked hotel-1 for 200", toolOutput(script).text)
    }

    @Test
    fun `changed arguments that act on another domain version are refused where the call runs`(): Unit = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val pending = paused(script)

        val done = agent(script).resume(
            "r1", alice, aliceOwner, ApprovalDecision.approve(pending.approvalId, by = "manager-bob", arguments = bookingArguments("hotel-1", 150)),
        )

        assertIs<Turn.Completed>(done)
        assertEquals(emptyList(), desk.ops)
        val text = toolOutput(script).text
        assertTrue(text.startsWith("Error: tool call denied") && text.contains("principal, tenant or domain version"), text)
        val step = assertIs<StepRecord.Failed>(store.loadRun("r1")!!.stepRecord(pending.binding.step))
        assertNull(step.intent)
    }

    @Test
    fun `an agent that no longer declares the tool editable refuses an approval with changed arguments`(): Unit = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val pending = paused(script)
        agent(script).decide("r1", aliceOwner, ApprovalDecision.approve(pending.approvalId, by = "manager-bob", arguments = changed))

        val done = agent(script, editable = false).resume("r1", alice, aliceOwner)

        assertIs<Turn.Completed>(done)
        assertEquals(emptyList(), desk.ops)
        val text = toolOutput(script).text
        assertTrue(text.startsWith("Error: tool call denied") && text.contains("editable"), text)
    }

    @Test
    fun `a resume after the changed call started never runs the model's call, and reports the start unknown`(): Unit = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val pending = paused(script)
        agent(script).decide("r1", aliceOwner, ApprovalDecision.approve(pending.approvalId, by = "manager-bob", arguments = changed))

        assertFailsWith<IllegalStateException> { agent(script, CrashAfterStart(store)).resume("r1", alice, aliceOwner) }
        clock.set(at("10:03"))
        val unknown = assertFailsWith<ExecutionConflictException> { agent(script).resume("r1", alice, aliceOwner) }

        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, unknown.reason)
        assertEquals(emptyList(), desk.ops)
        val started = assertIs<StepRecord.Started>(store.loadRun("r1")!!.stepRecord(pending.binding.step))
        val intent = started.intent as JsonObject
        assertEquals(canonicalArgumentsHash(changed), intent.getValue("argumentsHash").jsonPrimitive.content)
        assertEquals("book:alice:hotel-2:200", intent.getValue("idempotencyKey").jsonPrimitive.content)
        assertFalse(store.loadApproval("r1", pending.approvalId)!!.permits(pending.binding, clock.instant()))
    }

    @Test
    fun `a resume after the changed call completed reads its result back, runs nothing again and takes no other arguments`(): Unit = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val pending = paused(script)
        agent(script).decide("r1", aliceOwner, ApprovalDecision.approve(pending.approvalId, by = "manager-bob", arguments = changed))
        assertFailsWith<IllegalStateException> { agent(script, CrashAfterEnd(store)).resume("r1", alice, aliceOwner) }
        assertEquals(listOf("book hotel-2"), desk.ops)
        assertEquals(1, script.requests.size)
        val step = assertIs<StepRecord.Completed>(store.loadRun("r1")!!.stepRecord(pending.binding.step))

        val original = assertFailsWith<ExecutionConflictException> {
            agent(script).resume("r1", alice, aliceOwner, ApprovalDecision.approve(pending.approvalId, by = "manager-bob", arguments = requested))
        }
        assertEquals(ExecutionConflictReason.ApprovalDecided, original.reason)
        assertEquals(1, script.requests.size)
        assertIs<Turn.Completed>(agent(script).resume("r1", alice, aliceOwner))

        assertEquals(listOf("book hotel-2"), desk.ops)
        assertEquals(listOf("book:alice:hotel-2:200"), desk.keys)
        val text = toolOutput(script).text
        assertEquals((step.result as JsonObject).getValue("text").jsonPrimitive.content, text)
        assertTrue(text.startsWith("Note: an approver changed") && text.endsWith("booked hotel-2 for 200"), text)
    }

    @Test
    fun `a completed step is not read back when its intent names the arguments the approver changed`(): Unit = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val pending = paused(script)
        agent(script).decide("r1", aliceOwner, ApprovalDecision.approve(pending.approvalId, by = "manager-bob", arguments = changed))
        val booked = buildJsonObject { put("v", 1); put("outcome", "completed"); put("text", "booked hotel-1 for 200") }
        store.withRunLease("r1") {
            val started = store.startStep("r1", pending.binding.step, requestedIntent(pending), store.loadRun("r1")!!.run.version)
            store.completeStep("r1", pending.binding.step, booked, started)
        }

        val refused = assertFailsWith<ExecutionConflictException> { agent(script).resume("r1", alice, aliceOwner) }

        assertEquals(ExecutionConflictReason.ApprovalBindingMismatch, refused.reason)
        assertEquals(emptyList(), desk.ops)
        assertEquals(1, script.requests.size, "the model read a result recorded for other arguments")
    }
}
