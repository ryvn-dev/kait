@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.records.RunRecordsReplayExtension
import dev.ryvn.kait.start
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** That [RunRecordsReplayExtension] watches the runs of a test, and tells a record that does not replay. */
class RunRecordsReplayTest {
    @Test
    fun `every run a test records is read back once it ended`() = runBlocking {
        val store = InMemoryExecutionStore()
        val agent = createAgent<Unit> {
            model = FakeModel { _ -> ModelResponse(Message.Assistant("Done.")) }
            executionStore = store
        }

        agent.start("Go", Unit, "trip", owner = TurnOwner(principal = "sam", tenant = "acme"))

        assertEquals(setOf<Pair<RunRecords, String>>(store to "trip"), RunRecordsReplayExtension.recorded.toSet())
        assertNull(RunRecordsReplayExtension.unreadable(store, "trip"))
    }

    @Test
    fun `a record with a move of a call that was not proposed is told`() = runBlocking {
        val store = InMemoryExecutionStore()
        store.saveRun("trip", RunStatus.Running, JsonNull, RunSnapshot.NO_VERSION)
        store.appendRunEvent(
            "trip", UUID.randomUUID().toString(),
            buildJsonObject {
                put("v", 1)
                put("kind", "tool.moved")
                putJsonObject("data") {
                    put("call", UUID.randomUUID().toString())
                    put("traversal", UUID.randomUUID().toString())
                    put("from", OperationState.Executing.name)
                    put("event", OperationEvent.EndedCompleted.name)
                    put("to", transition(OperationState.Executing, OperationEvent.EndedCompleted).name)
                    put("outcome", ToolCallOutcome.Completed.name)
                }
                putJsonObject("refs") { put("op", "call:1") }
            },
        )

        val told = RunRecordsReplayExtension.unreadable(store, "trip")

        assertTrue(told != null && "moves a traversal that was not proposed" in told, told)
    }
}
