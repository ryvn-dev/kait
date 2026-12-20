package dev.ryvn.kait.proofs.koog.host

import ai.koog.agents.core.agent.GraphAIAgent
import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.features.eventHandler.feature.EventHandler
import ai.koog.prompt.Prompt
import ai.koog.prompt.dsl.ModerationResult
import ai.koog.prompt.executor.clients.LLMClient
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.prompt.streaming.StreamFrame
import dev.ryvn.kait.Tool
import dev.ryvn.kait.proofs.capability.TripPlan
import dev.ryvn.kait.proofs.capability.Traveler
import dev.ryvn.kait.proofs.capability.tripTools
import kotlinx.coroutines.flow.Flow
import kotlin.time.Instant

val testModel: LLModel = LLModel(LLMProvider.OpenAI, "scripted-model")

val traveler: Traveler = Traveler("ada", maxSeats = 2)

typealias Step = suspend (Prompt) -> Message.Assistant

/** Offline Koog executor: answers each prompt id with its next scripted step and records every prompt. */
class ScriptedExecutor : PromptExecutor() {
    private val scripts = mutableMapOf<String, ArrayDeque<Step>>()
    val prompts: MutableList<Prompt> = mutableListOf()

    fun on(promptId: String, vararg steps: Step): ScriptedExecutor = apply {
        scripts.getOrPut(promptId) { ArrayDeque() }.addAll(steps)
    }

    fun promptsFor(promptId: String): List<Prompt> = prompts.filter { it.id == promptId }

    override suspend fun execute(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): Message.Assistant {
        prompts += prompt
        val step = scripts[prompt.id]?.removeFirstOrNull()
            ?: error("No scripted reply left for prompt '${prompt.id}' (call ${prompts.size}).")
        return step(prompt)
    }

    override fun executeStreaming(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): Flow<StreamFrame> =
        error("The trip desk never streams.")

    override suspend fun moderate(prompt: Prompt, model: LLModel): ModerationResult = error("The trip desk never moderates.")

    override fun close() = Unit
}

/** Offline Koog LLM client, for Koog's own client wrappers: answers each call with the next step. */
class ScriptedClient(vararg steps: Step) : LLMClient() {
    private val remaining = ArrayDeque(steps.toList())
    val prompts: MutableList<Prompt> = mutableListOf()

    override suspend fun execute(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): Message.Assistant {
        prompts += prompt
        val step = remaining.removeFirstOrNull() ?: error("ScriptedClient has no step left for call ${prompts.size}.")
        return step(prompt)
    }

    override suspend fun moderate(prompt: Prompt, model: LLModel): ModerationResult = error("The trip desk never moderates.")

    override fun llmProvider(): LLMProvider = LLMProvider.OpenAI

    override fun close() = Unit
}

private val at = Instant.fromEpochSeconds(1_766_000_000)

private fun meta(inputTokens: Int?, outputTokens: Int?) =
    ResponseMetaInfo(at, inputTokens?.let { it + (outputTokens ?: 0) }, inputTokens, outputTokens)

fun answer(text: String, inputTokens: Int? = null, outputTokens: Int? = null, finishReason: String = "stop"): Step = {
    Message.Assistant(listOf(MessagePart.Text(text)), meta(inputTokens, outputTokens), finishReason)
}

fun calls(vararg calls: MessagePart.Tool.Call, inputTokens: Int? = null, outputTokens: Int? = null): Step = {
    Message.Assistant(calls.toList(), meta(inputTokens, outputTokens), "tool_calls")
}

fun call(id: String, tool: String, args: String): MessagePart.Tool.Call = MessagePart.Tool.Call(id, tool, args)

fun fails(error: Exception): Step = { throw error }

/** Koog's own LLM step that answers with the plan the capability handed it. */
fun echoPlan(): Step = { prompt -> answer("Desk: " + prompt.messages.last { it is Message.User }.textContent())(prompt) }

/** Koog's own LLM step that answers with the last tool result it was sent. */
fun echoToolResult(): Step = { prompt -> answer("Desk: " + prompt.toolResults().last().text())(prompt) }

fun Prompt.toolResults(): List<MessagePart.Tool.Result> =
    messages.flatMap { it.parts }.filterIsInstance<MessagePart.Tool.Result>()

fun MessagePart.Tool.Result.text(): String = parts.filterIsInstance<MessagePart.Text>().joinToString("\n") { it.text }

class Booking(val flight: String, val seats: Int, val key: String)

/** The trip desk with recording tools on both sides. */
class Fixture(
    weather: suspend (String) -> String = { "sunny in $it" },
    hold: suspend (HoldArgs, String?) -> String = { args, _ -> "held ${args.seats} on ${args.flight}" },
    extraKaitTools: List<Tool> = emptyList(),
) {
    val bookings: MutableList<Booking> = mutableListOf()
    val holds: MutableList<Pair<HoldArgs, String?>> = mutableListOf()
    val weatherCalls: MutableList<String> = mutableListOf()

    val desk: TripDesk = TripDesk(
        traveler,
        TripDeskTools(
            WeatherTool { city -> weatherCalls += city; weather(city) },
            HoldSeatTool { args, key -> holds += args to key; hold(args, key) },
        ),
        tripTools { flight, seats, key -> bookings += Booking(flight, seats, key); "booked $seats on $flight" } + extraKaitTools,
    )
}

/** What the Koog app's EventHandler saw. */
class KoogEvents {
    val llmCalls: MutableList<String> = mutableListOf()
    val toolStarts: MutableList<String> = mutableListOf()
    val toolFailures: MutableList<Pair<String, Throwable?>> = mutableListOf()
    val plans: MutableList<TripPlan> = mutableListOf()

    val install: GraphAIAgent.FeatureContext.() -> Unit = {
        install(EventHandler) {
            onLLMCallStarting { llmCalls += it.prompt.id }
            onToolCallStarting { toolStarts += it.toolName }
            onToolCallFailed { toolFailures += it.toolName to it.error }
            onNodeExecutionCompleted { event -> (event.output as? TripPlan)?.let { plans += it } }
        }
    }
}
