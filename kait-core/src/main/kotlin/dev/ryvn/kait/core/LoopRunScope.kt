@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ApprovalCall
import dev.ryvn.kait.ApprovalRecord
import dev.ryvn.kait.ExecutionGuarantees
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.KaitRun
import dev.ryvn.kait.KaitRunScope
import dev.ryvn.kait.ModelChunk
import dev.ryvn.kait.ModelPort
import dev.ryvn.kait.ModelPortRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolPort
import dev.ryvn.kait.ToolResult
import dev.ryvn.kait.ToolRetryPolicy
import dev.ryvn.kait.ToolSpec
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.Usage
import dev.ryvn.kait.canonicalArgumentsHash
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration

/** Runs a scope's block between the agent's beforeAgent and afterAgent hooks; a child scope runs its own. */
@OptIn(ExperimentalKaitApi::class)
internal interface ScopeHooks {
    suspend fun <T> run(block: suspend () -> T): T
}

internal class LoopRunScope<C>(
    override val runId: String,
    override val model: ModelPort,
    override val tools: ToolPort,
    private val usageOf: () -> Usage,
    private val modelCalls: RunModelCalls,
    private val durable: DurableRunState?,
    private val approvalCalls: ApprovalCalls,
    private val hooks: ScopeHooks,
    private val turnSteps: TurnSteps<C>,
) : KaitRunScope<C>() {
    override val usage: Usage get() = usageOf()

    @ExperimentalKaitApi
    override suspend fun <T> childScope(block: suspend KaitRunScope<C>.() -> T): T {
        val child = LoopRunScope<C>(
            java.util.UUID.randomUUID().toString(), model, tools, usageOf, modelCalls, durable, approvalCalls, hooks, turnSteps,
        )
        val parent = currentCoroutineContext()[KaitRun] as? LoopRun
        return withContext(
            LoopRun(
                child.runId, modelCalls, parent?.providerAttempts ?: AtomicInteger(0),
                parent?.tokens ?: AtomicReference(TokenTotals()), parent?.recorder, parent?.above,
                parent?.countedRunId ?: child.runId, parent?.limitNames.orEmpty(),
                storedBudgets = parent?.storedBudgets.orEmpty(),
            ),
        ) { hooks.run { child.block() } }
    }

    @ExperimentalKaitApi
    override suspend fun <T> durableStep(
        id: String,
        version: Int,
        boundTo: JsonElement,
        serializer: KSerializer<T>,
        block: suspend KaitRunScope<C>.() -> T,
    ): T = durableStep(id, version, boundTo, serializer, ToolRetryPolicy.Never, block)

    @ExperimentalKaitApi
    override suspend fun <T> durableStep(
        id: String,
        version: Int,
        boundTo: JsonElement,
        serializer: KSerializer<T>,
        retry: ToolRetryPolicy,
        block: suspend KaitRunScope<C>.() -> T,
    ): T {
        refuseInReadStep("Durable step '$id'")
        val state = durable ?: throw KaitConfigurationException(
            "KAIT-E210",
            "durableStep '$id' needs an execution store, but this run scope has none, so nothing " +
                "would be recorded. Open the scope with runScope(executionStore, runId, context) " +
                "using a stable run id.",
        )
        return state.durableStep(StepKey(id, version), boundTo, serializer, retry) { block() }
    }

    @ExperimentalKaitApi
    override suspend fun <T> readStep(
        id: String,
        version: Int,
        boundTo: JsonElement,
        serializer: KSerializer<T>,
        retry: ToolRetryPolicy,
        block: suspend KaitRunScope<C>.() -> T,
    ): T {
        val state = durable ?: throw KaitConfigurationException(
            "KAIT-E210",
            "readStep '$id' needs an execution store, but this run scope has none, so its result would be recorded " +
                "nowhere and the block did not run. Open the scope with runScope(executionStore, runId, context) using a " +
                "stable run id.",
        )
        val key = StepKey(id, version)
        return state.readStep(key, boundTo, serializer, retry) {
            refusingWrites({ tool -> writeInReadStep(state.runId, key, "Write tool '$tool'") }) { block() }
        }
    }

    @ExperimentalKaitApi
    override suspend fun turnStep(id: String, version: Int, message: String, owner: TurnOwner): Turn =
        turnSteps.run(durable, StepKey(id, version), null, message, owner)

    @ExperimentalKaitApi
    override suspend fun turnStep(id: String, version: Int, agent: Agent<C>, message: String, owner: TurnOwner): Turn =
        turnSteps.run(durable, StepKey(id, version), agent, message, owner)

    @ExperimentalKaitApi
    override suspend fun callAfterApproval(
        id: String,
        version: Int,
        toolName: String,
        arguments: JsonObject,
        principal: String,
        tenant: String,
        domainVersion: String,
        expiresAt: java.time.Instant,
    ): ApprovalCall = callAfterApproval(
        id, version, toolName, arguments, principal, tenant, domainVersion, expiresAt, approvers = null, lease = null,
    )

    @ExperimentalKaitApi
    override suspend fun callAfterApproval(
        id: String,
        version: Int,
        toolName: String,
        arguments: JsonObject,
        principal: String,
        tenant: String,
        domainVersion: String,
        expiresAt: java.time.Instant,
        approvers: (suspend (approval: ApprovalRecord, decidedBy: String) -> Boolean)?,
        lease: Duration?,
    ): ApprovalCall {
        refuseInReadStep("callAfterApproval '$id'")
        return approvalCalls.call(
            durable, id, version, toolName, arguments, principal, tenant, domainVersion, expiresAt, approvers, lease,
        )
    }
}

