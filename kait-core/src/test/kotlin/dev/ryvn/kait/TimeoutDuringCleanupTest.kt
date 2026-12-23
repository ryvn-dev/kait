@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.ConversationStoreCheckpointer
import dev.ryvn.kait.core.InMemoryConversationStore
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A run timeout that expires while the afterAgent hooks run: the hooks were told how the run ended, and so is the caller. */
class TimeoutDuringCleanupTest {
    private val ends = mutableListOf<RunEnd>()
    private val conversations = InMemoryConversationStore()

    private fun agent(
        asked: ChatModel = FakeModel.ofSteps(FakeStep.reply("done")),
        store: ExecutionStore? = null,
        history: Checkpointer? = ConversationStoreCheckpointer(conversations),
        limit: Duration? = 100.milliseconds,
        hook: Duration = 200.milliseconds,
    ): Agent<Unit> = createAgent<Unit> {
        model = asked
        maxRetries = 0
        timeout = limit
        checkpointer = history
        executionStore = store
        middleware {
            afterAgent { state, end, _ ->
                ends += end
                delay(hook)
                state
            }
        }
    }

    @Test
    fun `an answer whose conversation is saved is returned although the timeout expires in a hook`() = runTest {
        val answered = agent().invoke("go", Unit, conversationId = "c")

        assertEquals("done", answered.text)
        assertIs<RunEnd.Completed>(ends.single())
        assertEquals(2, conversations.load("c").messages.size)

        val streamed = agent().stream("again", Unit, conversationId = "c").toList()
        assertEquals("done", streamed.filterIsInstance<AgentEvent.Completed>().single().text)

        assertEquals("done", agent(history = null).invoke("go", Unit).text, "a run without a conversation has nothing to save")
    }

    @Test
    fun `a turn whose timeout expires in a hook returns the answer it finished with`() = runTest {
        val store = InMemoryExecutionStore()

        val turn = agent(store = store).start("go", Unit, "r1", conversationId = "c", owner = null)

        assertEquals("done", assertIs<Turn.Completed>(turn).result.text)
        assertEquals(RunStatus.Finished, store.loadRun("r1")!!.run.status)
    }

    @Test
    fun `a failure the hooks were told of is thrown although the timeout expires in a hook`() = runTest {
        val refusing = FakeModel.ofSteps(FakeStep.error(ProviderException(400, "bad request")))

        val failure = runCatching { agent(refusing).invoke("go", Unit) }.exceptionOrNull()

        assertEquals(400, assertIs<ProviderException>(failure, "$failure").statusCode)
        assertIs<ProviderException>(assertIs<RunEnd.Failed>(ends.single()).error)
    }

    @Test
    fun `a run scope whose timeout expires in a hook returns what its block returned`() = runTest {
        val value = agent().runScope(Unit) { "booked" }

        assertEquals("booked", value)
        assertIs<RunEnd.Completed>(ends.single())
    }

    @Test
    fun `a run in a scope whose deadline expires in the run's hook still ends with its answer`() = runTest {
        val inner = agent(limit = null)
        var answer: Result<AgentResult>? = null

        val outer = runCatching { agent(hook = Duration.ZERO).runScope(Unit) { runCatching { inner.invoke("go", Unit) }.also { answer = it } } }

        assertEquals("done", answer!!.getOrThrow().text)
        assertIs<KaitTimeoutException>(outer.exceptionOrNull(), "the scope itself ran over its deadline")
    }

    @Test
    fun `a run that reaches its timeout before it has an answer still throws it`() = runTest {
        val late = FakeModel { withContext(NonCancellable) { delay(300) }; ModelResponse(Message.Assistant("late")) }

        assertFailsWith<KaitTimeoutException> { agent(late).invoke("go", Unit) }
        assertFailsWith<KaitTimeoutException> { agent(late, history = null).invoke("go", Unit) }
        assertFailsWith<KaitTimeoutException> { agent().runScope(Unit) { withContext(NonCancellable) { delay(300) } } }
    }

    @Test
    fun `a caller cancelled while a run scope cleans up after its deadline ends cancelled, not failed`() = runTest {
        val scoped = createAgent { model = FakeModel.scripted("unused"); timeout = 50.milliseconds }

        // The scope's deadline passes at 50 ms, its cleanup takes until 150 ms and the caller is cancelled at 80 ms.
        val failure = runCatching {
            coroutineScope {
                val job = launch {
                    scoped.runScope {
                        try {
                            delay(1.seconds)
                        } finally {
                            withContext(NonCancellable) { delay(100.milliseconds) }
                        }
                    }
                }
                delay(80.milliseconds)
                job.cancel()
                job.join()
            }
        }.exceptionOrNull()

        assertNull(failure, "the caller's scope failed with $failure although the caller was cancelled")
    }
}
