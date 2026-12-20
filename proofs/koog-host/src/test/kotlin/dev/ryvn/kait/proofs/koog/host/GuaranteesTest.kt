@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.proofs.koog.host

import ai.koog.agents.core.agent.exception.AIAgentMaxNumberOfIterationsReachedException
import ai.koog.prompt.executor.clients.LLMClientException
import ai.koog.prompt.executor.clients.retry.RetryConfig
import ai.koog.prompt.executor.clients.retry.RetryingLLMClient
import ai.koog.prompt.executor.llms.MultiLLMPromptExecutor
import ai.koog.prompt.llm.LLMProvider
import dev.ryvn.kait.BudgetExceededException
import dev.ryvn.kait.ExecutionGuarantees
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolRetryPolicy
import dev.ryvn.kait.ToolsBuilder
import dev.ryvn.kait.proofs.capability.Traveler
import dev.ryvn.kait.proofs.koog.KoogModelPort
import dev.ryvn.kait.withBudget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@Serializable
class FlakyInput(val city: String)

class GuaranteesTest {
    private val weatherCall = calls(call("c1", "weather", """{"city":"Paris"}"""), inputTokens = 8, outputTokens = 5)

    @Test
    fun withBudgetStopsTheCapabilityThroughTheKoogRun() = runTest {
        val executor = ScriptedExecutor().on(CAPABILITY_PROMPT_ID, weatherCall, answer("never sent"))

        val error = assertFailsWith<BudgetExceededException> {
            withBudget(maxTokens = 10) { Fixture().desk.agent(executor, testModel).run("Paris") }
        }

        assertEquals(13, error.usage.totalTokens)
        assertEquals(1, executor.promptsFor(CAPABILITY_PROMPT_ID).size)
    }

    @Test
    fun withBudgetDoesNotChargeKoogsOwnModelCalls() = runTest {
        val executor = ScriptedExecutor()
            .on(CAPABILITY_PROMPT_ID, answer("Fly KL123", 5, 5), answer("Take the train", 5, 5))
            .on(
                DESK_PROMPT_ID,
                calls(call("d1", "plan_trip", """{"request":"Paris without flying"}"""), inputTokens = 1_000, outputTokens = 1_000),
                echoToolResult(),
            )

        val output = withBudget(maxTokens = 50) { Fixture().desk.agent(executor, testModel).run("Paris") }

        assertEquals("Desk: Take the train", output)
        assertEquals(2, executor.promptsFor(CAPABILITY_PROMPT_ID).size)
    }

    @Test
    fun maxAgentIterationsIsKoogsOnlyRunLimitAndCountsNodesNotTokens() = runTest {
        val loop = calls(call("d1", "book_flight", """{"flight":"KL123","seats":9}"""))
        val executor = ScriptedExecutor()
            .on(CAPABILITY_PROMPT_ID, answer("Fly KL123"))
            .on(DESK_PROMPT_ID, *Array(10) { loop })

        assertFailsWith<AIAgentMaxNumberOfIterationsReachedException> {
            Fixture().desk.agent(executor, testModel, maxIterations = 5).run("Paris")
        }
        assertTrue(executor.promptsFor(DESK_PROMPT_ID).size < 10)
    }

    @Test
    fun koogsRetryingClientRetriesTheCapabilitysModelCall() = runTest {
        val client = ScriptedClient(
            fails(LLMClientException("scripted", "503 service unavailable")),
            answer("Fly KL123"),
            echoPlan(),
        )

        val output = Fixture().desk.agent(retrying(client), testModel).run("Paris")

        assertEquals("Desk: Travel desk plan: Fly KL123", output)
        assertEquals(listOf(CAPABILITY_PROMPT_ID, CAPABILITY_PROMPT_ID, DESK_PROMPT_ID), client.prompts.map { it.id })
    }

    @Test
    fun koogsRetryingClientStopsAtItsAttemptCapWithKoogsException() = runTest {
        val unavailable = fails(LLMClientException("scripted", "503 service unavailable"))
        val client = ScriptedClient(unavailable, unavailable, unavailable, answer("never sent"))

        assertFailsWith<LLMClientException> { Fixture().desk.agent(retrying(client), testModel).run("Paris") }

        assertEquals(3, client.prompts.size)
    }

