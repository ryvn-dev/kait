# Production

The settings that bound a run, what a call returns, and the controls to add before real users arrive. The full
contract of each control, with its middleware hooks, is in the [production reference](../production.md); every
error code is in the [error reference](../errors.md).

## Defaults

Production-safe defaults are on, visible, and each overridable in
one line in the builder:

| Setting | Default | Override |
|---|---|---|
| `maxSteps` (model-call rounds per run) | 8 | `maxSteps = 20` |
| `timeout` (whole invoke, incl. structured repair) | 120 seconds | `timeout = 30.seconds`, or `null` to disable |
| `maxRetries` (408 / 409 / 429 / 5xx / network; jittered backoff doubling from 200 ms to 5 s, or the provider's `Retry-After`) | 3 | `maxRetries = 0` to disable |
| Longest `Retry-After` waited for; a longer one ends the call at once | 60 seconds | `middleware { use(retryMiddleware(maxRetryAfter = 90.seconds)) }` |
| `maxParallelTools` (concurrent reads / parallel writes per step, order preserved; writes serial by default) | 8 | `maxParallelTools = 1` for sequential reads; `parallel = true` on a write tool to overlap writes |
| `structuredRepairAttempts` (in-loop JSON repair turns) | 1 | `structuredRepairAttempts = 0` to disable |
| `maxReasks` (experimental; answers `afterModel` may reject per run) | 2 | `maxReasks = 0` to disable |
| `streamOnlyAcceptedText` (experimental; hold stream text until `afterModel` accepts it) | `false` | `streamOnlyAcceptedText = true` |
| `cleanupTimeout` (total `afterAgent` cleanup bound) | 10 seconds | `cleanupTimeout = null` to disable |
| `maxProviderAttempts` (provider requests per run, retries included) | 64 | `maxProviderAttempts = 16` |
| `modelCallTimeout` (each provider request, retries included) | none | `modelCallTimeout = 20.seconds` |
| `toolCallTimeout` (experimental; every tool of the agent: each run of a handler, each retry with its own bound) | none | `toolCallTimeout = 10.seconds` |
| `toolTimeoutMiddleware` (one tool or all: the whole call, retries and the waits between them included) | none | `middleware { use(toolTimeoutMiddleware(Duration.INFINITE, perTool = mapOf("search" to 10.seconds))) }` bounds only `search` |
| `ToolRetryPolicy.Transient` waits (per tool, between attempts) | 100 to 200 ms, doubling, at most 5 s | `initialBackoff = 500.milliseconds` |
| `openAi(...)` connect limit / silence on an open connection | 10 seconds / 10 minutes | your own `httpClient`; `modelCallTimeout` for a shorter bound |
| `openAi(...)` reply size / one stream event / error body | 32 MiB / 16 MiB / 1 MiB, then KAIT-E301 | fixed |
| Arguments of one tool call | 1 MiB and 64 levels of nesting, then KAIT-E142 and the tool does not run | fixed |
| `install(Kait)` request body (experimental) | 1 MiB, then 413 | `maxRequestBytes` |
| `install(Kait)` chat message (experimental) | 100000 characters, then 413 | `maxMessageChars` |
| Messages kept per conversation, in-memory stores / `JdbcConversationStore` (experimental) | 100 / all | `maxMessages` |
| Branches of one `readChildren` call (experimental, `kait-strategies`) | 16, then KAIT-E239; not measured | fixed |
| `readChildren` wait for a cancelled branch to end (experimental) | 10 seconds, then KAIT-E103; not measured | fixed |
| `summarizationMiddleware` history in one summary request | `triggerTokens` | `maxSummaryInputTokens` (experimental) |

## Time limits and retries

`timeout` bounds the whole run (model calls, retries, tools, structured
repair) and throws `KaitTimeoutException` on expiry; `modelCallTimeout`
bounds each provider request, and one that runs over is retried;
`maxRetries` retries 408, 409, 429, 5xx, and network failures with jittered
backoff, or after the wait the provider named in `Retry-After`; a wait
over 60 seconds, or longer than the run has left, ends the call at once
with the provider's error;
an OpenAI 429 for an exhausted quota (`insufficient_quota`) is a
`ProviderException` and is not retried, and neither is a protocol,
certificate or interrupted-I/O failure; a provider's `x-should-retry`
header overrides the status rule both ways. `toolCallTimeout`
(experimental) bounds each run of a tool's handler: a read that runs
over retries under its tool's `ToolRetryPolicy.Transient`, a write
retries with the same idempotency key only under `Transient`, and any
other write that runs over ends as an unknown outcome (KAIT-E123).

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/timelimits/TimeLimits.kt#time-limits -->
```kotlin
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi
import kotlin.time.Duration.Companion.seconds

val agent = createAgent {
    model = openAi("gpt-6-luna")
    timeout = 60.seconds
    modelCallTimeout = 20.seconds
}
```

### Which limit for a tool

| Limit | What it bounds | Use it for |
|---|---|---|
| `timeout` | the whole run, every tool call in it included | every agent; it is on by default |
| `toolCallTimeout` (experimental) | each run of any tool's handler | one bound for all tools, shorter than `timeout`, so that a hung tool leaves the run time to go on |
| `timeout` on a `readTool` or `writeTool` | each run of that tool's handler, in place of `toolCallTimeout` | the tool that is slower than the others, or must be faster |

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/production/ToolTimeouts.kt#tool-timeouts -->
```kotlin
@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi
import kotlinx.serialization.Serializable
import kotlin.time.Duration.Companion.seconds

@Serializable
data class Product(val sku: String)

val agent = createAgent {
    model = openAi("gpt-6-luna", reasoningEffort = "none")
    timeout = 60.seconds
    toolCallTimeout = 5.seconds
    tools {
        readTool<Product>("find_product", "Look up a product") { product -> catalog.find(product.sku) }
        readTool<Product>("sales_report", "Sales of a product this year", timeout = 30.seconds) { product ->
            catalog.report(product.sku)
        }
    }
}
```

A tool's own `timeout` follows the rules of `toolCallTimeout`: 1 millisecond to 24 hours (else KAIT-E216), each retry
with its own bound, and a write that runs over without `Transient` ends as an unknown outcome (KAIT-E123). The agent
applies it, so a tool exported through `kait-mcp` and called from outside an agent runs without it, and a tool added
with `externalTool` or taken from an MCP server has none: `toolCallTimeout` bounds that one. To bound a whole
call with its retries and the waits between them, add
[`toolTimeoutMiddleware`](../production.md#tool-timeouts-output-limits-and-write-checks).

Which errors are retried, where the retry sits among your middleware,
and timeouts you write yourself: [Time limits and retries](../production.md#time-limits-and-retries).

## What a call returns

| Type | Field | Notes |
|---|---|---|
| `AgentResult` (`invoke`) | `text` | Final answer, after `afterModel` and `afterAgent` hooks |
| | `messages: List<Message>` | Loaded history plus this run, without system prompts |
| | `usage: Usage` | Tokens for the run: `inputTokens`, `outputTokens`, `totalTokens` |
| | `finishReason` | `Stop`, `Length`, `ContentFilter`, or `Unknown`; never `ToolCalls` |
| | `runId`, `providerAttempts` | Run id; provider requests sent, retries included |
| `ModelResponse` (`handler` result in `wrapModelCall`) | `message: Message.Assistant` | One model reply |
| | `usage: Usage?` | `null` when the provider reports none |
| | `finishReason` | `Stop`, `ToolCalls`, `Length`, `ContentFilter`, or `Unknown` |
| | `refusal: String?` | Set on a refusal; the run then throws `ModelRefusalException` |
| `Message.Assistant` | `text`, `toolCalls: List<ToolCall>` | `ToolCall` has `id`, `name`, `arguments: JsonObject`, `argumentsError: String?` |
| `AgentEvent.Completed` | `text`, `usage`, `finishReason` | Nothing else from `AgentResult` |

If the provider truncates output (`finishReason = Length`), plain
`invoke` returns the partial text with `result.finishReason ==
FinishReason.Length` — check it before treating the text as complete.
The tool calls of a reply that ended with `Length` are not executed;
the model gets an error result instead. No other finish reason marks a
reply as cut off, and a call that a strategy of your own builds from a
cut-off reply runs ([limitations](../limitations.md#tools-and-concurrency)).
Where a typed answer is expected, a reply cut by a content filter
[ends the run](structured-output.md#how-the-reply-is-checked).

## Production controls

Opt in to each control in the builder; the [production reference](../production.md) has the full contract.

- **Budgets:** `budgetMiddleware` and `withBudget { }` set a soft ceiling on tokens or cost, checked before each model call and charged after it, so every call already in flight when the limit is crossed completes (the overshoot is bounded by the calls in flight, one call when they are sequential); `budgetMiddleware` counts a turn over its pauses and restarts, and `withBudget` counts several invokes together in one process, in memory ([details](../production.md#cost-and-content-guardrails)).
- **Call limits:** `modelCallLimitMiddleware(maxModelCalls)` and `toolCallLimitMiddleware(maxToolCalls)` stop runaway loops, and `toolCallLimitMiddleware(tool, maxToolCalls)` (experimental) caps one tool ([details](../production.md#advanced-middleware-hooks); [what each limit counts over](../production.md#what-each-limit-counts-over)).
- **Guardrails:** `inputGuardrailMiddleware` and `outputGuardrailMiddleware` fail the run when your check trips ([details](../production.md#cost-and-content-guardrails)).
- **Tool timeouts and output limits:** `toolTimeoutMiddleware` and `toolOutputLimitMiddleware` bound each tool call and the result the model sees ([details](../production.md#tool-timeouts-output-limits-and-write-checks)).
- **Run observability:** `listenerMiddleware` reports every model call the loop makes, every tool call, and the run's end to your `AgentListener`, but not a model call a tool or middleware makes through `KaitRun.callModel`, such as the summary call; in an experimental run scope the listener also sees the scope's start and end, under the scope's run id ([details](../production.md#run-observability)). For spans, see [Tracing with OpenTelemetry](tracing.md).
- **After a failure:** for a turn or run scope over an execution store, `store.runRecord(runId)` (experimental) says what the run did, which writes may have taken effect and what to do next ([details](../durable-steps.md#what-happened-to-this-run)).
- **Summarization:** `summarizationMiddleware` replaces older history with one summary from a model you pass ([details](../production.md#long-conversations)).
- **Custom hooks:** `beforeAgent`, `beforeModel`, `wrapModelCall`, `wrapToolCall`, `afterModel`, `afterAgent`, and the observer `onToolRejected` cover anything else ([details](../production.md#advanced-middleware-hooks)).

Before you deploy, also read what Kait does not do in this release: [Limitations](../limitations.md), and
each guarantee with the tests behind it: [Guarantees](../guarantees.md).
