@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.proofs.koog.host

import ai.koog.agents.core.agent.context.AIAgentContext
import ai.koog.agents.core.agent.context.DetachedPromptExecutorAPI
import dev.ryvn.kait.ExecutionGuarantees
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.ModelPort
import dev.ryvn.kait.ModelPortRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.RateLimitException
import dev.ryvn.kait.RunBudget
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolPort
import dev.ryvn.kait.proofs.capability.Traveler
import dev.ryvn.kait.proofs.koog.KoogModelPort
import dev.ryvn.kait.proofs.koog.koogToolPort

/** Prompt id of every model call the capability makes, so Koog features and scripted executors can tell them apart. */
public const val CAPABILITY_PROMPT_ID: String = "kait-capability"

/** Honours enclosing withBudget scopes around each call through [delegate], as a Kait runtime would. */
internal class BudgetedModelPort(private val delegate: ModelPort) : ModelPort {
    override val guarantees: ExecutionGuarantees get() = delegate.guarantees

    override suspend fun complete(request: ModelPortRequest): ModelResponse {
        RunBudget.check()
        return delegate.complete(request).also { response -> response.usage?.let { RunBudget.charge(it) } }
    }
}

/** The capability's model port inside a Koog run: the agent's own executor and model, so Koog features see each call. */
@OptIn(DetachedPromptExecutorAPI::class)
internal fun capabilityModel(agent: AIAgentContext): ModelPort =
    BudgetedModelPort(KoogModelPort(agent.llm.promptExecutor, agent.llm.model, agent.llm.prompt.params, CAPABILITY_PROMPT_ID))

/** The capability's tool port: the app's Koog-native tools behind Kait's allow check and idempotency key. */
internal fun capabilityTools(traveler: Traveler, tools: TripDeskTools, runId: String): ToolPort =
    koogToolPort(traveler, runId) {
        read(tools.weather)
        write(
            tools.holdSeat,
            allow = { args, who ->
                if (args.seats <= who.maxSeats) {
                    ToolDecision.Allow
                } else {
                    ToolDecision.Deny("${who.name} may hold at most ${who.maxSeats} seats, not ${args.seats}")
                }
            },
            idempotencyKey = { args, who -> "hold:${who.name}:${args.flight}" },
        )
    }

/** Rethrows the Koog exception a Kait provider error wraps, so the Koog caller sees Koog's own exception type. */
internal suspend fun <T> koogFailures(block: suspend () -> T): T =
    try {
        block()
    } catch (e: KaitException) {
        val koog = e.cause?.takeIf { (e is ProviderException || e is RateLimitException) && it !is KaitException }
        throw koog ?: e
    }
