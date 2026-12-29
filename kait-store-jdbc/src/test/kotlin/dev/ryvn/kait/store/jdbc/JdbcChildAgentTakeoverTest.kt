@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.Agent
import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.AgentState
import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ApprovalRecord
import dev.ryvn.kait.ApprovalState
import dev.ryvn.kait.ConversationStore
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.ConversationStoreCheckpointer
import dev.ryvn.kait.core.childAgent
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import dev.ryvn.kait.store.jdbc.undertest.ALSO_WITH_CODEC
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Two processes over one delegation in a database: they resume it at the same moment, or one is cancelled in the middle
 * and the other takes over at once. The child's write runs once.
 */
@Tag(ALSO_WITH_CODEC)
abstract class JdbcChildAgentTakeoverTest {

    /** A new store over the tables of this test, as a separate process would open it. */
    protected abstract fun process(): JdbcExecutionStore

    /** A new conversation store over the tables of this test. */
    protected abstract fun conversations(): JdbcConversationStore

    protected open fun prepareStorage() {}

    protected open fun disposeStorage() {}

    @BeforeEach
    fun createTables(): Unit = runBlocking {
        prepareStorage()
        process().createSchema()
        conversations().createSchema()
    }

    @AfterEach
    fun dropTables() = disposeStorage()

    private val owner = TurnOwner(principal = "alice", tenant = "acme")

    /** What the agents of one turn did, in whichever process, and the point one of them is held [at]. */
    private inner class Desk(val runId: String) {
        val reserved = CopyOnWriteArrayList<String>()
        val parentModel = FakeModel.byRound(FakeStep.toolCall("stock", """{"message":"reserve the lamp"}"""), FakeStep.reply("reserved it"))
        val childModel = FakeModel.byRound(FakeStep.toolCall("reserve", """{"item":"lamp"}"""), FakeStep.reply("done"))
        val entered = AtomicInteger()
        val reached = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        @Volatile
        var at: String? = null

        @Volatile
        var onReserve: suspend () -> Unit = {}

        suspend fun pass(point: String) {
            if (point != at) return
            reached.complete(Unit)
            release.await()
        }

        fun work(): List<Int> = listOf(parentModel.requests.size, childModel.requests.size, entered.get())

        /** The parent and its child agent over the same tables, as one more process builds them. */
        fun parent(): Agent<String> {
            val store = HeldLeases(process(), ::pass, runId)
            val history = conversations()
            val child = createAgent<String> {
                model = childModel
                executionStore = store
                maxRetries = 0
                restrictTools("shelf") { _, _ -> allow("child rule") }
                middleware { use(cleanup("child cleanup")) }
                tools {
                    writeTool<ChildReserve>(
                        "reserve", "Reserve an item",
                        allow = { _, _ -> ToolDecision.Allow },
                        idempotencyKey = { request, principal -> "reserve:$principal:${request.item}" },
                        approval = requireApproval(
                            principal = { _, principal -> principal },
                            tenant = { _, _ -> "acme" },
                            domainVersion = { _, _ -> "stock@1" },
                            approvers = { _, decidedBy -> decidedBy.startsWith("manager-") },
                            expiresIn = 30.minutes,
                        ),
                    ) { request, _, _ ->
                        entered.incrementAndGet()
                        onReserve()
                        reserved += request.item
                        "the ${request.item}"
                    }
                }
            }
            return createAgent<String> {
                model = parentModel
                executionStore = store
                maxRetries = 0
                checkpointer = ConversationStoreCheckpointer(
                    object : ConversationStore by history {
                        override suspend fun save(conversationId: String, messages: List<Message>, expectedVersion: Long): Long {
                            pass("history")
                            return history.save(conversationId, messages, expectedVersion)
                        }
                    },
                )
                middleware { use(cleanup("parent cleanup")) }
                childAgent("stock", child, "Reserves items in stock") { _, _ -> allow("parent rule") }
            }
        }

        private suspend fun allow(point: String): ToolDecision {
            pass(point)
            return ToolDecision.Allow
        }

        private fun cleanup(point: String) = object : AgentMiddleware<String> {
            override suspend fun afterAgent(state: AgentState, context: String): AgentState = state.also { pass(point) }
        }

        /** Starts the turn, which pauses for the child's reservation, and returns the decision that approves it. */
        suspend fun paused(): ApprovalDecision {
            val turn = parent().start("Reserve", "alice", runId, "thread-$runId", owner)
            return ApprovalDecision.approve(assertIs<Turn.AwaitingApproval>(turn).approvals.single().approvalId, by = "manager-bob")
        }

        suspend fun resume(vararg decisions: ApprovalDecision): Turn = parent().resume(runId, "alice", owner, *decisions)
    }

