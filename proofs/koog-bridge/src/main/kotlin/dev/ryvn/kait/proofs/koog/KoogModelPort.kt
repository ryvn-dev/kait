@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.proofs.koog

import ai.koog.prompt.Prompt
import ai.koog.prompt.executor.model.PromptExecutorAPI
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.params.LLMParams
import dev.ryvn.kait.ExecutionGuarantees
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.ModelPort
import dev.ryvn.kait.ModelPortRequest
import dev.ryvn.kait.ModelResponse
import kotlinx.coroutines.CancellationException

/**
 * Kait [ModelPort] over a Koog [PromptExecutorAPI]: each [complete] is one Koog `execute` call
 * offering the request's tools with [params] and the request's temperature, with Koog failures
 * rethrown as Kait provider errors.
 */
public class KoogModelPort(
    private val executor: PromptExecutorAPI,
    private val model: LLModel,
    private val params: LLMParams = LLMParams(),
    private val promptId: String = "kait",
) : ModelPort {
    /** Nothing beyond cancellation: no run meters, checks or bounds this call. */
    override val guarantees: ExecutionGuarantees = ExecutionGuarantees.Unmanaged

    override suspend fun complete(request: ModelPortRequest): ModelResponse {
        val descriptors = request.tools.map(KoogSchemas::toDescriptor)
        val callParams = request.temperature?.let { params.copy(temperature = it) } ?: params
        val prompt = Prompt(KoogMessages.toKoog(request.messages), promptId, callParams)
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
