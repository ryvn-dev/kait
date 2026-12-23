@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * A callback of the application that is cut off by its own time limit, or waits for work of its own that was
 * cancelled, while nobody cancelled the run: that is the callback's failure, never the run's cancellation.
 */
class CallbackTimeoutTest {
    @Serializable
    private data class Order(val id: String)

    private suspend fun ownTimeout(): Nothing = withTimeout(20.milliseconds) { awaitCancellation() }

    private suspend fun cancelledWork(): Nothing {
        CompletableDeferred<Unit>().apply { cancel() }.await()
        error("The await of cancelled work returned.")
    }

    private var booked = 0
    private val ends = mutableListOf<RunEnd>()

    private fun agent(
        vararg steps: FakeStep = arrayOf(FakeStep.reply("done")),
        store: ExecutionStore? = null,
        history: Checkpointer? = null,
        configure: AgentBuilder<Unit>.() -> Unit,
    ): Agent<Unit> = createAgent<Unit> {
        model = FakeModel.ofSteps(*steps)
        maxRetries = 0
        executionStore = store
        checkpointer = history
        middleware {
            use(
                object : AgentMiddleware<Unit> {
                    override suspend fun afterAgent(state: AgentState, end: RunEnd, context: Unit): AgentState = state.also { ends += end }
                },
            )
        }
        configure()
    }

    private val booking = arrayOf(FakeStep.toolCall("book", """{"id":"o-7"}"""), FakeStep.reply("done"))

    private fun AgentBuilder<Unit>.bookTool() = tools {
        writeTool<Order>("book", "Books an order.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { order, _ -> "book:${order.id}" }) { _, _, _ ->
            booked++
            "booked"
        }
    }

    @Test
    fun `an afterAgent hook that waits for cancelled work fails the run as any failing hook does, and the other hooks run`() = runTest {
        val failures = mapOf<String, suspend () -> Unit>(
            "plain" to { throw IllegalStateException("flush failed") }, "timeout" to { ownTimeout() }, "cancelled" to { cancelledWork() },
        )
        for ((name, failure) in failures) {
            ends.clear()
            val store = InMemoryExecutionStore()
            val thrown = runCatching {
                agent(store = store) { middleware { afterAgent { state -> state.also { failure() } } } }.start("go", Unit, "r1", owner = null)
            }.exceptionOrNull()

            assertIs<IllegalStateException>(thrown, name)
            assertFalse(thrown is CancellationException, "$name: $thrown")
            assertIs<RunEnd.Failed>(ends.single(), name)
            assertEquals(RunStatus.Finished, store.loadRun("r1")!!.run.status, name)
        }
    }

    @Test
    fun `a tool restriction cut off by its own time limit denies the call`() = runTest {
        val result = agent(*booking) {
            bookTool()
            restrictTools("hours") { _, _ -> ownTimeout() }
        }.invoke("go", Unit)

        assertEquals(0, booked)
        val output = result.messages.filterIsInstance<Message.ToolOutput>().single()
        assertTrue(output.isError && "restrictions fail closed" in output.text, output.text)
    }

    @Test
    fun `an approval condition that waits for cancelled work needs a person`() = runTest {
        val store = InMemoryExecutionStore()
        val asked = agent(*booking, store = store) {
            tools {
                writeTool<Order>(
                    "book", "Books an order.",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { order, _ -> "book:${order.id}" },
                    approval = requireApproval(
                        principal = { _, _ -> "alice" }, tenant = { _, _ -> "acme" }, domainVersion = { _, _ -> "order@1" },
                        approvers = { _, _ -> true }, expiresIn = 30.minutes,
                        onlyWhen = { _, _ -> throw CancellationException("the rules were reloaded") },
                    ),
                ) { _, _, _ -> "booked" }
            }
        }

        assertIs<Turn.AwaitingApproval>(asked.start("go", Unit, "r1", owner = TurnOwner("alice", "acme")))
    }

    @Test
    fun `a conversation save cut off by its own time limit is KAIT-E106 with the answer`() = runTest {
        val slow = object : Checkpointer {
            override suspend fun load(conversationId: String): List<Message> = emptyList()

            override suspend fun save(conversationId: String, messages: List<Message>) = ownTimeout()

            override val versioning: CheckpointVersioning = CheckpointVersioning.LastWriterWins
        }

        val thrown = runCatching { agent(history = slow) {}.invoke("go", Unit, conversationId = "c") }.exceptionOrNull()

        assertEquals("done", assertIs<CheckpointException>(thrown, "$thrown").result.text)
        assertIs<TimeoutCancellationException>(thrown.cause)
    }

    @Test
    fun `a callback whose own time limit ends after the run's leaves the caller the run's timeout`() = runTest {
        val store = InMemoryExecutionStore()
        val runs = mapOf<String, suspend (Agent<Unit>, String) -> Any?>(
            "invoke" to { agent, _ -> agent.invoke("go", Unit) },
            "start" to { agent, id -> agent.start("go", Unit, id, owner = null) },
            "resume" to { agent, id ->
                runCatching {
                    agent(FakeStep.error(ProviderException(503, "busy")), store = store) {}.start("go", Unit, id, owner = null)
                }
                ends.clear()
                agent.resume(id, Unit, owner = null)
            },
        )
        for (own in listOf(50.milliseconds, 200.milliseconds)) for ((name, run) in runs) {
            ends.clear()
            val late = agent(store = store) {
                timeout = 100.milliseconds
                middleware {
                    afterModel { state -> state.also { withTimeout(own) { withContext(NonCancellable) { delay(300.milliseconds) } } } }
                }
            }

            val thrown = runCatching { run(late, "$name-$own") }.exceptionOrNull()

            assertIs<KaitTimeoutException>(thrown, "$name with $own: $thrown")
            // A limit that ended before the run's reaches Kait as the run's own cancellation: nothing is left to suppress.
            val suppressed = thrown.suppressed.map { it is TimeoutCancellationException }
            assertEquals(if (own < 100.milliseconds) emptyList() else listOf(true), suppressed, "$name with $own")
            assertIs<KaitTimeoutException>(assertIs<RunEnd.Failed>(ends.single(), "$name with $own").error, "$name with $own")
        }
    }

    @Test
    fun `a cancelled run stays cancelled in every hook`() = runTest {
        val reached = CompletableDeferred<Unit>()
        var thrown: Throwable? = null
        val run = launch {
            try {
                agent { middleware { beforeModel { reached.complete(Unit); awaitCancellation() } } }.invoke("go", Unit)
            } catch (e: Throwable) {
                thrown = e
                throw e
            }
        }
        reached.await()
        run.cancelAndJoin()

        assertIs<CancellationException>(thrown)
        assertEquals(RunEnd.Cancelled, ends.single())
    }
}
