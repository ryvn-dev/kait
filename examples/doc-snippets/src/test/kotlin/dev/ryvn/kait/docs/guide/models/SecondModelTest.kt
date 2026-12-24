package dev.ryvn.kait.docs.guide.models

import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class SecondModelTest {
    @Test
    fun `the second model answers after the first used up the agent's retries`() = runTest {
        var attempts = 0
        val first = FakeModel {
            attempts++
            throw ProviderException(503, "busy")
        }
        val second = FakeModel.ofSteps(FakeStep.reply("from the second"))

        val result = withSecondModel(first, second).invoke("hi")

        assertEquals("from the second", result.text)
        assertEquals(4, attempts, "one attempt and the default three retries")
        assertEquals(1, second.requests.size)
    }
}
