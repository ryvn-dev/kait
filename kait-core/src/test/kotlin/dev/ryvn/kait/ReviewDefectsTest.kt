package dev.ryvn.kait

import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class ReviewDefectsTest {

    private fun hideDelete(request: ModelRequest) =
        request.copy(tools = request.tools.filter { it.name != "delete" })

    @Test
    fun aSlowStreamConsumerDoesNotTripModelCallTimeout() = runTest {
        val words = (1..200).map { "w$it " }
        val agent = createAgent {
            model = FakeModel(listOf(FakeStep.Reply(words.joinToString(""), chunks = words)))
            timeout = null
            modelCallTimeout = 5.seconds
        }
        val events = mutableListOf<AgentEvent>()
        val failure = runCatching {
            agent.stream("go").collect { delay(100.milliseconds); events += it }
        }.exceptionOrNull()
        assertNull(failure, "stream failed after ${events.size} events: $failure")
        assertEquals(words.joinToString(""), events.filterIsInstance<AgentEvent.Completed>().single().text)
    }

}
