package com.example.tickets

import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.ToolsBuilder
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

// region agent
class Employee(val email: String)

fun supportAgent(model: ChatModel, tickets: Tickets) = createAgent<Employee> {
    this.model = model
    tools { ticketTools(tickets) { employee -> employee.email } }
}
// endregion

class TicketToolsTest {
    private val closed = mutableListOf<String>()
    private val tickets = object : Tickets {
        private val owners = mapOf("t-1" to "ann@example.com")

        override suspend fun find(id: String, user: String): String? = "The printer is on fire.".takeIf { owners[id] == user }

        override suspend fun close(id: String, user: String, key: String): String {
            closed += key
            return "closed"
        }
    }

    // region card
    @OptIn(ExperimentalKaitApi::class)
    @Test
    fun `the tools keep their contract`() {
        val tools = ToolsBuilder<Employee>().apply { ticketTools(tickets) { it.email } }.build()

        val card = ticketToolsContract().card(tools)

        assertContains(card, "find_ticket: read")
        assertContains(card, "close_ticket: write")
    }
    // endregion

    @Test
    fun `a ticket of another user is neither shown nor closed`() {
        val seen = answersTo(Employee("bob@example.com"))

        assertEquals(listOf("The user has no such ticket.", "Error: tool call denied: not the user's ticket"), seen)
        assertEquals(emptyList(), closed)
    }

    @Test
    fun `the user's own ticket is shown and closed`() {
        assertEquals(listOf("The printer is on fire.", "closed"), answersTo(Employee("ann@example.com")))
        assertEquals(1, closed.size)
    }

    /** What the model reads when it asks for ticket t-1 and then to close it. */
    private fun answersTo(employee: Employee): List<String> = runBlocking {
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("find_ticket", """{"id":"t-1"}"""),
            FakeStep.toolCall("close_ticket", """{"id":"t-1"}"""),
            FakeStep.reply("done"),
        )
        supportAgent(model, tickets).invoke("Close t-1", employee)
        model.requests.last().messages.filterIsInstance<Message.ToolOutput>().map { it.text }
    }
}
