package dev.ryvn.kait.docs.guide.structured

import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** With a String context both orders compile, so the documented positional call is run as well. */
class ContextOrderTest {
    @Test
    fun `the documented positional call passes the context second and the conversation id third`() = runTest {
        val history = InMemoryCheckpointer()
        val contexts = mutableListOf<String>()
        val agent = createAgent<String> {
            model = FakeModel.scripted("""{"label":"positive","score":0.9}""")
            checkpointer = history
            systemPrompt { tenant, _ -> null.also { contexts += tenant } }
        }

        assertEquals(Sentiment("positive", 0.9), classifyFor(agent))

        assertEquals(listOf("acme"), contexts)
        assertTrue(history.load("chat-42").isNotEmpty(), "the turn is saved under the conversation id")
        assertTrue(history.load("acme").isEmpty(), "nothing is saved under the context")
    }
}
