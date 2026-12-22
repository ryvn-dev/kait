package dev.ryvn.kait.core

import dev.ryvn.kait.Agent
import dev.ryvn.kait.Message
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** `createAgent(model) { }` builds what `createAgent { model = ... }` builds, with and without a typed context. */
class CreateAgentWithModelTest {
    private fun FakeModel.systemPrompt(): String = requests.single().messages.filterIsInstance<Message.System>().single().text

    @Test
    fun `the model argument is the agent's model and the block sets the rest`() = runTest {
        val model = FakeModel.scripted("hello")
        val agent: SimpleAgent = createAgent(model) { systemPrompt = "Be brief." }

        assertEquals("hello", agent.invoke("Hi").text)
        assertEquals("Be brief.", model.systemPrompt())
        assertNotNull(simpleAgentDelegate(agent), "a parent can run it as a child, as with createAgent { }")
    }

    @Test
    fun `the typed form takes the context of each call`() = runTest {
        val model = FakeModel.scripted("hello")
        val agent: Agent<String> = createAgent<String>(model) { systemPrompt { user, _ -> "The user is $user." } }

        assertEquals("hello", agent.invoke("Hi", context = "Ada").text)
        assertEquals("The user is Ada.", model.systemPrompt())
    }

    @Test
    fun `a model set in the block replaces the argument in both forms`() = runTest {
        val argument = FakeModel.scripted("argument")
        val simple = createAgent(argument) { model = FakeModel.scripted("block") }
        val typed = createAgent<Int>(argument) { model = FakeModel.scripted("typed block") }

        assertEquals("block", simple.invoke("Hi").text)
        assertEquals("typed block", typed.invoke("Hi", context = 1).text)
        assertEquals(1, argument.remainingSteps)
    }
}
