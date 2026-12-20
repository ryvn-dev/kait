package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class RunEndTest {

    @Test
    fun afterAgentSeesRunEnd() = runTest {
        val ends = mutableListOf<RunEnd>()
        val ok = createAgent {
            model = FakeModel.scripted("done")
            middleware { afterAgent { state, end, _ -> ends += end; state } }
        }
        ok.invoke("hi")
        assertTrue(ends.single() is RunEnd.Completed)

        val bad = createAgent {
            model = FakeModel(listOf(FakeStep.Error(ProviderException(500, "down"))))
            maxRetries = 0
            middleware { afterAgent { state, end, _ -> ends += end; state } }
        }
        assertFailsWith<ProviderException> { bad.invoke("hi") }
        assertTrue(ends.last() is RunEnd.Failed)
    }
}