/**
 * The run scope's model port: [call] sends one request; given a chunk sink it streams, sending text as it arrives
 * and then one last chunk with the call's tool calls, usage, finish reason and refusal. A failure is thrown to the
 * collector after every chunk sent before it, so text streamed before a dropped connection is not lost.
 */
@OptIn(ExperimentalKaitApi::class)
internal fun managedModelPort(
    coroutines: ScopeCoroutines,
    call: suspend (ModelPortRequest, (suspend (ModelChunk) -> Unit)?) -> ModelResponse,
): ModelPort =
    object : ModelPort {
        override val guarantees: ExecutionGuarantees = ExecutionGuarantees.Managed
        override suspend fun complete(request: ModelPortRequest): ModelResponse {
            coroutines.check("model port", "the model was not called")
            return call(request, null)
        }

        override fun stream(request: ModelPortRequest): Flow<ModelChunk> = flow {
            coroutines.check("model port", "the model was not called")
            coroutineScope {
                val chunks = Channel<ModelChunk>(Channel.BUFFERED)
                val failure = AtomicReference<Throwable?>()
                val producer = launch {
                    try {
                        call(request) { chunk -> chunks.send(chunk) }
                    } catch (e: Throwable) {
                        failure.set(e)
                    } finally {
                        chunks.close()
                    }
                }
                try {
                    for (chunk in chunks) emit(chunk)
                } catch (e: Throwable) {
                    producer.cancel()
                    throw e
                }
                producer.join()
                failure.get()?.let { throw it }
            }
        }
    }

/** The last chunk of a streamed port call: everything the call returned except the text already streamed. */
internal fun finalChunk(response: ModelResponse): ModelChunk =
    ModelChunk(toolCalls = response.message.toolCalls, usage = response.usage, finishReason = response.finishReason)
        .withRefusalDelta(response.refusal)

@OptIn(ExperimentalKaitApi::class)
internal fun managedToolPort(
    specs: List<ToolSpec>,
    coroutines: ScopeCoroutines,
    callTool: suspend (ToolCall, Int, Int) -> ToolResult,
): ToolPort =
    object : ToolPort {
        override val guarantees: ExecutionGuarantees = ExecutionGuarantees.Managed
        override val tools: List<ToolSpec> = specs
        override suspend fun call(call: ToolCall, step: Int, index: Int): ToolResult {
            require(step >= 0 && index >= 0) { "step and index must not be negative; got step $step, index $index." }
            coroutines.check("tool port", "the tool did not run")
            return callTool(call, step, index)
        }
    }

/** The coroutines of one run scope; its managed ports run only inside them, where the deadline and limits apply. */
internal class ScopeCoroutines(private val runId: String) {
    @Volatile
    private var root: Job? = null

    @Volatile
    private var closed = false

    fun open(job: Job) {
        root = job
    }

    fun close() {
        closed = true
    }

    suspend fun check(port: String, notDone: String) {
        val scope = root
        val caller = currentCoroutineContext()[Job]
        if (!closed && scope != null && caller != null && (caller === scope || scope.isAncestorOf(caller))) return
        throw KaitConfigurationException(
            "KAIT-E125",
            "The $port of run scope '$runId' was called after the scope returned or from a coroutine outside it " +
                "(another CoroutineScope, GlobalScope, runBlocking or NonCancellable), where the run's deadline, " +
                "budget and provider attempt limit cannot bound it, so $notDone. Call the port from the runScope " +
                "block or from coroutines it starts, such as coroutineScope { async { } }, before the block returns.",
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun Job.isAncestorOf(job: Job): Boolean = generateSequence(job.parent) { it.parent }.any { it === this }
}

/** Remembers which call each operation id of one run scope named, so one id never covers two different calls. */
internal class OperationIds {
    private val calls = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String>>()

    fun claim(operationId: String, call: ToolCall) {
        val fingerprint = call.name to canonicalArgumentsHash(call.arguments)
        val previous = calls.putIfAbsent(operationId, fingerprint) ?: return
        if (previous != fingerprint) {
            throw KaitConfigurationException(
                "KAIT-E215",
                "Operation id '$operationId' was already used in this run scope for a different call " +
                    "(tool '${previous.first}'), so tool '${call.name}' was not executed: the id is a write's " +
                    "idempotency key, and reusing it would make the second write look like a retry of the " +
                    "first. Give each tool call its own step and index; repeat a step and index only to " +
                    "repeat the same call.",
            )
        }
    }
}
