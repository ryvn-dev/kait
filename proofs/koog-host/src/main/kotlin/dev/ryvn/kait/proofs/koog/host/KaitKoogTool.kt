@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.proofs.koog.host

import ai.koog.agents.core.agent.context.AIAgentContext
import ai.koog.agents.core.agent.tools.agentContext
import ai.koog.agents.core.tools.ToolBase
import ai.koog.agents.core.tools.ToolCallMetadata
import ai.koog.serialization.JSONObject
import ai.koog.serialization.JSONSerializer
import ai.koog.serialization.kotlinx.toKotlinxJsonObject
import ai.koog.serialization.typeToken
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.Tool
import dev.ryvn.kait.ToolAdmission
import dev.ryvn.kait.ToolDeniedException
import dev.ryvn.kait.UnknownToolOutcomeException
import dev.ryvn.kait.proofs.koog.KoogSchemas
import kotlinx.coroutines.CancellationException
import java.util.UUID

/**
 * A Kait [tool] offered to a Koog agent as a Koog tool. Each call passes [Tool.admit] with the context [contextOf]
 * returns for the running agent; a denial throws its ToolDeniedException and a crashed write throws
 * [UnknownToolOutcomeException], both of which Koog reports as a failed tool call with that exception.
 */
public class KaitKoogTool<C>(
    private val tool: Tool,
    private val contextOf: (AIAgentContext) -> C,
) : ToolBase<JSONObject, String>(typeToken<JSONObject>(), typeToken<String>(), KoogSchemas.toDescriptor(tool.spec)) {
    override suspend fun execute(args: JSONObject, metadata: ToolCallMetadata): String {
        val agent = metadata.agentContext ?: throw IllegalStateException(
            "Kait tool '${tool.name}' ran outside a Koog agent run; register it in the agent's ToolRegistry.",
        )
        val admitted = when (val admission = tool.admit(args.toKotlinxJsonObject(), contextOf(agent))) {
            is ToolAdmission.Denied -> throw admission.error
            is ToolAdmission.NeedsApproval ->
                throw ToolDeniedException(tool.name, "it needs a person's approval, which a Koog agent cannot ask for")
            is ToolAdmission.Admitted -> admission
        }
        val key = admitted.declaredIdempotencyKey ?: "${agent.runId}:${tool.name}:${UUID.randomUUID()}"
        return try {
            admitted.execute(key)
        } catch (e: CancellationException) {
            throw e
        } catch (e: KaitException) {
            throw e
        } catch (e: Exception) {
            if (tool.writes) throw UnknownToolOutcomeException(tool.name, key, cause = e) else throw e
        }
    }

    override fun decodeArgs(rawArgs: JSONObject, serializer: JSONSerializer): JSONObject = rawArgs

    override fun encodeResultToString(result: String, serializer: JSONSerializer): String = result
}
