package dev.ryvn.kait.examples.grow

import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals

class EvaluateThenGrowTest {

    private fun lookupSteps(topic: String, evidence: String): List<FakeStep> = listOf(
        FakeStep.toolCall("lookup", buildJsonObject { put("topic", topic) }),
        FakeStep.reply("""{"task":"$topic","evidence":"$evidence"}"""),
    )

    @Test
    fun `growing stops when evidence is enough and skips unneeded lookups`() = runTest {
        val sources = Sources(
            mapOf(
                "hotel prices" to "Hotel A costs 9000 for two nights.",
                "flight prices" to "Flights cost 4000.",
                "weather" to "Sunny.",
            ),
        )
        val model = FakeModel.ofSteps(
            FakeStep.reply("""{"enough":false,"tasks":["hotel prices"]}"""),
            *lookupSteps("hotel prices", "Hotel A costs 9000 for two nights.").toTypedArray(),
            FakeStep.reply("""{"enough":true,"tasks":[]}"""),
        )

        val grown = evaluateThenGrow(
            growPlanner(model),
            researcher(model, sources),
            sources,
            question = "Is there a hotel under 10000 for two nights?",
        )

        assertEquals(1, grown.findings.size)
        assertEquals(1, grown.toolCalls)
        assertEquals(2, grown.rounds)
    }

    @Test
    fun `fixed plan baseline spends lookups the grown plan avoids`() = runTest {
        val sources = Sources(
            mapOf(
                "hotel prices" to "Hotel A costs 9000 for two nights.",
                "flight prices" to "Flights cost 4000.",
                "weather" to "Sunny.",
            ),
        )
        val model = FakeModel.ofSteps(
            *lookupSteps("hotel prices", "Hotel A costs 9000 for two nights.").toTypedArray(),
            *lookupSteps("flight prices", "Flights cost 4000.").toTypedArray(),
            *lookupSteps("weather", "Sunny.").toTypedArray(),
        )

        val fixed = fixedPlan(
            researcher(model, sources),
            sources,
            tasks = listOf("hotel prices", "flight prices", "weather"),
        )

        assertEquals(3, fixed.findings.size)
        assertEquals(3, fixed.toolCalls)
    }

    @Test
    fun `growing expands again when the first evidence is not enough`() = runTest {
        val sources = Sources(
            mapOf(
                "hotel prices" to "Hotel A costs 9000 for two nights.",
                "cancellation" to "Free cancellation until check-in.",
            ),
        )
        val model = FakeModel.ofSteps(
            FakeStep.reply("""{"enough":false,"tasks":["hotel prices"]}"""),
            *lookupSteps("hotel prices", "Hotel A costs 9000 for two nights.").toTypedArray(),
            FakeStep.reply("""{"enough":false,"tasks":["cancellation"]}"""),
            *lookupSteps("cancellation", "Free cancellation until check-in.").toTypedArray(),
            FakeStep.reply("""{"enough":true,"tasks":[]}"""),
        )

        val grown = evaluateThenGrow(
            growPlanner(model),
            researcher(model, sources),
            sources,
            question = "Hotel under 10000 with free cancellation?",
        )

        assertEquals(listOf("hotel prices", "cancellation"), grown.findings.map { it.task })
        assertEquals(2, grown.toolCalls)
        assertEquals(3, grown.rounds)
    }
}
