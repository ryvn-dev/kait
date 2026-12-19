package dev.ryvn.kait

import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

@Serializable
private data class ReaskBox(val value: String)

class ReaskHistoryTest {
    @Test
    fun `reask then structured repair leaves clean history`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("bad", "not json", """{"value":"ok"}""")
            middleware {
                afterModel { state ->
                    if ((state.messages.lastOrNull() as? Message.Assistant)?.text == "bad") {
                        reask("feedback-bad")
                    }
                    state
                }
            }
        }
        val result = agent.invoke<ReaskBox>("q")
        assertEquals("ok", result.value)
    }

    @Test
    fun `reask then repair result messages exclude repair turn`() = runTest {
        val checkpointer = InMemoryCheckpointer()
        val agent = createAgent {
            model = FakeModel.scripted("bad", "not json", """{"value":"ok"}""")
            this.checkpointer = checkpointer
            middleware {
                afterModel { state ->
                    if ((state.messages.lastOrNull() as? Message.Assistant)?.text == "bad") {
                        reask("feedback-bad")
                    }
                    state
                }
            }
        }
        agent.invoke<ReaskBox>("q", conversationId = "t1")
        val saved = checkpointer.load("t1")
        assertEquals(
            listOf(Message.User("q"), Message.Assistant("""{"value":"ok"}""")),
            saved,
        )
    }

}
