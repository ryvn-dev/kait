@file:OptIn(ExperimentalKaitApi::class, ExperimentalCoroutinesApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class RunRegistryEarlyCancelTest {
    @Test
    fun `a run cancelled before it was dispatched asks no model and ends cancelled, once, for every observer`() = runTest {
        val model = FakeModel.scripted("hi")
        val runs = RunRegistry(createAgent<Unit> { this.model = model }, backgroundScope)
        assertTrue(runs.start("go", Unit, "left"))
        assertTrue(runs.start("go", Unit, "stays"))
        val early = async(start = CoroutineStart.UNDISPATCHED) { runs.observe("left")!!.observed() }

        assertEquals(0, model.requests.size, "a run was dispatched before the cancel")
        assertTrue(runs.cancel("left"))
        runCurrent()

        assertTrue(early.isCompleted)
        for (observed in listOf(early.await(), runs.observe("left")!!.observed())) {
            assertEquals("KAIT-E130", assertIs<RunCancelledException>(observed.failure).code)
            assertEquals(emptyList(), observed.events)
        }
        assertFalse(runs.cancel("left"))
        assertFalse(runs.start("go", Unit, "left"))
        assertIs<AgentEvent.Completed>(runs.observe("stays")!!.observed().events.last())
        assertEquals(1, model.requests.size, "only the run that was not cancelled asks")
    }
}
