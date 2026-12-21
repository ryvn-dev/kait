@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.Agent
import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.AgentResult
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.SimpleAgent
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationPlugin
import io.ktor.server.application.createApplicationPlugin
import io.ktor.util.AttributeKey
import kotlinx.coroutines.flow.Flow
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

internal class AgentHandler(
    val invoke: suspend (ApplicationCall, String, String?) -> AgentResult,
    val stream: suspend (ApplicationCall, String, String?) -> Flow<AgentEvent>,
)

internal fun SimpleAgent.toHandler(): AgentHandler = AgentHandler(
    invoke = { _, message, conversationId -> invoke(message, conversationId) },
    stream = { _, message, conversationId -> stream(message, conversationId) },
)

internal fun <C> Agent<C>.toHandler(
    context: suspend (ApplicationCall) -> C,
): AgentHandler = AgentHandler(
    invoke = { call, message, conversationId -> invoke(message, conversationId, context(call)) },
    stream = { call, message, conversationId -> stream(message, conversationId, context(call)) },
)

/** Configuration for `install(Kait) { ... }`, the block's receiver; values are captured at install, so configure it only inside the install block. Build it there, not with its constructor. */
public class KaitConfig {
    internal var handler: AgentHandler? = null
        private set

    /** Plain agent served by [kaitAgent] routes; setting it replaces any [agentWithContext] agent. It reads only a plain agent, so it reads null after [agentWithContext]. */
    public var agent: SimpleAgent? = null
        set(value) {
            field = value
            handler = value?.toHandler()
        }

    /** Resolves the authenticated principal id per request; return null or blank when unauthenticated (401 unless [allowAnonymous]), and a throwing resolver fails the request with 500. */
    public var principalId: (suspend (ApplicationCall) -> String?)? = null

    /**
     * Experimental: resolves the authenticated tenant per request for the [kaitTurns] routes, next to [principalId]: a
     * turn's owner and run id are keyed by the tenant and the principal together. Null, the default, gives every turn
     * the fixed tenant `kait-ktor`; with a resolver, a null or blank tenant is 401 and a throwing resolver is 500. The
     * chat and run routes do not read it.
     */
    @ExperimentalKaitApi
    public var tenantOf: (suspend (ApplicationCall) -> String?)? = null

    /** Interval between SSE heartbeat comments; defaults to 15 seconds, null disables them, and a non-positive value fails at install. */
    public var heartbeatInterval: Duration? = 15.seconds

    /** Allows requests with no principal under a shared anonymous namespace; defaults to false, so a principal is required. */
    public var allowAnonymous: Boolean = false

    /**
     * Sends tool arguments and raw tool results over SSE, and the arguments of pending approvals in the answers of the
     * turn routes to the turn's owner; hidden by default. The approver routes always show an accepted approver the
     * arguments it decides on.
     */
    public var exposeToolPayloads: Boolean = false

    /** Serves a typed-context [agent], resolving its context from each request with [context]; replaces any plain [agent]. [context] runs per request; its exceptions become a 500 error response and cancellation propagates. */
    public fun <C> agentWithContext(
        agent: Agent<C>,
        context: suspend (ApplicationCall) -> C,
    ) {
        this.agent = null
        handler = agent.toHandler(context)
    }
}

internal class KaitRuntime(
    val handler: AgentHandler?,
    val principalId: (suspend (ApplicationCall) -> String?)?,
    val tenantOf: (suspend (ApplicationCall) -> String?)?,
    val heartbeatInterval: Duration?,
    val allowAnonymous: Boolean,
    val exposeToolPayloads: Boolean,
)

internal val KaitRuntimeKey = AttributeKey<KaitRuntime>("KaitRuntime")

/** Ktor plugin holding the agent, principal resolver, and SSE settings for [kaitAgent] and [kaitRuns] routes; install throws IllegalArgumentException when heartbeatInterval is non-positive. */
public val Kait: ApplicationPlugin<KaitConfig> = createApplicationPlugin(
    name = "Kait",
    createConfiguration = ::KaitConfig,
) {
    val config = pluginConfig
    val heartbeat = config.heartbeatInterval
    require(heartbeat == null || heartbeat.isPositive()) {
        "heartbeatInterval must be positive or null to disable heartbeats; " +
            "pass heartbeatInterval = 15.seconds or heartbeatInterval = null."
    }
    application.attributes.put(
        KaitRuntimeKey,
        KaitRuntime(
            handler = config.handler,
            principalId = config.principalId,
            tenantOf = config.tenantOf,
            heartbeatInterval = heartbeat,
            allowAnonymous = config.allowAnonymous,
            exposeToolPayloads = config.exposeToolPayloads,
        ),
    )
}