    @Test
    fun koogHasNoRunTimeoutSoACallerWithTimeoutCancelsTheCapability() = runTest {
        var cancelled: Throwable? = null
        val executor = ScriptedExecutor().on(CAPABILITY_PROMPT_ID, {
            try {
                awaitCancellation()
            } catch (e: CancellationException) {
                cancelled = e
                throw e
            }
        })

        assertFailsWith<TimeoutCancellationException> {
            withTimeout(30.seconds) { Fixture().desk.agent(executor, testModel).run("Paris") }
        }

        assertNotNull(cancelled)
    }

    @Test
    fun aRefusalCannotReachTheCapabilityBecauseKoogRepliesCarryNone() = runTest {
        val executor = ScriptedExecutor()
            .on(CAPABILITY_PROMPT_ID, answer("I can't help with that request.", finishReason = "content_filter"))
            .on(DESK_PROMPT_ID, echoPlan())

        val output = Fixture().desk.agent(executor, testModel).run("Paris")

        assertEquals("Desk: Travel desk plan: I can't help with that request.", output)
    }

    @Test
    fun theCapabilityPortsDeclareOnlyWhatTheHostEnforces() {
        val executor = ScriptedExecutor()
        val model = BudgetedModelPort(KoogModelPort(executor, testModel))
        val tools = capabilityTools(traveler, TripDeskTools(WeatherTool { it }, HoldSeatTool { _, _ -> "" }), "run")

        assertEquals(ExecutionGuarantees.Unmanaged, model.guarantees)
        assertEquals(
            ExecutionGuarantees(
                metered = false, admission = true, restrictions = false, middleware = false,
                deadlineBound = false, cancellable = true,
            ),
            tools.guarantees,
        )
    }

    @Test
    fun theToolPortRepeatsAnOperationIdForADifferentCallWithoutNoticing() = runTest {
        val tools = capabilityTools(traveler, TripDeskTools(WeatherTool { "sunny in $it" }, HoldSeatTool { _, _ -> "held" }), "run-1")
        val paris = ToolCall("a", "weather", buildJsonObject { put("city", JsonPrimitive("Paris")) })
        val oslo = ToolCall("b", "weather", buildJsonObject { put("city", JsonPrimitive("Oslo")) })

        tools.call(paris, step = 0, index = 0)
        val reused = tools.call(oslo, step = 0, index = 0)

        assertFalse(reused.isError)
        assertEquals("sunny in Oslo", reused.text)
    }

    @Test
    fun aKaitToolRetryPolicyIsNotHonouredWhenKoogRunsTheTool() = runTest {
        var attempts = 0
        val flaky = ToolsBuilder<Traveler>().apply {
            readTool<FlakyInput>("forecast", "Five-day forecast", retry = ToolRetryPolicy.Transient(maxAttempts = 3)) { _ ->
                attempts++
                throw IOException("forecast service reset")
            }
        }.build()
        val events = KoogEvents()
        val executor = ScriptedExecutor()
            .on(CAPABILITY_PROMPT_ID, answer("Check the forecast"))
            .on(DESK_PROMPT_ID, calls(call("d1", "forecast", """{"city":"Paris"}""")), echoToolResult())

        Fixture(extraKaitTools = flaky).desk.agent(executor, testModel, installFeatures = events.install).run("Paris")

        assertEquals(1, attempts)
        assertIs<IOException>(events.toolFailures.single().second)
        assertContains(executor.promptsFor(DESK_PROMPT_ID)[1].toolResults().single().text(), "forecast service reset")
    }

    @Test
    fun theDefaultKaitRuntimeIsNotOnTheKoogAppsClasspath() {
        listOf("KaitRuntime", "KaitRuntimeKt", "LoopAgent", "InMemoryCheckpointer").map { "dev.ryvn.kait.core.$it" }
            .forEach { name -> assertFailsWith<ClassNotFoundException>(name) { Class.forName(name) } }
        Class.forName("dev.ryvn.kait.Tool")
        Class.forName("ai.koog.agents.core.agent.GraphAIAgent")
    }

    private fun retrying(client: ScriptedClient) = MultiLLMPromptExecutor(
        LLMProvider.OpenAI to RetryingLLMClient(
            client,
            RetryConfig(maxAttempts = 3, initialDelay = 1.milliseconds, maxDelay = 1.milliseconds),
        ),
    )
}
