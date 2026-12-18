package dev.ryvn.kait.ktor

import dev.ryvn.kait.Agent
import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.AgentResult
import dev.ryvn.kait.SimpleAgent
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationPlugin
import io.ktor.server.application.createApplicationPlugin
import io.ktor.util.AttributeKey
import kotlinx.coroutines.flow.Flow
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

internal class AgentHandler(
    val invoke: suspend (ApplicationCall, String, String) -> AgentResult,
    val stream: suspend (ApplicationCall, String, String) -> Flow<AgentEvent>,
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

/** Configuration for `install(Kait) { ... }`. */
public class KaitConfig {
    internal var handler: AgentHandler? = null
        private set

    public var agent: SimpleAgent? = null
        set(value) {
            field = value
            handler = value?.toHandler()
        }

    /** Resolves the authenticated principal id; return null when unauthenticated. */
    public var principalId: (suspend (ApplicationCall) -> String?)? = null

    public var heartbeatInterval: Duration? = 15.seconds

    public var allowAnonymous: Boolean = false

    /** Sends tool arguments and raw tool results over SSE; hidden by default. */
    public var exposeToolPayloads: Boolean = false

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
    val heartbeatInterval: Duration?,
    val allowAnonymous: Boolean,
    val exposeToolPayloads: Boolean,
)

internal val KaitRuntimeKey = AttributeKey<KaitRuntime>("KaitRuntime")

/** Ktor plugin holding the agent, principal resolver, and SSE settings for [kaitAgent] routes. */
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
            heartbeatInterval = heartbeat,
            allowAnonymous = config.allowAnonymous,
            exposeToolPayloads = config.exposeToolPayloads,
        ),
    )
}
