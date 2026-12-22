@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.guide.delegation

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.childAgent
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.start
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class ScriptedDelegationTest {
    @Test
    fun `the shop hands the task to the warehouse`() = runBlocking {
        val store = InMemoryExecutionStore()
        val warehouseModel = FakeModel.scripted("There are 4 lamps.")
        val warehouse = createAgent {
            model = warehouseModel
            executionStore = store
        }
        val shop = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("warehouse", buildJsonObject { put("message", "How many lamps are in stock?") }),
                FakeStep.reply("We have 4 lamps."),
            )
            executionStore = store
            childAgent("warehouse", warehouse, "Knows what is in stock.") { _, _ -> ToolDecision.Allow }
        }

        val turn = shop.start("Do you have lamps?", runId = "shop-1", owner = TurnOwner(principal = "ann", tenant = "acme"))

        assertEquals("We have 4 lamps.", assertIs<Turn.Completed>(turn).result.text)
        val task = warehouseModel.requests.single().messages.filterIsInstance<Message.User>().single().text
        assertEquals("How many lamps are in stock?", task)
    }
}
