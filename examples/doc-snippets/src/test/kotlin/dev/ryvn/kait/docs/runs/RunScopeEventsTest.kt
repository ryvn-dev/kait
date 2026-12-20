@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.runs

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.test.runTest
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals

class RunScopeEventsTest {
    @Test
    fun `the documented scope streams its draft and sends one token event per chunk`() = runTest {
        val agent = createAgent {
            model = FakeModel.ofSteps(FakeStep.Reply("Launch day").withChunks(listOf("Launch", " day")))
        }
        val events = CopyOnWriteArrayList<AgentEvent>()
        val draft = draftWithEvents(agent) { events += it }
        assertEquals("Launch day", draft)
        assertEquals(listOf<AgentEvent>(AgentEvent.Token("Launch"), AgentEvent.Token(" day")), events.toList())
        assertEquals(listOf(0L, 1L), events.map { it.sequence })
    }
}
