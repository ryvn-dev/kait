package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ExplicitHistoryAndAnswerTest {
    @Test
    fun `conversation id without checkpointer fails before model call`() = runTest {
        val model = FakeModel.ofSteps(FakeStep.reply("ok"))
        val agent = createAgent { this.model = model }
        val error = assertFailsWith<KaitConfigurationException> {
            agent.invoke("hello", conversationId = "c1")
        }
        assertEquals("KAIT-E210", error.code)
        assertTrue(error.message!!.contains("InMemoryCheckpointer"))
        assertEquals(0, model.requests.size)
    }

    @Test
    fun `afterModel deleting answer fails instead of empty success`() = runTest {
        val agent = createAgent {
            model = FakeModel.ofSteps(FakeStep.reply("real answer"))
            middleware {
                afterModel { state ->
                    state.withMessages(state.messages.dropLast(1))
                }
            }
        }
        val error = assertFailsWith<KaitConfigurationException> { agent.invoke("hello") }
        assertEquals("KAIT-E122", error.code)
    }

    @Test
    fun `afterAgent blanking answer fails instead of empty success`() = runTest {
        val agent = createAgent {
            model = FakeModel.ofSteps(FakeStep.reply("real answer"))
            middleware {
                afterAgent { state: AgentState, end: RunEnd, _: Unit ->
                    if (end is RunEnd.Completed) {
                        state.withMessages(
                            state.messages.map {
                                if (it is Message.Assistant) it.withText("") else it
                            },
                        )
                    } else {
                        state
                    }
                }
            }
        }
        val error = assertFailsWith<KaitConfigurationException> { agent.invoke("hello") }
        assertEquals("KAIT-E122", error.code)
    }

    @Test
    fun `unchanged history is saved once`() = runTest {
        var saves = 0
        val checkpointer = object : Checkpointer {
            override val versioning = CheckpointVersioning.LastWriterWins
            override suspend fun load(conversationId: String): List<Message> = emptyList()
            override suspend fun save(conversationId: String, messages: List<Message>) {
                saves++
            }
        }
        val agent = createAgent {
            model = FakeModel.ofSteps(FakeStep.reply("ok"))
            this.checkpointer = checkpointer
        }
        agent.invoke("hello", conversationId = "c1")
        assertEquals(1, saves)
    }
}
