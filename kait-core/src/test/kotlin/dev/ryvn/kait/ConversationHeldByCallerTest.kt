@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.ConversationStoreCheckpointer
import dev.ryvn.kait.core.InMemoryConversationStore
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Serializable
private data class AskedInside(val text: String = "")

/** An agent runs one call of a conversation at a time, so a call made from inside such a run cannot wait for its turn. */
class ConversationHeldByCallerTest {

    /** An agent whose tool `ask` does [inside], and whose model calls `ask` for "outer" and answers anything else. */
    private fun agent(inside: suspend () -> String): SimpleAgent = createAgent {
        model = FakeModel { request ->
            val last = request.messages.last()
            if (last is Message.User && last.text == "outer") {
                ModelResponse(Message.Assistant("", listOf(ToolCall("c1", "ask", EMPTY))), Usage(1, 1), FinishReason.ToolCalls)
            } else {
                ModelResponse(Message.Assistant("answer to ${(last as? Message.User)?.text ?: "the tool"}"), Usage(1, 1), FinishReason.Stop)
            }
        }
        maxRetries = 0
        checkpointer = ConversationStoreCheckpointer(InMemoryConversationStore())
        executionStore = InMemoryExecutionStore()
        tools { readTool<AskedInside>("ask", "Asks") { _, _ -> inside() } }
    }

    private suspend fun refused(call: suspend () -> Unit): KaitConfigurationException =
        assertIs<KaitConfigurationException>(runCatching { call() }.exceptionOrNull())

    @Test
    fun `a tool that asks its own agent for the run's conversation is refused at once, by every kind of call`() = runTest {
        lateinit var agent: SimpleAgent
        val calls = listOf<suspend () -> Unit>(
            { agent.invoke("inner", conversationId = "desk") },
            { agent.stream("inner", conversationId = "desk").toList() },
            { agent.start("inner", runId = "inner-1", conversationId = "desk", owner = null) },
            { agent.streamTurn("inner", runId = "inner-2", conversationId = "desk", owner = null).toList() },
        )
        for (call in calls) {
            var refusal: KaitConfigurationException? = null
            agent = agent { refusal = refused(call); "refused" }

            val result = agent.invoke("outer", conversationId = "desk")

            assertEquals("KAIT-E149", refusal?.code)
            assertTrue("'desk'" in refusal!!.message!!, refusal!!.message)
            assertEquals("answer to the tool", result.text)
        }
    }

    @Test
    fun `the refusal reaches a coroutine the tool started and an agent in between`() = runTest {
        lateinit var outer: SimpleAgent
        var refusal: KaitConfigurationException? = null
        val between = agent { refusal = refused { outer.invoke("inner", conversationId = "desk") }; "refused" }
        outer = agent {
            coroutineScope { async { between.invoke("outer", conversationId = "desk").text }.await() }
        }

        assertEquals("answer to the tool", outer.invoke("outer", conversationId = "desk").text)
        assertEquals("KAIT-E149", refusal?.code)
    }

    @Test
    fun `a call for another conversation, or for none, runs inside the tool`() = runTest {
        lateinit var agent: SimpleAgent
        val inner = mutableListOf<String>()
        agent = agent {
            inner += agent.invoke("other", conversationId = "side").text
            inner += agent.invoke("none").text
            "asked"
        }

        agent.invoke("outer", conversationId = "desk")

        assertEquals(listOf("answer to other", "answer to none"), inner)
    }

    @Test
    fun `calls of separate coroutines for one conversation still wait for each other`() = runTest {
        val order = mutableListOf<String>()
        val inTool = CompletableDeferred<Unit>()
        val goOn = CompletableDeferred<Unit>()
        val agent = agent { inTool.complete(Unit); goOn.await(); order += "tool"; "asked" }

        val first = launch { agent.invoke("outer", conversationId = "desk"); order += "first" }
        inTool.await()
        val second = async { agent.invoke("second", conversationId = "desk").text.also { order += "second" } }
        testScheduler.runCurrent()
        assertEquals(emptyList(), order)
        goOn.complete(Unit)

        assertEquals("answer to second", second.await())
        first.join()
        assertEquals("tool", order.first())
        assertEquals(setOf("tool", "first", "second"), order.toSet())
    }

    @Test
    fun `a coroutine that outlives the run may ask for its conversation`() = runTest {
        var kept: CoroutineContext? = null
        val agent = agent { kept = currentCoroutineContext().minusKey(Job); "asked" }
        agent.invoke("outer", conversationId = "desk")

        val later = async(kept!!.minusKey(KaitRun)) { runCatching { agent.invoke("later", conversationId = "desk") } }.await()

        assertNull(later.exceptionOrNull())
        assertEquals("answer to later", later.getOrThrow().text)
    }

    private companion object {
        val EMPTY = JsonObject(emptyMap())
    }
}
