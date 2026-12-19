@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.proofs.koog

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.prompt.Prompt
import ai.koog.prompt.executor.model.PromptExecutorAPI
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.params.LLMParams
import dev.ryvn.kait.ExecutionGuarantees
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelPort
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.ToolSpec
import kotlinx.coroutines.CancellationException

/**
 * Kait [ModelPort] over a Koog [PromptExecutorAPI]: each [complete] is one Koog `execute` call
 * offering [tools], with Koog failures rethrown as Kait provider errors.
 */
public class KoogModelPort(
    private val executor: PromptExecutorAPI,
    private val model: LLModel,
    tools: List<ToolSpec> = emptyList(),
    private val params: LLMParams = LLMParams(),
    private val promptId: String = "kait",
) : ModelPort {
    /** Nothing beyond cancellation: no run meters, gates or bounds this call. */
    override val guarantees: ExecutionGuarantees = ExecutionGuarantees(
        metered = false,
        gated = false,
        deadline = false,
        cancellation = true,
    )

    private val descriptors: List<ToolDescriptor> = tools.map(KoogSchemas::toDescriptor)

    override suspend fun complete(messages: List<Message>): ModelResponse {
        val prompt = Prompt(KoogMessages.toKoog(messages), promptId, params)
        val reply = try {
            executor.execute(prompt, model, descriptors)
        } catch (e: CancellationException) {
            throw e
        } catch (e: KaitException) {
            throw e
        } catch (e: Exception) {
            throw KoogMessages.providerFailure(e)
        }
        return KoogMessages.fromKoog(reply)
    }
}
