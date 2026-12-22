package dev.ryvn.kait.docs.guide.testing

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class ScriptedStreamTest {
    @Test
    fun `the answer arrives in the scripted chunks`() = runBlocking {
        val agent = createAgent {
            model = FakeModel.ofSteps(FakeStep.replyChunks("It is ", "sunny ", "in Oslo."))
        }

        val events = agent.stream("What is the weather in Oslo?").toList()

        assertEquals(listOf("It is ", "sunny ", "in Oslo."), events.filterIsInstance<AgentEvent.Token>().map { it.text })
        assertEquals("It is sunny in Oslo.", events.filterIsInstance<AgentEvent.Completed>().single().text)
    }
}
