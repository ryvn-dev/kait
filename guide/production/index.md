# Go to production

> Kait 0.4.0-alpha.2. All pages: https://ryvn-dev.github.io/kait/llms.txt

This page helps you decide three things before real users arrive: which defaults to keep, which time limits to set, and
which controls to add. The rules of each limit and control are in
[Limits, retries and middleware](https://ryvn-dev.github.io/kait/production/index.md), and every error code is in the [error reference](https://ryvn-dev.github.io/kait/errors/index.md).

## Defaults

These defaults are on, and you can override each one in one line in the builder:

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
| `maxToolOutputChars` (experimental; characters of one tool's output the model is sent; [a longer one is cut and can be read on](https://ryvn-dev.github.io/kait/guide/tools/index.md#a-long-output)) | 80,000; not measured | `maxToolOutputChars = 50_000`, or `null` for no limit |
| Arguments of one tool call | 1 MiB and 64 levels of nesting, then KAIT-E142 and the tool does not run | fixed |
| `install(Kait)` request body (experimental) | 1 MiB, then 413 | `maxRequestBytes` |
| `install(Kait)` chat message (experimental) | 100000 characters, then 413 | `maxMessageChars` |
| Messages kept per conversation, in-memory stores / `JdbcConversationStore` (experimental) | 100 / all | `maxMessages` |
| Branches of one `readChildren` call (experimental, `kait-strategies`) | 16, then KAIT-E239; not measured | fixed |
| `readChildren` wait for a cancelled branch to end (experimental) | 10 seconds, then KAIT-E103; not measured | fixed |
| Turn steps (`turnStep`) of one run (experimental) | 64, then KAIT-E126 (`LimitReached`); not measured | fixed |
| `summarizationMiddleware` history in one summary request | `triggerTokens` | `maxSummaryInputTokens` (experimental) |

## Time limits and retries

- `timeout` is how long a user may wait, for the whole run with every retry and tool in it. It is 120 seconds unless you
  set it.
- `modelCallTimeout` is how long one request to the model may take. There is none unless you set it. Set it well below
  `timeout`, so that a request that hangs leaves time to ask again.
- `toolCallTimeout` (experimental) is how long a tool may take. Set it for the same reason. A write that runs over may
  have taken effect, so Kait does not retry it unless its tool has a retry policy, and the model reads that the outcome
  is unknown ([what a tool's limit does](https://ryvn-dev.github.io/kait/production/index.md#time-limits-and-retries)).
- `maxRetries` caps how often Kait retries a request to the model that failed for a passing reason. If you have a retry
  loop of your own around the call, set `maxRetries = 0`.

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

To bound a whole call with its retries and the waits between them, add
[`toolTimeoutMiddleware`](https://ryvn-dev.github.io/kait/production/index.md#tool-timeouts-output-limits-and-write-checks).

For which errors are retried, how long the waits are, where the retry sits among your middleware, and timeouts you write
yourself, see [Time limits and retries](https://ryvn-dev.github.io/kait/production/index.md#time-limits-and-retries).

## Production controls

None of these is on unless you add it.

- To cap what a run may cost, add `budgetMiddleware`, or put `withBudget { }` around several runs. It is a soft ceiling:
  a call that has started is paid for ([recipe](https://ryvn-dev.github.io/kait/recipes/cap-the-cost-of-a-run/index.md),
  [rules](https://ryvn-dev.github.io/kait/production/index.md#cost-and-content-guardrails)).
- To cap what one customer or one day may use over every run, give `budgetMiddleware` a `key` for tokens, and a write
  tool a `limitTotal` for amounts such as money (experimental,
  [a limit over every run](https://ryvn-dev.github.io/kait/production/index.md#a-limit-over-every-run)).
- To end a loop sooner than `maxSteps`, add `modelCallLimitMiddleware(maxModelCalls)` and
  `toolCallLimitMiddleware(maxToolCalls)`, or `toolCallLimitMiddleware(tool, maxToolCalls)` (experimental) for one tool
  ([what each limit counts over](https://ryvn-dev.github.io/kait/production/index.md#what-each-limit-counts-over)).
- To keep some text from the model, or from the user, add `inputGuardrailMiddleware` and `outputGuardrailMiddleware`.
  They fail the run when your check trips ([rules](https://ryvn-dev.github.io/kait/production/index.md#cost-and-content-guardrails)).
- If a tool can hang, add `toolTimeoutMiddleware`. To allow one tool less output than `maxToolOutputChars`, add
  `toolOutputLimitMiddleware` ([rules](https://ryvn-dev.github.io/kait/production/index.md#tool-timeouts-output-limits-and-write-checks)).
- If the agent has dozens of tools, add `toolSearchMiddleware` (experimental): the model finds the rarer ones with a
  search ([Many tools](https://ryvn-dev.github.io/kait/guide/tool-search/index.md)).
- For numbers or an audit log, add `listenerMiddleware`. It reports each model call of the loop, each tool call and the
  run's end to your `AgentListener` ([rules](https://ryvn-dev.github.io/kait/production/index.md#run-observability)). For spans and metrics, see
  [Tracing with OpenTelemetry](https://ryvn-dev.github.io/kait/guide/tracing/index.md).
- To know what a stopped run did, call `store.runRecord(runId)` (experimental) for a turn or run scope over an execution
  store. It says which writes may have taken effect and what to do next
  ([what happened to a run](https://ryvn-dev.github.io/kait/durable-steps/index.md#what-happened-to-this-run)).
- When old tool results make up most of a conversation, add `oldToolResultsMiddleware` (experimental): the model reads one
  line in place of each ([Old tool results](https://ryvn-dev.github.io/kait/guide/old-tool-results/index.md)).
- When conversations get long, add `summarizationMiddleware`. It replaces older history with one summary from a model you
  pass ([rules](https://ryvn-dev.github.io/kait/production/index.md#long-conversations)).
- For anything else at every step, use `beforeAgent`, `beforeModel`, `wrapModelCall`, `wrapToolCall`, `afterModel`,
  `afterAgent`, and the observer `onToolRejected` ([hooks](https://ryvn-dev.github.io/kait/production/index.md#advanced-middleware-hooks)).

Before you deploy, also read what Kait does not do in this release, in [Limitations](https://ryvn-dev.github.io/kait/limitations/index.md), and each
guarantee with the tests behind it, in [Guarantees](https://ryvn-dev.github.io/kait/guarantees/index.md).