    private suspend fun status(runId: String): RunStatus = process().loadRun(runId)!!.run.status

    @Test
    fun `of two processes that resume one root at the same moment one goes on, and the child's write runs once`(): Unit = runBlocking {
        repeat(ROUNDS) { round ->
            withTimeout(60.seconds) {
                val desk = Desk("race-$round")
                val approve = desk.paused()
                val together = CompletableDeferred<Unit>()
                val turnedAway = CompletableDeferred<Unit>()
                // Whichever process enters the write stays in it until the other one was answered.
                desk.onReserve = { turnedAway.await() }

                val resumes = List(2) {
                    async(Dispatchers.Default) {
                        together.await()
                        runCatching { desk.resume(approve) }.also { turnedAway.complete(Unit) }
                    }
                }
                together.complete(Unit)
                val ends = resumes.awaitAll()

                assertIs<Turn.Completed>(ends.single { it.isSuccess }.getOrThrow())
                val refused = assertIs<ExecutionConflictException>(ends.single { it.isFailure }.exceptionOrNull())
                assertEquals(ExecutionConflictReason.StepRunning to desk.runId, refused.reason to refused.runId)
                val late = assertFailsWith<ExecutionConflictException> { desk.resume() }
                assertEquals(ExecutionConflictReason.RunFinished to desk.runId, late.reason to late.runId)
                assertEquals(listOf(2, 2, 1), desk.work(), "round $round")
                assertEquals(listOf("lamp"), desk.reserved, "round $round")
            }
        }
    }

    @Test
    fun `a resume cancelled anywhere in a delegation leaves both runs to another process at once, and nothing is written twice`(): Unit =
        runBlocking {
            val points = listOf(
                "root lease", "decision", "decided", "parent rule", "child lease", "child rule", "child cleanup", "history", "parent cleanup",
            )
            for (where in points) withTimeout(60.seconds) {
                val desk = Desk(where.replace(' ', '-'))
                val child = childId(desk.runId)
                val approve = desk.paused()

                desk.at = where
                val running = launch { desk.resume(approve) }
                desk.reached.await()
                val before = desk.work()
                running.cancel()
                desk.release.complete(Unit)
                running.join()
                desk.at = null

                assertEquals(before, desk.work(), "$where: work went on after the cancellation")
                val next = process()
                for (runId in listOf(desk.runId, child)) if (status(runId) != RunStatus.Finished) next.withRunLease(runId) { }
                val undecided = where == "root lease" || where == "decision"
                assertEquals(
                    if (undecided) ApprovalState.Pending else ApprovalState.Approved, next.loadRun(child)!!.approvals.single().state, where,
                )
                if (where == "parent cleanup") {
                    val finished = assertFailsWith<ExecutionConflictException> { desk.resume() }
                    assertEquals(ExecutionConflictReason.RunFinished, finished.reason)
                } else {
                    val turn = desk.resume(*if (undecided) arrayOf(approve) else emptyArray())
                    assertEquals("reserved it", assertIs<Turn.Completed>(turn, where).result.text)
                }
                assertEquals(listOf(RunStatus.Finished, RunStatus.Finished), listOf(status(desk.runId), status(child)), where)
                assertEquals(listOf(2, 2, 1), desk.work(), where)
                assertEquals(listOf("lamp"), desk.reserved, where)
                assertEquals(1, conversations().load("thread-${desk.runId}").version, where)
            }
        }

    private companion object {
        const val ROUNDS = 10
    }
}

/** [store] as a process sees it that calls [pass] under each run lease it takes, and around each decision it records. */
private class HeldLeases(
    private val store: JdbcExecutionStore,
    private val pass: suspend (point: String) -> Unit,
    private val root: String,
) : RunLeases by store {
    override suspend fun <T> withRunLease(runId: String, block: suspend () -> T): T = store.withRunLease(runId) {
        pass(if (runId == root) "root lease" else "child lease")
        block()
    }

    override suspend fun decideApproval(
        runId: String,
        approvalId: String,
        approved: Boolean,
        decidedBy: String,
        approvers: suspend (approval: ApprovalRecord, decidedBy: String) -> Boolean,
    ): ApprovalRecord? {
        pass("decision")
        return store.decideApproval(runId, approvalId, approved, decidedBy, approvers).also { pass("decided") }
    }
}
