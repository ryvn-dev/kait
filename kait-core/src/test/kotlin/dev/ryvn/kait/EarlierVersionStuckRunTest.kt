@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.ConversationStoreCheckpointer
import dev.ryvn.kait.core.InMemoryConversationStore
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.finishRun
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A turn as 0.2.0-alpha.2 left it in its store when the finish of its run was not stored: the booking ran, the
 * conversation holds the answer, and the run is marked as stopped among afterAgent hooks though the agent has none.
 */
class EarlierVersionStuckRunTest {
    private val store = InMemoryExecutionStore(clock = TestClock(at("10:00")))
    private val conversations = InMemoryConversationStore()
    private val alice = Customer("alice")
    private val booked = CopyOnWriteArrayList<String>()
    private var asked = 0

    private suspend fun storeStuckRun() {
        var version = store.saveRun("r1", RunStatus.Running, Json.parseToJsonElement(STATE), RunSnapshot.NO_VERSION)
        val step = StepKey("tool-call:0:0", 0)
        version = store.startStep("r1", step, Json.parseToJsonElement(INTENT), version)
        version = store.completeStep("r1", step, Json.parseToJsonElement(RESULT), version)
        store.saveRun("r1", RunStatus.Running, Json.parseToJsonElement(STATE), version)
        conversations.save("t1", ANSWERED, conversations.load("t1").version)
    }

    /** The agent the turn was started with: an afterModel hook, and no afterAgent hook. */
    private fun agent(): Agent<Customer> = createAgent<Customer> {
        model = FakeModel { request ->
            asked++
            if (request.messages.last() is Message.ToolOutput) ModelResponse(Message.Assistant("booked")) else calls(book("c$asked"))
        }
        executionStore = store
        checkpointer = ConversationStoreCheckpointer(conversations)
        tools {
            writeTool<BookingRequest>(
                "create_booking", "Book a hotel",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { request, _ -> "book:${request.hotel}" },
            ) { request, _, _ ->
                booked += request.hotel
                "booked ${request.hotel}"
            }
        }
        middleware { afterModel { state -> state } }
    }

    @Test
    fun `a run that 0_2_0-alpha_2 left answered and unfinished is told by its record`(): Unit = runBlocking {
        storeStuckRun()

        val stored = store.loadRun("r1")!!
        val state = stored.run.state.jsonObject

        assertEquals(listOf("r1"), store.listResumableRuns(10).map { it.runId })
        assertEquals(RunStatus.Running, stored.run.status)
        assertEquals("committing", state.getValue("phase").jsonPrimitive.content)
        assertEquals("true", state.getValue("cleanup").jsonPrimitive.content)
        assertEquals(emptyList(), stored.outcomeUnknown)
        assertEquals("booked", (conversations.load("t1").messages.last() as Message.Assistant).text)
        repeat(2) {
            val refused = assertFailsWith<CheckpointException> { agent().resume("r1", alice, aliceOwner) }
            assertEquals("booked", refused.result.text)
            assertTrue("afterAgent hooks were running" in refused.message!!, refused.message)
            assertTrue("finishRun" in refused.message!!, refused.message)
        }
        assertEquals(0, asked)
        assertEquals(emptyList(), booked)
    }

    @Test
    fun `finishRun frees it, keeps its steps and its conversation, and gives up its state and every later resume`(): Unit = runBlocking {
        storeStuckRun()
        assertFailsWith<CheckpointException> { agent().resume("r1", alice, aliceOwner) }

        store.finishRun("r1")

        val finished = store.loadRun("r1")!!
        assertEquals(RunStatus.Finished, finished.run.status)
        assertEquals(emptyList(), store.listResumableRuns(10))
        val kept = finished.run.state.jsonObject
        assertTrue("owner" in kept, "$kept")
        assertTrue("messages" !in kept && "text" !in kept, "the history or the answer stays in the run: $kept")
        val step = assertIs<StepRecord.Completed>(finished.steps.single())
        assertEquals("booked hotel-1", step.result.jsonObject.getValue("text").jsonPrimitive.content)
        assertEquals(ANSWERED, conversations.load("t1").messages)
        val gone = assertFailsWith<ExecutionConflictException> { agent().resume("r1", alice, aliceOwner) }
        assertEquals(ExecutionConflictReason.RunFinished, gone.reason)

        assertIs<Turn.Completed>(agent().start("Once more", alice, "r2", "t1", aliceOwner))

        assertEquals(2, conversations.load("t1").messages.count { it is Message.User })
        assertEquals(RunStatus.Finished, store.loadRun("r2")!!.run.status)
        assertEquals(listOf("hotel-1"), booked, "only the later turn wrote")
    }

    private companion object {
        val ANSWERED: List<Message> = listOf(
            Message.User("Book it"),
            Message.Assistant("", toolCalls = listOf(book("c1"))),
            Message.ToolOutput("c1", "booked hotel-1", toolName = "create_booking"),
            Message.Assistant("booked"),
        )
        const val INTENT = """{"v":1,"tool":"create_booking","argumentsHash":"sha256:0274f3e9a2910abd55beceb555cee11527e8429bbff76f33fa0fc462f64903ab","idempotencyKey":"book:hotel-1","owner":"44cf17e1-798e-4af9-be39-1113de871f72","leaseUntil":"2026-01-05T10:02:30Z"}"""
        const val RESULT = """{"v":1,"outcome":"completed","text":"booked hotel-1"}"""
        const val STATE = """
            {
            "kaitTurn":5,"owner":{"principal":"alice","tenant":"acme"},"leased":false,"child":null,"phase":"committing",
            "conversationId":"t1","conversationMode":"compareAndSet","conversationVersion":0,
            "messages":[
              {"type":"dev.ryvn.kait.Message.User","text":"Book it"},
              {"type":"dev.ryvn.kait.Message.Assistant","text":"","toolCalls":[{"id":"c1","name":"create_booking","arguments":{"hotel":"hotel-1","price":200}}]},
              {"type":"dev.ryvn.kait.Message.ToolResult","toolCallId":"c1","text":"booked hotel-1","toolName":"create_booking"},
              {"type":"dev.ryvn.kait.Message.Assistant","text":"booked"}
            ],
            "messageIds":[0,1,2,3],"discarded":[],"step":1,"reasksUsed":0,"inputTokens":0,"outputTokens":0,
            "completedToolCalls":["create_booking"],"providerAttempts":2,"limitCounts":{},
            "text":"booked","finishReason":"Stop","cleanup":true
            }
        """
    }
}
