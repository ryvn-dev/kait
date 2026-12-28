@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.released

import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.ToolContent
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openFile
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.toolFile
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@Serializable
private class Chart(val of: String)

/**
 * A tool of this build that keeps a file, in an agent whose execution store is a class compiled against the released
 * version: [OwnStore] and [releasedInMemoryStore] come from the tests that are compiled against the released modules.
 */
class ReleasedStoreFileTest {
    private val chart = "sales by month".toByteArray()

    private fun agent(store: ExecutionStore) = createAgent {
        model = FakeModel.byRound(FakeStep.toolCall("make_chart", """{"of":"sales"}"""), FakeStep.reply("done"))
        executionStore = store
        tools { readTool<Chart, ToolContent>("make_chart", "Draws a chart") { ToolContent("A chart.").withParts(listOf(toolFile(chart, name = "chart.txt"))) } }
    }

    @Test
    fun `an agent with a store compiled against the released version is built, and its first file is refused with the line to add`() = runBlocking<Unit> {
        val own = agent(OwnStore(releasedInMemoryStore()))

        val refused = assertFailsWith<KaitConfigurationException> { own.invoke("Chart the sales") }

        assertEquals("KAIT-E247", refused.code)
        assertTrue("fileStore = " in refused.message.orEmpty() && "OwnStore" in refused.message.orEmpty(), refused.message)
    }

    @Test
    fun `the in-memory store made with the released constructor keeps the file of a tool of this build`() = runBlocking<Unit> {
        val agent = agent(releasedInMemoryStore())

        val result = agent.invoke("Chart the sales")

        assertContentEquals(chart, agent.openFile(result.runId, result.files.single().id, owner = null)!!.use { it.readBytes() })
    }
}
