package dev.ryvn.kait

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonObject
import java.io.InputStream

/**
 * Experimental, for agent runtimes: the experimental calls of an [Agent], which its extension functions such as
 * `start`, `resume`, `runScope` and `manifest` forward to; an agent returns it from its `calls`. Applications call
 * the extension functions and never this interface. Each member answers the extension function of the same name,
 * which documents it. The turn and approval members throw KAIT-E219 unless the runtime overrides them; [stream] with
 * a run id renames the events of the [stream] without one unless it is overridden.
 */
@ExperimentalKaitApi
public interface AgentCalls<C> {
    /** The versioned agent manifest; answers the extension `Agent.manifest`. */
    public fun manifest(): JsonObject

    /** One turn whose final reply must pass [output]; answers the extension `Agent.invokeStructuredOutput`. */
    public suspend fun <T> invokeStructuredOutput(
        message: String,
        context: C,
        output: StructuredOutput<T>,
        conversationId: String?,
    ): StructuredResult<T>

    /** One run, as the stable [Agent.stream]; the default [stream] with a run id renames its events. */
    public fun stream(
        message: String,
        context: C,
        conversationId: String?,
    ): Flow<AgentEvent>

    /**
     * One run under the caller's [runId]; answers the extension `Agent.stream` with a run id. The default renames only
     * the events of [stream], stamping a copy of each with [runId] and a sequence counted from 0 in emission order; a
     * runtime overrides it so that its run scope, tools and listeners see [runId] too, as the built-in runtime does.
     */
    public fun stream(
        message: String,
        context: C,
        runId: String,
        conversationId: String?,
    ): Flow<AgentEvent> {
        require(runId.isNotBlank()) {
            "stream needs a non-blank runId: pass a stable id for the run, such as one derived from the request's intent."
        }
        return flow {
            var sequence = 0L
            stream(message, context, conversationId).collect { emit(it.stamped(runId, sequence++)) }
        }
    }

    /** A run scope; answers the extension `Agent.runScope` without a store. */
    public suspend fun <T> runScope(
        context: C,
        events: (suspend (AgentEvent) -> Unit)?,
        block: suspend KaitRunScope<C>.() -> T,
    ): T

    /** A run scope backed by [executionStore]; answers the extension `Agent.runScope` with a store. */
    public suspend fun <T> runScope(
        executionStore: ExecutionStore,
        runId: String,
        context: C,
        events: (suspend (AgentEvent) -> Unit)?,
        block: suspend KaitRunScope<C>.() -> T,
    ): T

    /** Answers the extension `Agent.start`; the default throws KAIT-E219. */
    public suspend fun start(
        message: String,
        context: C,
        runId: String,
        conversationId: String?,
        owner: TurnOwner?,
    ): Turn = throw turnsNotSupported("start")

    /** Answers the extension `Agent.resume`; the default throws KAIT-E219. */
    public suspend fun resume(
        runId: String,
        context: C,
        owner: TurnOwner?,
        vararg decisions: ApprovalDecision,
    ): Turn = throw turnsNotSupported("resume")

    /** Answers the extension `Agent.streamTurn`; the default throws KAIT-E219 when collected. */
    public fun streamTurn(
        message: String,
        context: C,
        runId: String,
        conversationId: String?,
        owner: TurnOwner?,
    ): Flow<TurnEvent> = flow { throw turnsNotSupported("streamTurn") }

    /** Answers the extension `Agent.streamResume`; the default throws KAIT-E219 when collected. */
    public fun streamResume(
        runId: String,
        context: C,
        owner: TurnOwner?,
        vararg decisions: ApprovalDecision,
    ): Flow<TurnEvent> = flow { throw turnsNotSupported("streamResume") }

    /** Answers the extension `Agent.pendingApprovals`; the default throws KAIT-E219. */
    public suspend fun pendingApprovals(runId: String, owner: TurnOwner?): List<PendingApproval> =
        throw turnsNotSupported("pendingApprovals")

    /** Answers the extension `Agent.decide`; the default throws KAIT-E219. */
    public suspend fun decide(runId: String, owner: TurnOwner?, vararg decisions: ApprovalDecision): List<PendingApproval> =
        throw turnsNotSupported("decide")

    /** Answers the extension `Agent.requestStop`; the default throws KAIT-E219. */
    public suspend fun requestStop(runId: String, owner: TurnOwner?, by: String, reason: String?, resumable: Boolean): StopRequest =
        throw turnsNotSupported("requestStop")

    /** Answers the extension `Agent.pendingApprovalsFor`; the default throws KAIT-E219. */
    public suspend fun pendingApprovalsFor(runId: String, approvalId: String, approver: String): List<PendingApproval> =
        throw turnsNotSupported("pendingApprovalsFor")

    /** Answers the extension `Agent.decideAsApprover`; the default throws KAIT-E219. */
    public suspend fun decideAsApprover(runId: String, vararg decisions: ApprovalDecision): List<PendingApproval> =
        throw turnsNotSupported("decideAsApprover")

    /** Answers the extension `Agent.approvalByReference`; the default throws KAIT-E219. */
    public suspend fun approvalByReference(reference: String): ApprovalRecord? =
        throw turnsNotSupported("approvalByReference")

    /** One run on [input] with its files; answers the extension `Agent.invoke` with a [UserInput]. The default throws KAIT-E219. */
    public suspend fun invoke(input: UserInput, context: C, conversationId: String?): AgentResult =
        throw inputFilesNotSupported("invoke")

    /** One run on [input] with its files as events; answers the extension `Agent.stream` with a [UserInput]. The default throws KAIT-E219 when collected. */
    public fun stream(input: UserInput, context: C, conversationId: String?): Flow<AgentEvent> =
        flow { throw inputFilesNotSupported("stream") }

    /** As [invokeStructuredOutput] with a message, on [input] with its files; the default throws KAIT-E219. */
    public suspend fun <T> invokeStructuredOutput(
        input: UserInput,
        context: C,
        output: StructuredOutput<T>,
        conversationId: String?,
    ): StructuredResult<T> = throw inputFilesNotSupported("invokeStructuredOutput")

    /** Answers the extension `Agent.start` with a [UserInput] that has files; the default throws KAIT-E219. */
    public suspend fun start(
        input: UserInput,
        context: C,
        runId: String,
        conversationId: String?,
        owner: TurnOwner?,
    ): Turn = throw inputFilesNotSupported("start")

    /** Answers the extension `Agent.streamTurn` with a [UserInput] that has files; the default throws KAIT-E219 when collected. */
    public fun streamTurn(
        input: UserInput,
        context: C,
        runId: String,
        conversationId: String?,
        owner: TurnOwner?,
    ): Flow<TurnEvent> = flow { throw inputFilesNotSupported("streamTurn") }

    /** The bytes of file [id] of run [runId] for [owner], or null; an agent that keeps no files has none. */
    public suspend fun openFile(runId: String, id: String, owner: TurnOwner?): InputStream? = null
}
