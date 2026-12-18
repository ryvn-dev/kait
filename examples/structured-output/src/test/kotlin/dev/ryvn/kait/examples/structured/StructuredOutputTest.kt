package dev.ryvn.kait.examples.structured

import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class StructuredOutputTest {

    private val billingJson = """{"category":"BILLING","priority":1,"summary":"Charged twice"}"""

    @Test
    fun `valid JSON becomes a typed ticket`() = runTest {
        val model = FakeModel.scripted(billingJson)

        val result = triage(triageAgent(model), "I was charged twice.")

        assertEquals(Triage.Classified(Ticket(Category.BILLING, 1, "Charged twice")), result)
        assertNotNull(model.requests.single().responseSchema)
    }

    @Test
    fun `one invalid reply is repaired inside the same call`() = runTest {
        val model = FakeModel.scripted("Sure! It is a billing issue.", billingJson)

        val result = triage(triageAgent(model), "I was charged twice.")

        assertIs<Triage.Classified>(result)
        val correction = model.requests[1].messages.last()
        assertIs<Message.User>(correction)
        assertTrue(correction.text.contains("no JSON object"), correction.text)
    }

    @Test
    fun `output that stays invalid surfaces as StructuredOutputException`() = runTest {
        val model = FakeModel.scripted("Sounds like a bug.", "Definitely a bug.")

        val result = triage(triageAgent(model), "The export button crashes.")

        assertIs<Triage.NeedsHuman>(result)
        assertTrue(result.reason.contains("Ticket"), result.reason)
        assertEquals(2, model.requests.size)
    }

    @Test
    fun `domain validation failures use the same repair turn`() = runTest {
        val outOfRange = """{"category":"BUG","priority":7,"summary":"Crash"}"""
        val model = FakeModel.scripted(outOfRange, outOfRange)

        val result = triage(triageAgent(model), "The export button crashes.")

        assertIs<Triage.NeedsHuman>(result)
        assertTrue(result.reason.contains("priority must be 1, 2 or 3"), result.reason)
    }

    @Test
    fun `truncated output is never returned as a ticket`() = runTest {
        val model = FakeModel.ofSteps(
            FakeStep.Reply("""{"category":"BUG","prio""", finishReason = FinishReason.Length),
            FakeStep.Reply("""{"category":"BUG","prio""", finishReason = FinishReason.Length),
        )

        val result = triage(triageAgent(model), "The export button crashes.")

        assertIs<Triage.NeedsHuman>(result)
        assertTrue(result.reason.contains("truncated"), result.reason)
    }
}
