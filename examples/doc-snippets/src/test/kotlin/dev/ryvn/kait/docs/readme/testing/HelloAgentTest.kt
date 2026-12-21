package dev.ryvn.kait.docs.readme.testing

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class HelloAgentTest {
    @Test
    fun `the agent returns the scripted answer`() = runBlocking {
        val agent = createAgent {
            model = FakeModel.scripted("Hello from the fake model.")
        }
        assertEquals("Hello from the fake model.", agent.invoke("Hi").text)
    }
}
