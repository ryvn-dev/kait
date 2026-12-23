@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.middleware

import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolCallRequest
import dev.ryvn.kait.ToolResult
import dev.ryvn.kait.ToolTimeoutException
import dev.ryvn.kait.UnknownToolOutcomeException
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration

/** What [toolTimeoutMiddleware] does on timeout: `ErrorResult` returns an error result to the model, `Throw` throws `ToolTimeoutException`. */
public enum class ToolTimeoutBehavior { ErrorResult, Throw }

/**
 * Bounds each tool call by [timeout] ([perTool] overrides by tool name), defaulting to an error result the model can
 * react to; `Duration.INFINITE` sets no bound, and a timeout that is not positive throws IllegalArgumentException.
 * A timed-out write may still have taken effect, so its outcome is `Unknown`: [ToolTimeoutBehavior.ErrorResult]
 * returns an error result with outcome [ToolCallOutcome.Unknown] that names the intent, and
 * [ToolTimeoutBehavior.Throw] throws [UnknownToolOutcomeException] (KAIT-E123) caused by [ToolTimeoutException]. A
 * timed-out read fails, or throws [ToolTimeoutException] (KAIT-E113).
 *
 * Middleware cannot see an agent's tools when the agent is built, so a [perTool] name that is no tool of it is not an
 * error there. The first call of a tool without an entry logs one WARN naming the entries that match no tool offered to
 * the model or called so far. To bound one tool's handler, prefer `timeout = ...` where the tool is declared.
 */
public fun <C> toolTimeoutMiddleware(
    timeout: Duration,
    perTool: Map<String, Duration> = emptyMap(),
    onTimeout: ToolTimeoutBehavior = ToolTimeoutBehavior.ErrorResult,
): AgentMiddleware<C> = ToolTimeoutMiddleware(timeout, perTool.toMap(), onTimeout)

internal class ToolTimeoutMiddleware<C>(
    private val timeout: Duration,
    private val perTool: Map<String, Duration>,
    private val onTimeout: ToolTimeoutBehavior,
) : AgentMiddleware<C> {
    override val runsAfterAgent: Boolean = false

    init {
        require(timeout.isPositive()) { "timeout must be positive." }
        val invalid = perTool.filterValues { !it.isPositive() }.keys
        require(invalid.isEmpty()) { "perTool timeouts must be positive; fix: ${invalid.joinToString()}." }
    }

    private val unmatched: MutableSet<String> = ConcurrentHashMap.newKeySet<String>().apply { addAll(perTool.keys) }
    private val warned = AtomicBoolean(false)

    override suspend fun wrapModelCall(
        request: ModelRequest,
        context: C,
        handler: suspend (ModelRequest) -> ModelResponse,
    ): ModelResponse {
        if (unmatched.isNotEmpty()) request.tools.forEach { unmatched -= it.name }
        return handler(request)
    }

    override suspend fun wrapToolCall(
        request: ToolCallRequest,
        context: C,
        handler: suspend (ToolCallRequest) -> ToolResult,
    ): ToolResult {
        val limit = limitOf(request.name)
        // What the handler returned stands, though the limit ended before it could be handed over.
        var returned: ToolResult? = null
        return withTimeoutOrNull(limit) { handler(request).also { returned = it } } ?: returned ?: when (onTimeout) {
            ToolTimeoutBehavior.ErrorResult -> if (request.tool.writes) {
                ToolResult(
                    request.call.id,
                    "Error: tool '${request.name}' timed out after $limit and its " +
                        "outcome is unknown for intent '${request.idempotencyKey}'. " +
                        "Do not retry under a new identity; reconcile that intent first.",
                    isError = true,
                )
                    .withOutcome(ToolCallOutcome.Unknown)
            } else {
                ToolResult(
                    request.call.id,
                    "Error: tool '${request.name}' timed out after $limit.",
                    isError = true,
                )
            }
            ToolTimeoutBehavior.Throw -> if (request.tool.writes) {
                throw UnknownToolOutcomeException(
                    request.name, request.idempotencyKey,
                    cause = ToolTimeoutException(request.name, limit),
                )
            } else {
                throw ToolTimeoutException(request.name, limit)
            }
        }
    }

    private fun limitOf(tool: String): Duration {
        unmatched -= tool
        perTool[tool]?.let { return it }
        val names = unmatched.sorted()
        if (names.isNotEmpty() && warned.compareAndSet(false, true)) {
            log.warn(
                "toolTimeoutMiddleware has a perTool timeout for {}, but no tool of that name was offered to the model or " +
                    "called so far; '{}' runs under the default timeout of {}. Use the tools' registered names in perTool.",
                names.joinToString { "'$it'" }, tool, timeout,
            )
        }
        return timeout
    }
}

private val log = LoggerFactory.getLogger(ToolTimeoutMiddleware::class.java)
