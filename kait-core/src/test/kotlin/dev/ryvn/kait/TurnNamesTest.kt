@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TurnNamesTest {
    private val clock = TestClock(at("10:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val desk = TurnDesk()
    private val alice = Customer("alice")

    private suspend fun paused(script: TurnScript): String =
        assertIs<Turn.AwaitingApproval>(desk.agent(script.model(), store).start("Book it", context = alice, runId = "r1", owner = aliceOwner))
            .approvals.single().approvalId

    @Test
    fun `only the runtime creates turns, their events, pending approvals and decisions`() {
        // The API dump lists what Kotlin code can call; an internal constructor is public in bytecode, so not in reflection.
        val dump = java.io.File("../kait-api/api/kait-api.api").readText()
        listOf("Turn\$Completed", "Turn\$AwaitingApproval", "TurnEvent\$Progress", "PendingApproval", "ApprovalDecision").forEach { type ->
            val block = dump.substringAfter("public final class dev/ryvn/kait/$type ").substringBefore("\n}")
            assertTrue(block.isNotEmpty() && "<init>" !in block, "$type has a public constructor:\n$block")
        }
        val factories = Agent::class.java.declaredMethods.filter { it.returnType == PendingApproval::class.java || Turn::class.java.isAssignableFrom(it.returnType) && it.name != "start" && it.name != "resume" }
        assertTrue(factories.isNotEmpty() && factories.all { Modifier.isProtected(it.modifiers) }, factories.joinToString { it.name })
    }

    @Test
    fun `a decision is made with ApprovalDecision approve or reject`() {
        val yes = ApprovalDecision.approve("a1", by = "manager-bob")
        val no = ApprovalDecision.reject("a2", by = "manager-bob", message = "Too expensive")

        assertEquals(true, yes.approved)
        assertNull(yes.message)
        assertEquals(false, no.approved)
        assertEquals("Too expensive", no.message)
        assertFailsWith<IllegalArgumentException> { ApprovalDecision.reject("a2", by = "manager-bob", message = " ") }
        assertFailsWith<IllegalArgumentException> { ApprovalDecision.approve("a1", by = "") }
    }

    @Test
    fun `streamResume sends the resumed run's events and ends with the turn`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val id = paused(script)

        val items = desk.agent(script.model(), store).streamResume("r1", alice, aliceOwner, ApprovalDecision.approve(id, by = "manager-bob")).toList()

        assertEquals("done", assertIs<Turn.Completed>(items.last()).result.text)
        val events = items.dropLast(1).map { assertIs<TurnEvent.Progress>(it).event }
        assertEquals(listOf("c1"), events.filterIsInstance<AgentEvent.ToolFinished>().map { it.id })
        assertEquals(listOf("book hotel-1"), desk.ops)
    }

    @Test
    fun `an approval that expires where the handler is called reads Rejected on the stream and in history alike`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val id = paused(script)
        store.decideApproval("r1", id, approved = true, decidedBy = "manager-bob")
        clock.set(at("10:30").minusSeconds(5))
        val slowMiddleware = object : AgentMiddleware<Customer> {
            override suspend fun wrapToolCall(
                request: ToolCallRequest,
                context: Customer,
                handler: suspend (ToolCallRequest) -> ToolResult,
            ): ToolResult {
                clock.set(at("10:30").plusSeconds(5))
                return handler(request)
            }
        }

        val items = desk.agent(script.model(), store, use = listOf(slowMiddleware)).streamResume("r1", alice, aliceOwner).toList()

        val done = assertIs<Turn.Completed>(items.last())
        val finished = items.dropLast(1).map { assertIs<TurnEvent.Progress>(it).event }
            .filterIsInstance<AgentEvent.ToolFinished>().single()
        val output = done.result.messages.filterIsInstance<Message.ToolOutput>().single()
        assertEquals(ToolCallOutcome.Rejected, finished.outcome)
        assertEquals(output.text, finished.result)
        assertTrue("expired" in output.text, output.text)
        assertEquals(emptyList(), desk.ops)
    }
}
