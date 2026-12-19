@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class ProviderAttemptCountTest {
    @Test
    fun `providerAttemptCount counts every provider attempt in the run and resets next run`() = runTest {
        var calls = 0
        val model = FakeModel {
            calls++
            if (calls == 1) throw ProviderException(503, "provider unavailable")
            ModelResponse(Message.Assistant("ok"))
        }
        val counts = mutableListOf<Pair<Int, Int>>()
        val agent = createAgent {
            this.model = model
            middleware {
                wrapModelCall { request, handler ->
                    val run = currentCoroutineContext()[KaitRun]!!
                    val before = run.providerAttemptCount()
                    val response = handler(request)
                    counts += before to run.providerAttemptCount()
                    response
                }
            }
        }
        assertEquals("ok", agent.invoke("first").text)
        assertEquals("ok", agent.invoke("second").text)
        assertEquals(listOf(0 to 2, 0 to 1), counts)
        assertEquals(3, calls)
    }
}
