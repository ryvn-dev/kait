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
    invoke = { call, message, conversationId -> invoke(message, resolved("context") { context(call) }, conversationId) },
    stream = { call, message, conversationId -> stream(message, resolved("context") { context(call) }, conversationId) },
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
     * Experimental: resolves the authenticated tenant per request, next to [principalId], for every built-in route: the
     * chat, run and turn routes key each conversation id and run id by the tenant and the principal together
     * ([conversationIdFor] and [runIdFor] with a tenant), and a turn's owner too ([turnOwnerFor]). With a resolver, a null
     * or blank tenant is 401, also for an anonymous request, and a throwing resolver is 500. Null, the default, keys ids
     * by the principal alone and gives every turn the owner tenant `kait-ktor`.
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

    /**
     * Experimental: the most bytes the built-in routes read of a request body; defaults to 1 MiB (1048576). A body over
     * it, by its Content-Length or while it is read, is answered 413 `payload_too_large` (KAIT-E141) and nothing runs.
     * A value below 1 fails at install.
     */
    @ExperimentalKaitApi
    public var maxRequestBytes: Long = DEFAULT_MAX_REQUEST_BYTES

    /**
     * Experimental: the most characters the `message` of a chat request may have; defaults to 100000. A longer one is
     * answered 413 `payload_too_large` (KAIT-E141) and nothing runs. A value below 1 fails at install.
     */
    @ExperimentalKaitApi
    public var maxMessageChars: Int = DEFAULT_MAX_MESSAGE_CHARS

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
    val maxRequestBytes: Long,
    val maxMessageChars: Int,
)

internal val KaitRuntimeKey = AttributeKey<KaitRuntime>("KaitRuntime")

/** Ktor plugin holding the agent, principal resolver, and SSE settings for [kaitAgent] and [kaitRuns] routes; install throws KaitConfigurationException (KAIT-E226) when heartbeatInterval is non-positive or a request limit is below 1. */
public val Kait: ApplicationPlugin<KaitConfig> = createApplicationPlugin(
    name = "Kait",
    createConfiguration = ::KaitConfig,
) {
    val config = pluginConfig
    val heartbeat = config.heartbeatInterval
    requireRegistration(heartbeat == null || heartbeat.isPositive()) {
        "heartbeatInterval must be positive or null to disable heartbeats; " +
            "pass heartbeatInterval = 15.seconds or heartbeatInterval = null."
    }
    requireRegistration(config.maxRequestBytes >= 1) {
        "maxRequestBytes must be at least 1, but was ${config.maxRequestBytes}; pass a limit such as 1048576 (1 MiB)."
    }
    requireRegistration(config.maxMessageChars >= 1) {
        "maxMessageChars must be at least 1, but was ${config.maxMessageChars}; pass a limit such as 100000."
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
            maxRequestBytes = config.maxRequestBytes,
            maxMessageChars = config.maxMessageChars,
        ),
    )
}
