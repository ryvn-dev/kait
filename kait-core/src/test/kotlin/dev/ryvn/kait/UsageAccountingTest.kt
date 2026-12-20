package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class UsageAccountingTest {

    @Test
    fun usageAddedByAWrapperIsCounted() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("answer")
            maxRetries = 0
            middleware {
                wrapModelCall { request, handler ->
                    val response = handler(request)
                    response.withUsage((response.usage ?: Usage()) + Usage(100, 100))
                }
            }
        }
        assertEquals(Usage(110, 105), agent.invoke("go").usage)
    }

    @Test
    fun returnedUsageCannotHideProviderUsageInEitherField() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("answer")
            maxRetries = 0
            middleware {
                wrapModelCall { request, handler ->
                    handler(request).withUsage(Usage(1, 50))
                }
            }
        }
        assertEquals(Usage(10, 50), agent.invoke("go").usage)
    }

    @Test
    fun concurrentHandlerCallsSumEveryProviderUsage() = runBlocking {
        var mismatches = 0
        repeat(40) {
            val model = FakeModel { _ -> ModelResponse(Message.Assistant("r"), Usage(1, 1)) }
            val agent = createAgent {
                this.model = model
                maxRetries = 0
                maxProviderAttempts = 1000
                middleware {
                    wrapModelCall { request, handler ->
                        coroutineScope {
                            (1..64).map { async(Dispatchers.Default) { handler(request) } }
                                .awaitAll().first()
                        }
                    }
                }
            }
            if (agent.invoke("go").usage != Usage(64, 64)) mismatches++
        }
        assertEquals(0, mismatches, "runs with lost usage updates out of 40")
    }

    @Test
    fun cachedResponseUsageIsCountedAsReturned() = runTest {
        val cached = ModelResponse(Message.Assistant("cached"), Usage(10, 5))
        val model = FakeModel.scripted("unused")
        val agent = createAgent {
            this.model = model
            middleware { wrapModelCall { _, _ -> cached } }
        }
        assertEquals(Usage(10, 5), agent.invoke("go").usage)
        assertEquals(0, model.requests.size)

        val free = createAgent {
            this.model = FakeModel.scripted("unused")
            middleware {
                wrapModelCall { _, _ -> ModelResponse(Message.Assistant("cached")) }
            }
        }
        assertEquals(Usage(), free.invoke("go").usage)
    }
}
