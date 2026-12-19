package dev.ryvn.kait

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

@Serializable
data class HeldAnswer(val label: String)

class HeldItemsTest {

    @Test
    fun structuredResultCarriesValueUsageAndRunId() = runTest {
        val agent = createAgent {
            model = FakeModel(
                listOf(
                    FakeStep.Reply("not json", Usage(10, 5)),
                    FakeStep.Reply("""{"label":"ok"}""", Usage(20, 7)),
                    FakeStep.Reply("""{"label":"ok"}"""),
                ),
            )
        }
        val result = agent.invokeStructured<HeldAnswer>("classify")
        assertEquals("ok", result.value.label)
        assertEquals(Usage(30, 12), result.usage)
        assertTrue(result.runId.isNotBlank())
        assertEquals("ok", agent.invoke<HeldAnswer>("again").label)
    }

}
