@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.Agent
import dev.ryvn.kait.AgentCalls
import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.AgentEventStamper
import dev.ryvn.kait.AgentResult
import dev.ryvn.kait.AgentRuntime
import dev.ryvn.kait.AgentSpec
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.KaitRunScope
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelPort
import dev.ryvn.kait.ModelPortRequest
import dev.ryvn.kait.StructuredOutput
import dev.ryvn.kait.StructuredResult
import dev.ryvn.kait.ToolPort
import dev.ryvn.kait.Usage
import dev.ryvn.kait.asUnmanagedPort
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonObject
import java.util.UUID

/** What one run of [answerWithTools] produced. */
class CapabilityResult(
    val text: String,
    val messages: List<Message>,
    val usage: Usage,
    val finishReason: FinishReason,
)

/**
 * A capability written as plain Kotlin over ports: ask the model, run each
 * tool call it requests through [tools], and ask again until it answers.
 */
suspend fun answerWithTools(
    model: ModelPort,
    tools: ToolPort,
    messages: List<Message>,
    maxSteps: Int,
): CapabilityResult {
    val conversation = messages.toMutableList()
    var usage = Usage()
    repeat(maxSteps) { step ->
        val response = model.complete(ModelPortRequest(conversation.toList()).withTools(tools.tools))
        usage += response.usage ?: Usage()
        conversation += response.message
        if (response.message.toolCalls.isEmpty()) {
            return CapabilityResult(response.message.text, conversation, usage, response.finishReason)
        }
        for ((index, call) in response.message.toolCalls.withIndex()) {
            val result = tools.call(call, step, index)
            conversation += Message.ToolOutput(call.id, result.text, result.isError, toolName = call.name)
        }
    }
    error("No answer after $maxSteps model calls.")
}

/** A second runtime built on kait-api alone; it runs [answerWithTools] and nothing else. */
object ToyRuntime : AgentRuntime {
    override val name: String = "toy"

    override fun <C> agent(spec: AgentSpec<C>): Agent<C> {
        val unsupported = listOfNotNull(
            "middleware".takeIf { spec.middleware.isNotEmpty() },
            "restrictTools".takeIf { spec.restrictions.isNotEmpty() },
            "checkpointer".takeIf { spec.checkpointer != null },
            "computed systemPrompt".takeIf { spec.dynamicSystemPrompt != null },
        )
        if (unsupported.isNotEmpty()) {
            throw KaitConfigurationException("TOY-1", "The toy runtime cannot honour ${unsupported.joinToString()}.")
        }
        return ToyAgent(spec)
    }
}

private class ToyAgent<C>(private val spec: AgentSpec<C>) : Agent<C>(), AgentCalls<C> {
    override val calls: AgentCalls<C> get() = this

    override fun manifest(): JsonObject = spec.manifest()

    override suspend fun invoke(message: String, context: C, conversationId: String?): AgentResult {
        noHistory(conversationId)
        val runId = UUID.randomUUID().toString()
        val result = run(message, context, runId)
        return AgentResult(
            text = result.text,
            messages = result.messages,
            usage = result.usage,
            finishReason = result.finishReason,
        ).withRunId(runId)
    }

    override fun stream(message: String, context: C, conversationId: String?): Flow<AgentEvent> = flow {
        noHistory(conversationId)
        val runId = UUID.randomUUID().toString()
        val stamper = AgentEventStamper(runId)
        val result = run(message, context, runId)
        emit(stamper.stamp(AgentEvent.Completed(result.text, result.usage, result.finishReason)))
    }

    override suspend fun <T> invokeStructuredOutput(
        message: String,
        context: C,
        output: StructuredOutput<T>,
        conversationId: String?,
    ): StructuredResult<T> = unsupported("structured output")

    override suspend fun <T> runScope(
        context: C,
        events: (suspend (AgentEvent) -> Unit)?,
        block: suspend KaitRunScope<C>.() -> T,
    ): T = unsupported("runScope")

    override suspend fun <T> runScope(
        executionStore: ExecutionStore,
        runId: String,
        context: C,
        events: (suspend (AgentEvent) -> Unit)?,
        block: suspend KaitRunScope<C>.() -> T,
    ): T = unsupported("durable runScope")

    private suspend fun run(message: String, context: C, runId: String): CapabilityResult = answerWithTools(
        model = spec.model.asUnmanagedPort(spec.temperature),
        tools = spec.tools.asUnmanagedPort(context, runId),
        messages = listOfNotNull(spec.systemPrompt?.let { Message.System(it) }, Message.User(message)),
        maxSteps = spec.maxSteps,
    )

    private fun noHistory(conversationId: String?) {
        if (conversationId != null) unsupported("conversation history")
    }

    private fun unsupported(feature: String): Nothing =
        throw KaitConfigurationException("TOY-1", "The toy runtime cannot honour $feature.")
}
