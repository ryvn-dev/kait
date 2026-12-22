@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** What the run timeout (KAIT-E103) says of a write that was running when it fired: its outcome is unknown. */
class WriteCutOffMessageTest {
    @Serializable
    private data class Room(val id: String)

    private val store = InMemoryExecutionStore()

    private fun agent(tool: String = "book", hangs: Boolean = true): SimpleAgent = createAgent {
        model = FakeModel.ofSteps(FakeStep.toolCall(tool, """{"id":"r-7"}"""), FakeStep.reply("done"))
        maxRetries = 0
        timeout = 5.seconds
        executionStore = store
        tools {
            writeTool<Room>("book", "Books a room.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { room, _ -> "book:${room.id}" }) { _, _, _ ->
                if (hangs) awaitCancellation()
                "booked"
            }
            readTool<Room>("look", "Looks at a room.") { awaitCancellation() }
        }
    }

    private fun assertUnknownWrite(timeout: KaitTimeoutException, key: String = "book:r-7") {
        val message = timeout.message!!
        assertTrue("tool 'book' was still running" in message, message)
        assertTrue("may have taken effect" in message, message)
        assertTrue("idempotency key '$key'" in message, message)
        assertTrue("ask the other system" in message, message)
        assertEquals(5.seconds, timeout.timeout)
        assertFalse(timeout.perModelCall)
    }

    @Test
    fun `without a store it names the write and its key to ask the other system by`() = runTest {
        for (run in listOf<suspend (SimpleAgent) -> Unit>({ it.invoke("go") }, { it.stream("go").collect() })) {
            val timeout = assertFailsWith<KaitTimeoutException> { run(agent()) }
            assertUnknownWrite(timeout)
            assertFalse("reconcile" in timeout.message!!, timeout.message)
        }
    }

    @Test
    fun `in a stored turn it names the step that is open and how to reconcile it`() = runTest {
        val timeout = assertFailsWith<KaitTimeoutException> { agent().start("go", runId = "r1", owner = null) }

        assertUnknownWrite(timeout)
        val step = store.loadRun("r1")!!.outcomeUnknown.single().step
        val message = timeout.message!!
        assertTrue("step '${step.id}' version ${step.version} of run 'r1'" in message, message)
        for (name in listOf("loadRun", "outcomeUnknown", "reconcileCompleted", "reconcileFailed")) assertTrue(name in message, message)
    }

    @Test
    fun `in a durable step of a run scope it names that step`() = runTest {
        val call = ToolCall("c1", "book", buildJsonObject { put("id", "r-7") })
        val timeout = assertFailsWith<KaitTimeoutException> {
            agent().runScope(store, "scope-1") { durableStep<String>("reserve", 2, boundTo = "r-7") { tools.call(call, 0, 0).text } }
        }

        assertUnknownWrite(timeout)
        assertTrue("step 'reserve' version 2 of run 'scope-1'" in timeout.message!!, timeout.message)
    }

    @Test
    fun `of several calls running it names the write though a read started first`() = runTest {
        val timeout = assertFailsWith<KaitTimeoutException> {
            agent().runScope {
                coroutineScope {
                    launch { tools.call(ToolCall("c1", "look", buildJsonObject { put("id", "r-1") }), 0, 0) }
                    for (n in 8..9) launch { delay(1.seconds); tools.call(ToolCall("c$n", "book", buildJsonObject { put("id", "r-$n") }), 0, n) }
                }
            }
        }
        assertUnknownWrite(timeout, "book:r-8")
        assertUnknownWrite(timeout, "book:r-9")
    }

    @Test
    fun `a timeout with only a read running, or after the write ended, says nothing of a write`() = runTest {
        val read = assertFailsWith<KaitTimeoutException> { agent("look").invoke("go") }
        val ended = assertFailsWith<KaitTimeoutException> {
            agent(hangs = false).runScope {
                tools.call(ToolCall("c1", "book", buildJsonObject { put("id", "r-7") }), 0, 0)
                awaitCancellation()
            }
        }
        assertEquals(
            "KAIT-E103: Agent run timed out after 5s while tool 'look' was still running (toolCallTimeout in createAgent { } " +
                "bounds each attempt of a tool, as does a time limit inside the tool). Raise timeout in createAgent " +
                "{ timeout = ... }, set timeout = null to disable it, or shorten the task.",
            read.message,
        )
        assertEquals(KaitTimeoutException(5.seconds).message, ended.message)
    }
}
