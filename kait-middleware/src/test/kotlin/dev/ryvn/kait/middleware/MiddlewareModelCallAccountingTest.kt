@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.middleware

import dev.ryvn.kait.BudgetExceededException
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.KaitRun
import dev.ryvn.kait.KaitTimeoutException
import dev.ryvn.kait.LimitExceededException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.TokenEstimator
import dev.ryvn.kait.Usage
import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.budgetMiddleware
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.runScope
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.withBudget
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

class MiddlewareModelCallAccountingTest {

    private val messageCount = TokenEstimator { it.size }

    private val history = listOf(
        Message.User("u1"),
        Message.Assistant("a1"),
        Message.User("u2"),
        Message.Assistant("a2"),
        Message.User("u3"),
        Message.Assistant("a3"),
    )

    private suspend fun storeWithHistory(): InMemoryCheckpointer =
        InMemoryCheckpointer().also { it.save("t1", history) }

    private fun judgeRequest(judge: ChatModel, text: String): ModelRequest =
        ModelRequest(judge, listOf(Message.System("Reply SAFE or UNSAFE."), Message.User(text)))

    private fun verdict(response: ModelResponse): GuardrailResult =
        if (response.message.text == "SAFE") GuardrailResult.Pass else GuardrailResult.Tripwire("judged unsafe")

    private suspend fun judge(judge: ChatModel, text: String): GuardrailResult =
        verdict(currentCoroutineContext()[KaitRun]!!.callModel(judgeRequest(judge, text)))

    private fun judgeModel(): FakeModel = FakeModel.ofSteps(FakeStep.Reply("SAFE", usage = Usage(400, 100)))

    @Test
    fun `a judge model asked by a guardrail counts in the run usage and provider attempts`() = runTest {
        val judge = judgeModel()
        val agent = createAgent {
            model = FakeModel.scripted("Hi.")
            middleware { use(inputGuardrailMiddleware("judge") { text -> judge(judge, text) }) }
        }
        val result = agent.invoke("hello")
        assertEquals(1, judge.requests.size)
        assertEquals(Usage(410, 105), result.usage)
        assertEquals(2, result.providerAttempts)
    }

    @Test
    fun `a judge model asked by a guardrail trips budgetMiddleware before the agent's model call`() = runTest {
        val model = FakeModel.scripted("unreachable")
        val agent = createAgent {
            this.model = model
            middleware {
                use(budgetMiddleware(maxTokens = 100))
                use(inputGuardrailMiddleware("judge") { text -> judge(judgeModel(), text) })
            }
        }
        val error = assertFailsWith<BudgetExceededException> { agent.invoke("hello") }
        assertEquals(Usage(400, 100), error.usage)
        assertTrue(model.requests.isEmpty())
    }

    @Test
    fun `a judge model asked by a guardrail is charged to the enclosing budget scope`() = runTest {
        val model = FakeModel.scripted("unreachable")
        val agent = createAgent {
            this.model = model
            middleware { use(inputGuardrailMiddleware("judge") { text -> judge(judgeModel(), text) }) }
        }
        assertFailsWith<BudgetExceededException> { withBudget(maxTokens = 100) { agent.invoke("hello") } }
        assertTrue(model.requests.isEmpty())
    }

    @Test
    fun `a summary call counts as a provider attempt of the run`() = runTest {
        val summarizer = FakeModel.scripted("S1")
        val store = storeWithHistory()
        val agent = createAgent {
            model = FakeModel.scripted("r4")
            checkpointer = store
            middleware { use(summarizationMiddleware(summarizer, triggerTokens = 7, keepMessages = 3, estimator = messageCount)) }
        }
        val result = agent.invoke("u4", conversationId = "t1")
        assertEquals(1, summarizer.requests.size)
        assertEquals(2, result.providerAttempts)
    }

    @Test
    fun `maxProviderAttempts caps a summary call together with the agent's calls`() = runTest {
        val summarizer = FakeModel.scripted("S1")
        val model = FakeModel.scripted("unreachable")
        val store = storeWithHistory()
        val agent = createAgent {
            this.model = model
            checkpointer = store
            maxProviderAttempts = 1
            middleware { use(summarizationMiddleware(summarizer, triggerTokens = 7, keepMessages = 3, estimator = messageCount)) }
        }
        assertFailsWith<LimitExceededException> { agent.invoke("u4", conversationId = "t1") }
        assertEquals(1, summarizer.requests.size)
        assertTrue(model.requests.isEmpty())
    }

