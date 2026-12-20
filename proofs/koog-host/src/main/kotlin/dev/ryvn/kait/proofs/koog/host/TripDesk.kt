@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.proofs.koog.host

import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.agent.GraphAIAgent
import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.core.agent.context.AIAgentContext
import ai.koog.agents.core.agent.entity.AIAgentGraphStrategy
import ai.koog.agents.core.agent.tools.AgentContextAwareTool
import ai.koog.agents.core.dsl.builder.node
import ai.koog.agents.core.dsl.builder.strategy
import ai.koog.agents.core.dsl.extension.nodeExecuteTools
import ai.koog.agents.core.dsl.extension.nodeLLMRequest
import ai.koog.agents.core.dsl.extension.nodeLLMSendToolResults
import ai.koog.agents.core.dsl.extension.onTextMessage
import ai.koog.agents.core.dsl.extension.onToolCalls
import ai.koog.agents.core.tools.SimpleTool
import ai.koog.agents.core.tools.ToolBase
import ai.koog.agents.core.tools.ToolCallMetadata
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLModel
import ai.koog.serialization.JSONSerializer
import ai.koog.serialization.typeToken
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Tool
import dev.ryvn.kait.proofs.capability.TripPlan
import dev.ryvn.kait.proofs.capability.Traveler
import dev.ryvn.kait.proofs.capability.planTrip
import dev.ryvn.kait.proofs.koog.kaitIdempotencyKey
import kotlinx.serialization.Serializable
import java.util.UUID

/** Prompt id of the Koog agent's own LLM calls. */
public const val DESK_PROMPT_ID: String = "trip-desk"

/** Arguments of the Koog-native `weather` tool. */
@Serializable
public class CityArgs(
    /** City name. */
    @property:LLMDescription("City name") public val city: String,
)

/** Arguments of the Koog-native `hold_seat` tool. */
@Serializable
public class HoldArgs(
    /** Flight number. */
    @property:LLMDescription("Flight number") public val flight: String,
    /** Seats to hold. */
    @property:LLMDescription("Seats to hold") public val seats: Int,
)

/** Arguments of the `plan_trip` tool. */
@Serializable
public class PlanArgs(
    /** What the traveler wants. */
    @property:LLMDescription("What the traveler wants") public val request: String,
)

/** Koog-native read tool: the weather in a city, from [lookup]. */
public class WeatherTool(private val lookup: suspend (String) -> String) :
    SimpleTool<CityArgs>(typeToken<CityArgs>(), "weather", "Current weather for a city") {
    override suspend fun execute(args: CityArgs): String = lookup(args.city)
}

/** Koog-native write tool: holds seats with [hold], which receives the idempotency key Kait put in the call metadata. */
public class HoldSeatTool(private val hold: suspend (HoldArgs, String?) -> String) :
    ToolBase<HoldArgs, String>(typeToken<HoldArgs>(), typeToken<String>(), "hold_seat", "Hold seats on a flight") {
    override suspend fun execute(args: HoldArgs, metadata: ToolCallMetadata): String = hold(args, metadata.kaitIdempotencyKey)

    override fun encodeResultToString(result: String, serializer: JSONSerializer): String = result
}

/** Koog-native tools the capability calls through the bridge's tool port; they are not in the Koog agent's registry. */
public class TripDeskTools(
    /** Read tool. */
    public val weather: WeatherTool,
    /** Write tool, gated by Kait. */
    public val holdSeat: HoldSeatTool,
)

/**
 * The Koog app: a Koog graph agent whose `kait-plan` node and `plan_trip` tool run the Kait capability `planTrip`,
 * and whose LLM loop calls the capability's Kait tools, [kaitTools], as Koog tools checked for [traveler].
 */
public class TripDesk(
    private val traveler: Traveler,
    private val koogTools: TripDeskTools,
    kaitTools: List<Tool>,
) {
    private val registry: ToolRegistry = ToolRegistry.builder()
        .tools(kaitTools.map { KaitKoogTool(it) { traveler } })
        .tool(PlanTripTool())
        .build()

    /** A Koog agent on [executor] and [model]; Koog stops it after [maxIterations] node runs. */
    public fun agent(
        executor: PromptExecutor,
        model: LLModel,
        maxIterations: Int = 50,
        installFeatures: GraphAIAgent.FeatureContext.() -> Unit = {},
    ): GraphAIAgent<String, String> = AIAgent(
        promptExecutor = executor,
        agentConfig = AIAgentConfig(prompt(DESK_PROMPT_ID) { system(DESK_INSTRUCTIONS) }, model, maxIterations),
        strategy = strategy(),
        toolRegistry = registry,
        installFeatures = installFeatures,
    )

    private fun strategy(): AIAgentGraphStrategy<String, String> = strategy("trip-desk") {
        val plan by node<String, TripPlan>("kait-plan") { request -> plan(request, "node") }
        val callLLM by nodeLLMRequest()
        val executeTools by nodeExecuteTools()
        val sendResults by nodeLLMSendToolResults()
        edge(nodeStart forwardTo plan)
        edge(plan forwardTo callLLM transformed { "Travel desk plan: ${it.answer}" })
        edge(callLLM forwardTo executeTools onToolCalls { true })
        edge(callLLM forwardTo nodeFinish onTextMessage { true })
        edge(executeTools forwardTo sendResults)
        edge(sendResults forwardTo executeTools onToolCalls { true })
        edge(sendResults forwardTo nodeFinish onTextMessage { true })
    }

    private suspend fun AIAgentContext.plan(request: String, caller: String): TripPlan = koogFailures {
        planTrip(capabilityModel(this), capabilityTools(traveler, koogTools, "$runId/$caller"), request)
    }

    private inner class PlanTripTool : AgentContextAwareTool<PlanArgs, String>(
        typeToken<PlanArgs>(),
        typeToken<String>(),
        "plan_trip",
        "Ask the travel desk to plan a trip",
    ) {
        override suspend fun execute(args: PlanArgs, context: AIAgentContext): String =
            context.plan(args.request, "plan_trip/${UUID.randomUUID()}").answer

        override fun encodeResultToString(result: String, serializer: JSONSerializer): String = result
    }
}

private const val DESK_INSTRUCTIONS = "You run a travel desk. Book what the plan asks for with book_flight, then confirm."