    @Test
    fun `the agent's modelCallTimeout bounds each summary attempt`() = runTest {
        val summarizer = FakeModel {
            delay(1.hours)
            ModelResponse(Message.Assistant("late"), Usage(1, 1))
        }
        val model = FakeModel.scripted("unreachable")
        val store = storeWithHistory()
        val agent = createAgent {
            this.model = model
            checkpointer = store
            timeout = null
            maxRetries = 0
            modelCallTimeout = 1.seconds
            middleware { use(summarizationMiddleware(summarizer, triggerTokens = 7, keepMessages = 3, estimator = messageCount)) }
        }
        val error = assertFailsWith<KaitTimeoutException> { agent.invoke("u4", conversationId = "t1") }
        assertTrue(error.perModelCall)
        assertEquals(1.seconds, error.timeout)
        assertTrue(model.requests.isEmpty())
    }

    @Test
    fun `the agent's retries govern a summary call`() = runTest {
        val summarizer = FakeModel.ofSteps(FakeStep.error(ProviderException(503, "unavailable")), FakeStep.reply("S1"))
        val model = FakeModel.scripted("unreachable")
        val store = storeWithHistory()
        val agent = createAgent {
            this.model = model
            checkpointer = store
            maxRetries = 0
            middleware { use(summarizationMiddleware(summarizer, triggerTokens = 7, keepMessages = 3, estimator = messageCount)) }
        }
        val error = assertFailsWith<ProviderException> { agent.invoke("u4", conversationId = "t1") }
        assertEquals(503, error.statusCode)
        assertEquals(1, summarizer.requests.size)
        assertTrue(model.requests.isEmpty())
    }

    @Test
    fun `an output guardrail asking a judge counts once and does not re-enter the model-call middleware`() = runTest {
        val judge = judgeModel()
        var wrapped = 0
        val agent = createAgent {
            model = FakeModel.scripted("Hi.")
            middleware {
                wrapModelCall { request, next ->
                    wrapped++
                    next(request)
                }
                use(outputGuardrailMiddleware("judge") { text -> judge(judge, text) })
            }
        }
        val result = agent.invoke("hello")
        assertEquals(1, judge.requests.size)
        assertEquals(1, wrapped)
        assertEquals(Usage(410, 105), result.usage)
        assertEquals(2, result.providerAttempts)
    }

    @Test
    fun `a tool asking a model through the run counts in the run usage`() = runTest {
        val helper = judgeModel()
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.ToolCallStep(name = "lookup", arguments = buildJsonObject { put("city", "A") }, id = "c1"),
                FakeStep.reply("done"),
            )
            tools {
                readTool<CityInput>("lookup", "Lookup") {
                    currentCoroutineContext()[KaitRun]!!.callModel(judgeRequest(helper, "A"))
                    "sunny"
                }
            }
        }
        val result = agent.invoke("weather?")
        assertEquals(1, helper.requests.size)
        assertEquals(Usage(420, 110), result.usage)
        assertEquals(3, result.providerAttempts)
    }

    @Test
    fun `a model asked through the run inside runScope and its children counts in the scope usage`() = runTest {
        val helper = FakeModel.ofSteps(
            FakeStep.Reply("SAFE", usage = Usage(400, 100)),
            FakeStep.Reply("SAFE", usage = Usage(400, 100)),
        )
        val agent = createAgent { model = FakeModel.scripted("unused") }
        val usage = agent.runScope {
            currentCoroutineContext()[KaitRun]!!.callModel(judgeRequest(helper, "a"))
            childScope { currentCoroutineContext()[KaitRun]!!.callModel(judgeRequest(helper, "b")) }
            usage
        }
        assertEquals(2, helper.requests.size)
        assertEquals(Usage(800, 200), usage)
    }

    @Test
    fun `a model called directly instead of through the run is not metered`() = runTest {
        val judge = judgeModel()
        val agent = createAgent {
            model = FakeModel.scripted("Hi.")
            middleware {
                use(inputGuardrailMiddleware("judge") { text -> verdict(judge.complete(judgeRequest(judge, text))) })
            }
        }
        val result = agent.invoke("hello")
        assertEquals(1, judge.requests.size)
        assertEquals(Usage(10, 5), result.usage)
        assertEquals(1, result.providerAttempts)
    }

    @Test
    fun `asking a model through a run that has ended fails with KAIT-E125 and does not call the model`() = runTest {
        val judge = judgeModel()
        var captured: KaitRun? = null
        val agent = createAgent {
            model = FakeModel.scripted("Hi.")
            middleware {
                beforeAgent { state ->
                    captured = currentCoroutineContext()[KaitRun]
                    state
                }
            }
        }
        agent.invoke("hello")
        val error = assertFailsWith<KaitConfigurationException> { captured!!.callModel(judgeRequest(judge, "late")) }
        assertEquals("KAIT-E125", error.code)
        assertTrue(error.message!!.startsWith("KAIT-E125: "))
        assertTrue(judge.requests.isEmpty())
    }
}
