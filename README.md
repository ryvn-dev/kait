# Kait — Kotlin AI Toolkit

*Pronounced "kite".*

**Kait makes Kotlin feel like it naturally gained AI ability.**
You write ordinary Kotlin — coroutines, `Flow`, DSLs, data classes —
and the agent runtime runs underneath it. The programming model is
Kotlin; the execution model is Kait's problem, not yours.

> Use intelligence where uncertainty exists. Use software
> everywhere else.

Kait is a lightweight agent toolkit for Kotlin backends, designed
for developers and the coding agents who increasingly write their
code. Three ideas shape it:

- **Calm Technology — quiet by default, explicit at risk.** A read
  tool is one lambda. Nothing asks for your attention until a call
  can move money, delete data, or retry a side effect — then the
  tool is a `writeTool` whose `allow` check is a required
  parameter, so a write without a check does not compile, and a
  write with retry but no idempotency key fails fast with a
  diagnostic that names the fix. Decisions, not knowledge-base articles.
- **Agent Experience (AX) — correctness by construction.** The
  design target is that even the weakest coding agent can build a
  highly customised agent and get it right: one obvious way per
  task, constrained and validated building blocks, standardized
  `KAIT-E*` error codes, a machine-readable agent manifest,
  and examples that compile verbatim. Don't make the agent remember
  what the system can enforce.
- **Thinking-order writing.** You express intent in the order you
  think it — model, tools, prompt, middleware — not in the order a
  graph runtime demands. Execution Model is not Programming Model:
  no nodes, no edges, no state reducers to wire before the first
  answer. Orchestration stays in your Kotlin: `coroutineScope`,
  `async`, `Flow`, and ordinary functions.

No annotation-driven wiring, no reflection, no code generation, no
graph runtime, no framework lock-in. The only annotation you write
is `@Serializable` on your own data classes.

> **Status:** pre-release. Kait is under active development, not yet
> published to Maven Central, and the API may change before 1.0.
> Coordinates below show the intended 0.1 artifacts. Feedback is very
> welcome. Shipped today: typed read and write tools, the tool-call
> gate, structured output, streaming, middleware hooks,
> dynamic system prompts, tool retry in the tool contract, typed
> model refusals, error codes, and the agent manifest.
> What is being measured next: whether plain Kotlin coroutines
> already express multi-agent orchestration, and how few decisions
> the common scenario needs. See Roadmap.
>
> Kait is an independent project, not affiliated with LangChain.

## Why Kait?

Kait is for Kotlin developers who want AI ability inside their
backend without adopting a whole new programming model:

- **Kotlin-native.** `suspend` hooks (one async form, not sync/async
  twins), `Flow` streaming, immutable state, `@Serializable` data
  classes for tool inputs and structured outputs.
- **Lightweight.** The core depends only on coroutines and
  kotlinx.serialization. Providers and integrations are separate
  modules — you only pull in what you use.
- **Framework-agnostic core, Ktor-first integration.** Use Kait from
  any JVM backend, or install the `kait-ktor` plugin for ready-made
  JSON and SSE agent endpoints with auth-namespaced conversation
  history.
- **Testable.** A fake model ships with the toolkit, so your tests
  never need a network connection or an API key.

## Quickstart

Add the OpenAI provider. It speaks Chat Completions by default (OpenAI,
Ollama, vLLM, OpenRouter, and other OpenAI-compatible endpoints) and
the OpenAI Responses API when you opt in with `api = OpenAiApi.Responses`
— use that when a key or organisation policy grants only the Responses
API (`401 Missing scopes: model.request` on Chat Completions is the
tell). Responses requests send `store = false` by default; Kait owns
the history. `baseUrl` is the API root including its version path,
such as `http://localhost:11434/v1` for Ollama (default
`https://api.openai.com/v1`); Kait appends `/chat/completions` or `/responses`.

```kotlin
dependencies {
    implementation("io.github.ryvn-dev:kait-openai:0.1.0-alpha.1")
    // Optional: guardrails, tool timeouts and output limits, listeners, summarization
    implementation("io.github.ryvn-dev:kait-middleware:0.1.0-alpha.1")
}
```

Create an agent:

```kotlin
import dev.ryvn.kait.createAgent
import dev.ryvn.kait.openai.openAi

val agent = createAgent {
    model = openAi(
        apiKey = System.getenv("OPENAI_API_KEY"),
        model = "gpt-6-luna",
    )
    systemPrompt = "You are a helpful assistant."
}

suspend fun main() {
    val result = agent.invoke("Explain coroutines in one sentence.")
    println(result.text)
}
```

Stream tokens and tool events as they happen:

```kotlin
agent.stream("Write a haiku about Kotlin.").collect { event ->
    when (event) {
        is AgentEvent.Token -> print(event.text)
        is AgentEvent.ToolStarted -> println("\n[calling ${event.name}]")
        is AgentEvent.Completed -> println("\n[done: ${event.usage}]")
        else -> Unit
    }
}
```

Production-safe defaults are on, visible, and each overridable in
one line in the builder:

| Setting | Default | Override |
|---|---|---|
| `maxSteps` (model-call rounds per run) | 8 | `maxSteps = 20` |
| `timeout` (whole invoke, incl. structured repair) | 120 seconds | `timeout = 30.seconds`, or `null` to disable |
| `retries` (429 / 5xx / network, jittered backoff) | 3 | `retries = 0` to disable |
| `maxParallelTools` (tool calls per step, order preserved) | 8 | `maxParallelTools = 1` for sequential |
| `structuredRepairAttempts` (in-loop JSON repair turns) | 1 | `structuredRepairAttempts = 0` to disable |
| `maxReasks` (answers `afterModel` may reject per run) | 2 | `maxReasks = 0` to disable |
| `streamOnlyAcceptedText` (hold stream text until `afterModel` accepts it) | `false` | `streamOnlyAcceptedText = true` |
| `cleanupTimeout` (total `afterAgent` cleanup bound) | 10 seconds | `cleanupTimeout = null` to disable |
| `maxProviderAttempts` (provider requests per run, retries included) | 64 | `maxProviderAttempts = 16` |
| `modelCallTimeout` (each provider request, retries included) | none | `modelCallTimeout = 20.seconds` |

Tool errors are fed back to the model instead of failing the request
(set `throwOnToolError = true` to change that). That includes
malformed tool-argument JSON from the provider: the tool is never
executed with invented input; the model receives an error result and
can call again with valid arguments.

If the provider truncates output (`finishReason = Length`), plain
`invoke` returns the partial text with `result.finishReason ==
FinishReason.Length` — check it before treating the text as complete.
A tool call truncated mid-flight is not executed; the model gets an
error result instead.

Collecting a stream starts one run; collect it once — a second
collection runs the agent (and its tools) again. Tool events carry
the provider call `id` so parallel calls of one tool can be paired.
Per-thread serialization is per agent instance: two agent instances
(in one process or on two replicas) serving one thread can overwrite
each other, so route a thread to one agent instance or accept
last-write-wins until checkpoint versioning lands.

Streaming failure contract: `agent.stream(...)` throws a typed
`KaitException` (for example `ProviderException`, or
`KaitTimeoutException` when the invoke timeout fires) from the flow
if the provider fails, including mid-stream and on a stream that
ends before its terminal marker; `AgentEvent.Completed` is emitted
only on success, and its `finishReason` may be `Length` for
truncated output. Retries never replay a streaming model call after
the first chunk has been emitted — tokens already delivered cannot
be retracted, so a mid-stream failure surfaces instead of
duplicating text. With `streamOnlyAcceptedText = true` no `Token`
has been emitted while text is held for `afterModel`, so a
mid-stream failure can still retry and only the accepted text is
sent. Exceptions thrown by your collector propagate
as-is and are not retried. Tool errors are `ToolFinished` events
with `isError = true`, not throws, unless `throwOnToolError` is
set. Cancelling the collecting coroutine (for example on client
disconnect) cancels the model stream and any running tools;
`afterAgent` hooks still run to completion for cleanup, so keep
them fast. The default provider HTTP client sets no engine request
timeout, so the invoke `timeout` above is the governing deadline;
an injected client's own timeouts are yours to configure.

### What a call returns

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

### Time limits and retries

| | Behaviour |
|---|---|
| `timeout` | One deadline for the whole run, from waiting for a busy `conversationId` to saving history: every model call, retry, tool, and structured repair. On expiry the run throws `KaitTimeoutException`; `afterAgent` cleanup still runs first, so the call can return up to `cleanupTimeout` later. |
| Retried errors | `RateLimitException` (429; waits `Retry-After`, at most 60 s) and `ProviderException` with a 5xx status or none (network failure, unreadable response). Never other 4xx, cancellation, or a stream after its first `Token` (held text under `streamOnlyAcceptedText` can still retry). |
| Count | `retries = 3` means up to 4 provider requests per model call, backoff from 200 ms doubling to at most 5 s, jittered. `maxProviderAttempts` caps requests per run; `summarizationMiddleware` requests are not counted. |
| Position | The built-in retry is the innermost `wrapModelCall`: your hooks, `modelCallLimitMiddleware`, and `listenerMiddleware` (one record) see one model call however many requests it took. `use(retryMiddleware(...))` replaces it, at the position you register it. Only a retry middleware registered directly replaces it: one wrapped inside your own middleware adds a second retry around the built-in one, so set `retries = 0` then. |
| Your own retry loop | Set `retries = 0`, or each attempt of your loop makes up to `retries + 1` provider requests. |

```kotlin
val agent = createAgent {
    model = openAi(apiKey = System.getenv("OPENAI_API_KEY"), model = "gpt-6-luna")
    timeout = 60.seconds
    modelCallTimeout = 20.seconds
}
```

`modelCallTimeout` bounds each provider request. On a stream it
bounds the wait for the provider's next chunk, not the time your
collector spends on each event, so a slow client cannot fail a fast
provider. A request that runs over is retried like a network failure;
when the retries run out the run throws `KaitTimeoutException` with
`perModelCall = true`. `timeout` still bounds the whole run. If you
bound a call yourself, inside `wrapModelCall` or inside your own
`ChatModel` implementation, use `withTimeoutOrNull` and throw your own
exception, not `withTimeout`: `TimeoutCancellationException` is a
`CancellationException`, so it is not retried, `invoke` ends as a
cancellation, and the Ktor routes skip their error mapping.

`summarizationMiddleware` sends its summary request outside the
agent's model-call chain: the agent's `modelCallTimeout`, `retries`,
and `maxProviderAttempts` do not apply to it, and `providerAttempts`
does not count it. Only `timeout` bounds it unless you pass the
middleware its own `modelCallTimeout`.

## Tools

The JSON schema is generated from your data class — you never write it by
hand:

```kotlin
@Serializable
data class WeatherInput(val city: String)

val agent = createAgent {
    model = openAi(apiKey = System.getenv("OPENAI_API_KEY"), model = "gpt-6-luna")
    systemPrompt = "You are a helpful assistant."

    tools {
        readTool<WeatherInput>("get_weather", "Get the current weather for a city") { input ->
            weatherService.current(input.city)
        }
    }
}

val result = agent.invoke("What's the weather in Taipei?")
// Kait calls get_weather, feeds the result back to the model,
// and returns the final answer.
```

`readTool<...>` registrations are read tools: quiet by default, no
ceremony. A tool that modifies external state is a `writeTool`, and
its `allow` check is a required parameter with no default, so a
write tool without a check does not compile:

```kotlin
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.createAgent
import dev.ryvn.kait.openai.openAi
import kotlinx.serialization.Serializable

@Serializable
data class CreateOrder(val storeId: String, val requestId: String)

data class Caller(val canOrder: Boolean)

class Orders {
    fun createOnce(order: CreateOrder, key: String): String =
        "created ${order.requestId} ($key)"
}

val orders = Orders()

val agent = createAgent<Caller> {
    model = openAi(apiKey = System.getenv("OPENAI_API_KEY"), model = "gpt-6-luna")
    tools {
        writeTool<CreateOrder>(
            "purchase.create", "Create a purchase order",
            allow = { input, caller ->
                if (caller.canOrder && input.requestId.isNotBlank()) {
                    ToolDecision.Allow
                } else {
                    ToolDecision.Deny("caller may not create orders")
                }
            },
            idempotencyKey = { input, _ -> input.requestId },
        ) { input, _, key -> orders.createOnce(input, key) }
    }
}
```

The tool's own `allow` runs first, then each agent-wide
`restrictTools(name) { request, context -> ToolDecision }` rule in
registration order, all in the core gate before any `wrapToolCall`
middleware. The first `Deny` stops the call; a throwing check
denies. A denial never executes the write: the model sees
`Error: tool call denied: <reason>`, or `ToolDeniedException`
(`KAIT-E114`, outcome `RunOutcome.Rejected`) is thrown when
`throwOnToolError = true`. `allow` may suspend, for example to ask
a person, bounded by the run timeout; this is not pause and
resume. The declared idempotency key is computed at the gate,
replaces the default `runId:callId` key on
`ToolCallRequest.idempotencyKey`, and is handed to the handler as
its third parameter, so your repository can deduplicate retries of
the same logical write. Core does not dedupe execution itself, and
the default key changes on a rerun; stability comes from your
declared key being deterministic for the same logical call.

Every `KaitException` carries a stable diagnostic `code`:
`KAIT-E1xx` runtime, `KAIT-E2xx` configuration/registration,
`KAIT-E3xx` provider (full table in DESIGN.md). And
`agent.manifestJson()` returns a versioned, machine-readable
agent manifest (experimental, opt-in) — tools with `writes`/`allow`
presence and restriction names,
middleware, provider kind, and limits — so coding agents and
tooling can inspect what an agent may do without reading its code.

## Advanced: middleware hooks

Most applications never need this chapter. When cross-cutting
behaviour does not fit in ordinary Kotlin around the agent,
middleware hooks into every step of the agent loop as plain
suspend lambdas:

```kotlin
val agent = createAgent {
    model = openAi(apiKey = System.getenv("OPENAI_API_KEY"), model = "gpt-6-luna")
    systemPrompt = "You are a helpful assistant."
    tools { /* ... */ }

    middleware {
        // Once per run, before the loop starts.
        beforeAgent { state ->
            state.copy(messages = state.messages.takeLast(20)
                .dropWhile { it is Message.ToolResult })
        }

        // Before every model call. Return the (possibly updated) state.
        beforeModel { state ->
            logger.info("step ${state.step}, ${state.messages.size} messages")
            state
        }

        // Around every model call. Swap models, retry, fall back, cache.
        wrapModelCall { request, handler ->
            handler(request.copy(model = if (request.step == 0) strongModel else cheapModel))
        }

        // Around every tool execution. Audit, time out, redact.
        wrapToolCall { request, handler ->
            auditLog.record(request.name, request.arguments)
            handler(request)
        }

        // After every model response.
        afterModel { state -> state }

        // Once per run, after the loop ends.
        afterAgent { state ->
            metrics.record(state.usage)
            state
        }
    }
}
```

Ordering follows the convention you would expect: `before*` hooks run in
registration order, `after*` hooks in reverse, and `wrap*` hooks nest with
the first registered outermost.

Usage accounting follows what the run actually spent. Every provider
response behind a `wrapModelCall` counts, however many times the wrapper
calls its handler, and usage a wrapper adds to the response it returns
(for its own side call, say) counts too: per field, the run is charged
the larger of the provider total and the returned usage, so a wrapper
cannot hide provider tokens by returning less. A cached response returned
without calling the handler is charged exactly the usage it carries, so
return `usage = null` (or `Usage()`) for a cache hit that should cost
nothing.

For reusable middleware, implement the `AgentMiddleware` interface instead —
every hook has a no-op default, so you override only what you need:

```kotlin
class AuditMiddleware : AgentMiddleware<Unit> {
    override suspend fun wrapModelCall(
        request: ModelRequest,
        context: Unit,
        handler: suspend (ModelRequest) -> ModelResponse,
    ): ModelResponse {
        val started = System.nanoTime()
        val response = handler(request)
        metrics.recordModelCall(System.nanoTime() - started, response.usage)
        return response
    }
}
```

Lower-level types a reusable middleware may meet:

- A middleware contributes tools by overriding `tools`; build the
  list with `ToolsBuilder<C>().apply { readTool<...>(...) }.build()`,
  or `add(tool)` an already built `Tool`.
- `ToolCallRequest` (`call`, `tool`, `runId`, `name`, `arguments`,
  `idempotencyKey`) is what `wrapToolCall` receives. Pass it to
  `handler` unchanged: a changed copy fails the run with `KAIT-E119`,
  because the gate approved the original.
- `currentCoroutineContext()[KaitRun]` is the per-run scope: `id`, a
  mutable `attributes` map shared by every middleware in the run, and
  `counter(name)`. Prefix your keys so they cannot collide with
  another middleware's.
- `ToolSpec` (`name`, `description`, `parameters` JSON schema) is how
  a tool appears in `ModelRequest.tools`; `GuardrailStage` (`Input`,
  `Output`) is `GuardrailTripwireException.stage`;
  `CleanupTimeoutException` (`KAIT-E107`) is thrown when `afterAgent`
  cleanup runs past `cleanupTimeout`.
- `RetryMiddleware`, `ModelCallLimitMiddleware`, and
  `ToolCallLimitMiddleware` are the classes behind the factories
  below; use the factories.

Built-in middleware ships as factory functions, each tied to a
production need: `retryMiddleware()` (429/5xx/network retries with
jittered backoff — already on by default via `retries`; never
replays a stream after its first `Token`),
`modelCallLimitMiddleware(limit)` (cost guardrail; counts every
logical model call per run; built-in retries repeat
only the provider call inside it, capped by `maxProviderAttempts`), and
`toolCallLimitMiddleware(limit)` (runaway-loop guardrail; counted
per run, so one shared instance is safe across concurrent
requests). Register them with `middleware { use(retryMiddleware()) }`.
Budgets, guardrails, tool limits, write checks, listeners, and
summarization are covered in [Production middleware](#production-middleware).

State returned by hooks is honored: an `afterModel` hook that
rewrites the assistant message controls the result text and which
tool calls execute (removing tool calls blocks them, with no orphan
tool results), and an `afterAgent` replacement is what `invoke`
returns, `Completed` carries, and history saves.

To reject an answer and ask the model again, call `reask` inside
`afterModel` (experimental, opt-in; see [API stability](#api-stability)). The rejected answer never becomes part of the
conversation: it is not returned or saved, and its tool calls never
run. Each re-ask costs a step and counts in usage; after
`maxReasks` (default 2) rejections the run fails with
`AnswerRejectedException` (`KAIT-E121`).

```kotlin
middleware {
    afterModel { state ->
        val answer = state.messages.lastOrNull() as? Message.Assistant
        if (answer != null && answer.text.length > 600) {
            reask("Answer in at most three sentences.")
        }
        state
    }
}
```

One caveat: by default streamed `Token` events are delivered
before `afterModel` runs, so a hook cannot retract them, and a
`reask` on a stream fails (`KAIT-E122`). Set
`streamOnlyAcceptedText = true` and each answer's text is sent
only after `afterModel` accepted it, as the hooks left it; tool
events stay live. An `afterAgent` rewrite is never streamed:
`Completed` and saved history carry it, but tokens already sent
do not, so redact in `afterModel`, not `afterAgent`. The trade is latency: text arrives when the
answer is complete instead of word by word.

Things that surprise:

- Tokens reach the client before `wrapModelCall` and `afterModel` see
  the response, unless `streamOnlyAcceptedText = true` (above).
- Appending a user message in `afterModel` without `reask` fails
  (`KAIT-E122`): it would never be answered. A removed answer ends
  the run with `""`.
- A middleware wrapping another must forward its `tools`, read once at
  build time; a tool not forwarded is silently missing.
- A `Deny` from `allow` or `restrictTools` does not pause the run: the
  model gets an error result and continues (`ToolDeniedException` with
  `throwOnToolError = true`).
- On `Agent<C>` the second positional `invoke` argument is the context:
  with `C = String`, `invoke(message, "conv-1")` uses no conversation.
- A route you write yourself must namespace `conversationId` under the
  authenticated principal with `conversationIdFor(principalId, conversationId)`,
  as `kaitAgent` does ([Writing your own route](#writing-your-own-route)).

## Production middleware

The guardrails a production chatbot needs ship as more factory
functions. Each one is ordinary middleware: register it with
`use(...)`, combine as many as you need, and share one instance
across requests — per-run state lives in the run, never on the
instance.

`budgetMiddleware` is in `kait-core`. The
others are written against the public API and live in the optional
`kait-middleware` artifact (same `dev.ryvn.kait` package, so imports
do not change); add
`implementation("io.github.ryvn-dev:kait-middleware:0.1.0-alpha.1")`
to use them. Their exceptions, `GuardrailTripwireException` and
`ToolTimeoutException`, stay in `kait-core`.

| Factory | Module | Default | On a hit |
|---|---|---|---|
| `budgetMiddleware(maxTokens, maxCost, pricing)` | `kait-core` | no default; pass a limit | `BudgetExceededException` |
| `inputGuardrailMiddleware(name) { text -> }` | `kait-middleware` | — | `GuardrailTripwireException` before any model call |
| `outputGuardrailMiddleware(name) { text -> }` | `kait-middleware` | — | `GuardrailTripwireException` |
| `toolTimeoutMiddleware(timeout, perTool)` | `kait-middleware` | `onTimeout = ErrorResult` | error result the model sees, or `ToolTimeoutException` |
| `toolOutputLimitMiddleware(maxChars, perTool)` | `kait-middleware` | `onOverflow = Truncate` | truncated text with a notice, or an error result |
| `listenerMiddleware(listener)` | `kait-middleware` | — | observes only |
| `summarizationMiddleware(model, triggerTokens)` | `kait-middleware` | `keepMessages = 20`, `retries = 2`, `modelCallTimeout = null` | older history replaced by one summary |

### Cost and content guardrails

```kotlin
val agent = createAgent {
    model = openAi(apiKey = System.getenv("OPENAI_API_KEY"), model = "gpt-6-luna")
    systemPrompt = "You are a helpful assistant."

    middleware {
        use(budgetMiddleware(
            maxTokens = 50_000,
            maxCost = 0.25,
            pricing = TokenPricing(inputPerMillionTokens = 0.15, outputPerMillionTokens = 0.60),
        ))
        use(inputGuardrailMiddleware("no-credentials") { text ->
            if ("password" in text.lowercase()) GuardrailResult.Tripwire("message contains a credential")
            else GuardrailResult.Pass
        })
        use(outputGuardrailMiddleware("no-internal-hosts") { text ->
            if ("corp.internal" in text) GuardrailResult.Tripwire("answer names an internal host")
            else GuardrailResult.Pass
        })
    }
}
```

`budgetMiddleware` counts the run's usage against `maxTokens`,
`maxCost` (priced by `TokenPricing`), or both. The budget is a soft
ceiling: it is checked before each model call and before tools run,
so the call that crosses the limit completes and a run can overshoot
by one model call. A final answer that crosses the limit is still
returned. When a provider reports no usage, the call is estimated
with `TokenEstimator.Approximate` (about four characters per token).

To cap a strategy that composes several invokes, wrap it in
`withBudget(maxTokens = ..., maxCost = ..., pricing = ...) { ... }`:
every invoke inside, including parallel children and nested scopes,
charges one shared meter (nested limits both apply). It is the same
soft ceiling — checked before each provider call, charged after, so
calls already in flight can overshoot — and it composes with
per-invoke `budgetMiddleware` limits; either can stop the work.

The input guardrail checks the latest user message once, before the
first model call; a tripwire throws and saves nothing to history.
The output guardrail checks every final answer (responses that call
tools are skipped) and is never retried. Under `invoke` a blocked
answer is never returned. Under `stream()` the check runs after the
response is complete, so its tokens were already delivered: the
flow then throws instead of emitting `Completed`. If a client must
never see blocked text, set `streamOnlyAcceptedText = true`: text is
held until the check passes, so a blocked answer sends no `Token`.
Exception messages name the
guardrail and your reason, never the checked text.

### Tool timeouts, output limits, and write checks

```kotlin
val agent = createAgent {
    model = openAi(apiKey = System.getenv("OPENAI_API_KEY"), model = "gpt-6-luna")
    tools {
        readTool<OrderQuery>("search_orders", "Search a customer's orders") { input, _ ->
            orders.search(input.customerId)
        }
        writeTool<RefundInput>(
            "issue_refund",
            "Refund an order",
            allow = { input, _ ->
                if (refundPolicy.allows(input)) ToolDecision.Allow
                else ToolDecision.Deny("refunds over the limit need a human")
            },
        ) { input, _ -> payments.refund(input.orderId) }
    }

    middleware {
        use(toolTimeoutMiddleware(10.seconds, perTool = mapOf("search_orders" to 30.seconds)))
        use(toolOutputLimitMiddleware(maxChars = 8_000))
    }
}
```

These limits act at the tool boundary. A timed-out tool is
cancelled and the model receives an error result it can react to
(`onTimeout = ToolTimeoutBehavior.Throw` fails the run with
`ToolTimeoutException` instead); cancellation is cooperative, so
blocking code must be interruptible, and side effects that already
happened are not undone. The run `timeout` still bounds the whole
invoke and surfaces as `KaitTimeoutException`. The output limit
trims the result the model sees after the tool returns, with a
notice asking for a narrower request; it does not bound what the
tool fetches, and `onOverflow = ToolOutputOverflow.ErrorResult`
replaces oversized output with an error result.

Middleware does not decide whether a tool call may run.
A `writeTool` must pass `allow`, which receives the decoded input
and the run context and returns `ToolDecision.Allow` or
`ToolDecision.Deny(reason)`. A rule for every tool goes on the
agent: `restrictTools("name") { request, context -> ToolDecision.Allow }`.
Both run in the core gate before any `wrapToolCall` middleware: the
tool's own `allow` first, then each `restrictTools` rule in
registration order, and the first `Deny` stops the call. A denied
call never runs, never reaches the middleware chain (a caching
middleware cannot answer it, and `toolCallLimitMiddleware` does not
count it), and the model sees `Error: tool call denied: <reason>`;
with `throwOnToolError = true` the run fails with
`ToolDeniedException` instead. An `allow` or rule that throws
denies the call. `allow` is a `suspend` function, so it can ask a
person and wait for the answer; the wait counts against the run
`timeout` (120 seconds by default). A run cannot be paused, stored,
and continued later. Side-effecting tools can dedupe retried runs on
`ToolCallRequest.idempotencyKey`.

### Run observability

```kotlin
class MetricsListener : AgentListener<Unit> {
    override suspend fun onModelCall(call: ModelCallRecord, context: Unit) {
        metrics.recordModelCall(call.duration, call.usage, failed = call.error != null)
    }

    override suspend fun onToolCall(call: ToolCallRecord, context: Unit) {
        metrics.recordToolCall(call.name, call.duration, call.isError)
    }

    override suspend fun onRunEnd(run: RunSummary, context: Unit) {
        metrics.recordRun(run.steps, run.usage)
    }
}

val agent = createAgent {
    model = openAi(apiKey = System.getenv("OPENAI_API_KEY"), model = "gpt-6-luna")
    middleware { use(listenerMiddleware(MetricsListener())) }
}
```

`AgentListener` has four no-op callbacks: `onRunStart`,
`onModelCall`, `onToolCall`, and `onRunEnd`, which also runs when the
run fails; `RunSummary.end` is `RunEnd.Completed`, `Failed(error)`,
or `Cancelled`. Middleware `afterAgent { state, end, context -> ... }` sees
the same `RunEnd`; state replacements are adopted only on completion. Each model call is recorded once, with its duration, usage,
and error. The built-in retries run inside that call: an attempt that
fails and is retried successfully is not recorded on its own;
`call.attempts` counts the provider attempts behind the call
(retries and the final attempt included), and the duration covers
every attempt. Listeners observe
only. Callbacks run inline, so keep them fast; a listener failure
never changes the run (it goes to `onListenerError`, and on a failed
call it is also attached to the original error as suppressed) unless
you pass `onListenerFailure = ListenerFailureBehavior.Throw` for a
mandatory audit sink. Cancellation always propagates and is not
recorded as a failed model or tool call; `onRunEnd` still reports
`RunEnd.Cancelled`.

### Long conversations

```kotlin
val summarizer = openAi(apiKey = System.getenv("OPENAI_API_KEY"), model = "gpt-6-luna")

val agent = createAgent {
    model = openAi(apiKey = System.getenv("OPENAI_API_KEY"), model = "gpt-6-luna")
    checkpointer = InMemoryCheckpointer()
    middleware {
        use(summarizationMiddleware(summarizer, triggerTokens = 60_000))
    }
}
```

Before each model call, if the estimated history reaches
`triggerTokens`, older messages are replaced by one summary and at
least the last `keepMessages` (default 20) are kept, starting at a user
message so tool calls stay paired with their results. The summary
comes from the model you pass explicitly; it is never streamed as
tokens, its usage is added to the run, and the compacted history is
what the checkpointer saves. A summary call that fails fails the run
and leaves stored history untouched. The summary call has its own
`retries` (default 2) and `modelCallTimeout` (default `null`: only
the run `timeout` bounds it); an attempt over `modelCallTimeout` is
retried, then the run throws `KaitTimeoutException` with
`perModelCall = true`. If the kept messages alone are
still over the trigger, the run does not compact again while it
stays over; it compacts again once history drops under and grows
back. Token counts are estimates (`TokenEstimator.Approximate` by
default); pass your own `estimator` for an exact tokenizer.

## Typed per-request context

One agent instance should serve every request. Pass per-run context —
user, tenant, request id — as a typed value instead of closing over
request state in tools and hooks:

```kotlin
data class RequestContext(val userId: String, val tenantId: String)

val agent = createAgent<RequestContext> {
    model = openAi(apiKey = System.getenv("OPENAI_API_KEY"), model = "gpt-6-luna")
    tools {
        readTool<AccountInput>("lookup_account", "Look up an account") { input, context ->
            accounts.find(input.accountId, tenantId = context.tenantId)
        }
    }
    middleware {
        beforeAgent { state, context ->
            audit.log(context.userId, state.messages.size)
            state
        }
    }
}

// In a Ktor handler, per request:
val result = agent.invoke(message, conversationId = sessionId, context = RequestContext(userId, tenantId))
```

Context is passed per call, reaches every tool and hook, and is never
stored in agent state or conversation history. Without
`createAgent<Ctx>`, everything works exactly as in the quickstart.

## Structured output

Ask for your data class back, validated:

```kotlin
@Serializable
data class Sentiment(val label: String, val score: Double)

val sentiment = agent.invoke<Sentiment>("Classify: 'Kotlin makes me happy'")
println(sentiment.label) // "positive"
```

The JSON schema is sent natively (`response_format` on Chat
Completions, `text.format` on Responses) and also described in the
prompt; if an endpoint rejects the native format with a 400, Kait
retries once with the prompt schema only. If the reply cannot be
used, Kait feeds the reason back as a correction turn
inside the same run (`structuredRepairAttempts`, default 1), then
throws `StructuredOutputException`. Repair never re-executes
tools (the repair turn offers none), shares the invoke `timeout`
and same-`conversationId` lock, and the bad reply plus correction turn
are stripped before history is saved — checkpoint history holds
one clean turn. Non-object root schemas skip the native format
and use the prompt schema only; `structuredOutputStrict = false`
on `openAi(...)` turns strict mode off for compatible endpoints.
Validation has three layers — JSON syntax, schema, and your domain
rules (the validator below), and domain failures feed the same repair
turn. The JSON object may sit inside prose or a code fence; it is
decoded strictly, so unquoted keys or trailing commas count as a
syntax failure, and unknown keys fail as a schema mismatch. A reply
with several JSON objects (an example next to the answer, say) is
never guessed at: it is a syntax failure and takes a correction turn.
A brace group in trailing prose that is not itself a balanced,
parseable JSON object (`{label, score}`, say) does not count as a
second object.
The correction turn names what went wrong: no JSON object, several
objects, invalid syntax, a schema mismatch, your validator's message, or a
truncated reply. If the provider truncates the reply
(`finishReason = Length`), that also takes a repair turn, and if the
reply is still truncated Kait throws `StructuredOutputException`.
Truncated JSON is never returned as a successful value; raise the
provider max output tokens or shorten the prompt.

| Agent | Overloads |
|---|---|
| `createAgent { }` | `invoke<T>(message: String, conversationId: String? = null, validator: (T) -> String? = { null }): T` |
| `createAgent<C> { }` | `invoke<T>(message, context: C, validator)`, `invoke<T>(message, conversationId: String?, context: C, validator)` |

The validator is a plain (not `suspend`) function called on each
decoded reply: return `null` to accept it, or a message for the
correction turn. A validator that throws counts as a schema failure.

```kotlin
val checked: Sentiment? = try {
    agent.invoke<Sentiment>("Classify: 'Kotlin makes me happy'") { s ->
        if (s.score in 0.0..1.0) null else "score must be between 0 and 1"
    }
} catch (e: StructuredOutputException) {
    println("${e.causeKind} after ${e.attempts} replies: ${e.message}")
    null
}
```

When the repair turns run out, `StructuredOutputException` (`KAIT-E105`)
has `kind = RepairsExhausted`, `attempts` (replies checked), and
`causeKind` for the last reply: `Parse` (no JSON object, several, or invalid JSON),
`Schema` (wrong fields or types), `Domain` (your validator's message, also
in `message`), or `Truncated`. `field` names the failing field or path
when the decoder knows it, and `rawReply` holds the model's last reply
(it is kept out of `message` so logs stay clean). Other failures throw
what plain `invoke` throws. `invoke<T>` returns only `T`;
`invokeStructured<T>(...)` (same arguments) returns
`StructuredResult(value, usage, runId)` when you need the run's usage.

## Conversation memory

Pass a `conversationId` and a checkpointer, and history persists across calls:

```kotlin
val agent = createAgent {
    model = openAi(apiKey = System.getenv("OPENAI_API_KEY"), model = "gpt-6-luna")
    checkpointer = InMemoryCheckpointer()
}

agent.invoke("My name is Ryvn.", conversationId = "user-42")
val result = agent.invoke("What's my name?", conversationId = "user-42") // remembers
```

`InMemoryCheckpointer` bounds memory with `maxMessages` per thread
(default 100, orphan tool results trimmed) and `maxThreads`
(default 1000, least-recently-used eviction).

Concurrent runs on the same `conversationId` are serialized per agent
instance, so history stays coherent — including across a structured
output repair attempt; runs on different threads proceed in
parallel. Waiting for a busy thread counts toward the invoke
`timeout`. If saving history fails after a run completes,
Kait throws `CheckpointException` with the finished answer attached
as `exception.result` instead of silently losing it.

## Ktor integration

```kotlin
dependencies {
    implementation("io.github.ryvn-dev:kait-ktor:0.1.0-alpha.1")
    implementation("io.github.ryvn-dev:kait-openai:0.1.0-alpha.1")
}
```

`kait-ktor` depends on Ktor server core only; your application keeps
its own engine (CIO, Netty, ...) and its own authentication. Install
your `Authentication` provider as usual, then Kait:

```kotlin
import dev.ryvn.kait.InMemoryCheckpointer
import dev.ryvn.kait.createAgent
import dev.ryvn.kait.ktor.Kait
import dev.ryvn.kait.ktor.kaitAgent
import dev.ryvn.kait.openai.openAi
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.routing.routing

fun Application.module() {
    // install(Authentication) { ... } — your existing auth, unchanged
    install(Kait) {
        agent = createAgent {
            model = openAi(apiKey = System.getenv("OPENAI_API_KEY"), model = "gpt-6-luna")
            systemPrompt = "You are a helpful assistant."
            checkpointer = InMemoryCheckpointer()
        }
        principalId = { call -> call.principal<UserIdPrincipal>()?.name }
    }
    routing {
        authenticate {
            kaitAgent("/chat")
        }
    }
}
```

This registers two routes:

- `POST /chat` — JSON in, JSON out:
  `{"message": "...", "conversationId": "support-1"}` →
  `{"text": "...", "finishReason": "STOP", "usage": {"inputTokens": 10, "outputTokens": 5}}`.
  Check `finishReason`: `"LENGTH"` means the answer was truncated.
- `POST /chat/stream` — Server-Sent Events. Event names are `token`
  (`{"text": "..."}`), `tool_started` (`{"id": "call_1", "name": "get_weather", "arguments": null}`),
  `tool_finished` (`{"id": "call_1", "name": "get_weather", "result": null, "isError": false, "outcome": "Completed"}`,
  where `outcome` is `Completed`, `Failed`, `Rejected`, or `Cancelled`),
  `completed` (same shape as the JSON response), and a terminal
  `error` event (below). Tool arguments and results stay on the
  server (`null`) by default; set `exposeToolPayloads = true` in
  `install(Kait)` to send them. `: heartbeat` comment lines are sent every
  15 seconds while waiting (`heartbeatInterval` in `install(Kait)`;
  set it to `null` to disable) so proxies do not kill idle streams.
  Client disconnect cancels the model call and any running tools.

### Conversation ids are not identity

The thread that history is stored under is derived from the
authenticated principal, never from the request body. The client's
`conversationId` only selects a conversation *within* that
principal: two users sending the same `conversationId` get isolated
histories, and guessing another user's `conversationId` reveals
nothing. Omitting `conversationId` uses one default conversation per
principal. This is the IDOR-safe shape: do not key history by a
client-supplied id alone, and do not derive `principalId` from a
request header or body field — return your authenticated principal's
stable id (user id, tenant + user, API-key id), or `null` when
unauthenticated, which returns `401`. Registration fails fast if no
`principalId` resolver is set; `allowAnonymous = true` opts into one
shared anonymous namespace for local single-user apps only.

### Errors

Failures return a structured body, with provider internals kept
server-side:

```json
{"error": {"type": "provider_error", "message": "The model provider request failed. Retry later.", "retryable": true, "code": "KAIT-E301"}}
```

Kait failures are mapped by their `KAIT-E*` code, which the body
carries in `code`. Types: `bad_request` (400), `unauthorized` (401),
`rate_limited` (429), `provider_error` (502), `structured_output`
(502), `timeout` (504), `limit_exceeded` (422), `budget_exceeded`,
`guardrail_tripwire`, `model_refusal`, `answer_rejected` (422),
`tool_denied` (403),
`tool_timeout` (504), `tool_error`, `checkpoint_failed`,
`configuration_error`, `kait_error`, and `internal_error` (500). On the stream route the same body
arrives as the terminal `error` event instead of `completed`, since
the `200` and earlier tokens are already sent. Request-size and
rate limits stay with your application (Ktor plugins or your
gateway), as do CORS and TLS.

### Typed context and multiple agents

For `Agent<C>`, resolve the per-request context from the call:

```kotlin
install(Kait) {
    agentWithContext(agent) { call ->
        ChatContext(userId = call.principal<UserIdPrincipal>()!!.name)
    }
    principalId = { call -> call.principal<UserIdPrincipal>()?.name }
}
```

To serve several agents from one application, pass the agent at the
route instead: `kaitAgent("/support", supportAgent)` or
`kaitAgent("/billing", billingAgent) { call -> context }`. The
installed `principalId` and heartbeat settings apply to every route.
Structured output over HTTP is your own route calling
`agent.invoke<MyType>(message, conversationIdFor(principal, conversationId))`
(below); there is no separate structured-output endpoint in v0.1.

### Writing your own route

Three public helpers (experimental, opt-in; see
[API stability](#api-stability)) give a route you write yourself the
same behaviour as `kaitAgent`, without `install(Kait)`:

- `conversationIdFor(principalId, conversationId)` namespaces the
  client's conversation id (null or blank means `"default"`) under
  the authenticated principal, exactly as the built-in routes do;
  a blank `principalId` is rejected.
- `writeAgentSse(flow, heartbeatInterval = 15.seconds, exposeToolPayloads = false) { chunk -> }`
  writes an `AgentEvent` flow as the same SSE events, `: heartbeat`
  comments, and terminal `error` event; you supply the write.
- `kaitHttpError(error)` returns the status and `KaitErrorResponse`
  the built-in routes send for a failure; unknown failures become a
  `500` with no internal detail.

```kotlin
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.ktor.ChatRequest
import dev.ryvn.kait.ktor.conversationIdFor
import dev.ryvn.kait.ktor.kaitHttpError
import dev.ryvn.kait.ktor.writeAgentSse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.auth.principal
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import io.ktor.utils.io.writeStringUtf8
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class Ticket(val category: String, val urgent: Boolean)

fun Route.supportRoutes(agent: SimpleAgent) {
    post("/support/classify") {
        val user = call.principal<UserIdPrincipal>()?.name
            ?: return@post call.respond(HttpStatusCode.Unauthorized)
        val request = Json.decodeFromString<ChatRequest>(call.receiveText())
        try {
            val ticket = agent.invoke<Ticket>(
                request.message,
                conversationIdFor(user, request.conversationId),
            )
            call.respondText(Json.encodeToString(ticket), ContentType.Application.Json)
        } catch (e: KaitException) {
            val (status, body) = kaitHttpError(e)
            call.respondText(Json.encodeToString(body), ContentType.Application.Json, status)
        }
    }
    post("/support/stream") {
        val user = call.principal<UserIdPrincipal>()?.name
            ?: return@post call.respond(HttpStatusCode.Unauthorized)
        val request = Json.decodeFromString<ChatRequest>(call.receiveText())
        val events = agent.stream(request.message, conversationIdFor(user, request.conversationId))
        call.response.header(HttpHeaders.CacheControl, "no-cache")
        call.respondBytesWriter(ContentType.Text.EventStream) {
            writeAgentSse(events) { chunk ->
                writeStringUtf8(chunk)
                flush()
            }
        }
    }
}
```

Register it inside `authenticate { supportRoutes(agent) }`. On the
stream, a failure after the `200` arrives as the terminal `error`
event, so only the JSON route needs `kaitHttpError`. Request
validation is yours: the built-in routes also reject a blank
`message` and a `conversationId` over 128 characters.

## Testing without an API key

```kotlin
dependencies {
    testImplementation("io.github.ryvn-dev:kait-test:0.1.0-alpha.1")
}
```

```kotlin
import dev.ryvn.kait.test.FakeModel

val agent = createAgent {
    model = FakeModel.scripted("Hello from the fake model.")
}

val result = agent.invoke("Hi")
assertEquals("Hello from the fake model.", result.text)
```

`FakeModel` can also script tool calls, streaming chunks, and errors, so the
full agent loop — middleware included — is testable offline.

## Examples

Five small apps under `examples/`, each one file of application code
plus tests that run on `FakeModel`. With `OPENAI_API_KEY` set they call
a real model; without it they say so and fall back to a fake one.

- [`ktor-chat`](examples/ktor-chat) — a Ktor chat endpoint with one
  tool behind Basic auth, so every user gets their own history.
- [`structured-output`](examples/structured-output) — `invoke<T>()`
  into a data class, and what the caller gets when the output stays invalid.
- [`fake-model-testing`](examples/fake-model-testing) — testing an
  agent offline: tool loop, tool error, provider failure, streaming events.
- [`ktor-streaming-middleware`](examples/ktor-streaming-middleware) —
  an SSE order assistant with a budget, a tool timeout, and a cancel
  tool only admins may run.
- [`react-chat`](examples/react-chat) — a local demo (no login;
  not for deployment) of a ReAct chat API with a frontend: streaming answer, visible model/tool steps,
  run snapshot, and a human approval prompt before a write tool
  executes.

```bash
./gradlew :examples:ktor-chat:run
./gradlew :examples:ktor-chat:test
```

## Live test example

`examples/live-test` runs invoke, streaming, tool calling, and structured
output against a real endpoint:

```bash
OPENAI_API_KEY=... ./gradlew :examples:live-test:run
```

It reads `KAIT_MODEL` (default `gpt-6-luna`), `KAIT_API`
(`chat` by default, or `responses`), `OPENAI_BASE_URL`, and
`HTTPS_PROXY` from the environment. The same probe runs against
either API.

## Coming from LangChain (Python)?

| LangChain (Python) | Kait (Kotlin) |
|---|---|
| `create_agent(model=..., tools=..., system_prompt=...)` | `createAgent { model = ...; tools { ... }; systemPrompt = ... }` |
| `@tool` decorator | `readTool<Input>("name", "description") { ... }` |
| `AgentMiddleware` subclass, sync + async twins | `AgentMiddleware` interface, suspend hooks only |
| `@before_model` etc. decorators | `middleware { beforeModel { ... } }` lambdas |
| state dict patches / `Command` | immutable `AgentState`, return the new state |
| `response_format=` | `agent.invoke<T>(...)` |
| checkpointer + `thread_id` | `checkpointer = ...` + `conversationId` |
| compiles to a LangGraph graph | a plain coroutine loop you can read in one sitting |

## When to use Kait — and when not to

Use Kait when you are building a Kotlin backend (Ktor or any JVM
service) and want an agent loop with tools, middleware, streaming,
and structured output, with minimal dependencies and no framework
lock-in. It fits chatbots, internal copilots, and structured
extraction from LLM replies.

Do not use Kait (yet) when you need: a large catalog of prebuilt
integrations (vector stores, document loaders, chains) — LangChain4j
has far more today; deep Spring integration — Spring AI is built for
that; graph-based multi-agent orchestration or human-in-the-loop
resume — planned, not in v0.1; or a stable 1.0 API — Kait is
pre-release and the API may still change.

| | Kait | LangChain4j | Spring AI | Koog |
|---|---|---|---|---|
| Language style | Kotlin-native DSL, coroutines | Java-first, annotations | Java/Spring idioms | Kotlin, graph DSL |
| Framework coupling | None in core, Ktor-first | None | Spring | None |
| Agent model | `createAgent` + middleware hooks | AI services / agents | ChatClient + advisors | Strategy graphs |

## FAQ

**Is there a LangChain for Kotlin?** Kait is a Kotlin-native
toolkit built on coroutines, `Flow`, and DSLs. It is an
independent project, not affiliated with LangChain.

**How do I build a chatbot with Ktor and an LLM?** Install the
`kait-ktor` plugin (`install(Kait) { agent = ...; principalId = ... }`)
and register `kaitAgent("/chat")` inside your `authenticate` block.
You get a JSON endpoint and an SSE streaming endpoint; conversation
history is namespaced under the authenticated principal, heartbeats
keep proxies from killing idle streams, and client disconnect
cancels the model call and running tools.

**How do I get structured output from an LLM in Kotlin?** Define a
`@Serializable` data class and call `agent.invoke<MyType>(prompt)`.
The JSON schema is generated from the class, sent to providers that
support native structured output, described in the prompt for those
that do not, and the reply is parsed and validated, with one
error-feedback retry.

**Does Kait work with Ollama or other local models?** Yes — the
provider module speaks the OpenAI-compatible Chat Completions API
by default, so Ollama, vLLM, OpenRouter, and similar endpoints work
by setting `baseUrl` to the API root including `/v1`. For OpenAI keys
that grant only the Responses API, pass `api = OpenAiApi.Responses`.
Provider-specific options (for example `reasoningEffort` or arbitrary
`extraBody` fields) live in the provider module and do not leak into
core types. `extraBody` overrides optional fields such as `tool_choice` and
`temperature`; structural fields (`model`, `messages`/`input`,
`tools`, the structured-output format) are reserved and always
written by Kait. Examples default to `gpt-6-luna`; Luna tool calling
on Chat Completions needs `reasoningEffort = "none"`, which the
runnable examples set.

**Is it production-ready?** Not yet: pre-release, API may change
before 1.0. The defaults are production-shaped (bounded steps,
timeout, retries with jittered backoff, parallel tool calls,
cancellation-safe hooks), and the core is reflection-free, but treat
v0.1 as early-adopter software.

**Is Kait designed for coding agents?** Yes — agent experience (AX)
is a design target alongside developer experience: typed context,
typed tools/outputs, middleware contracts with documented authority
tiers, bounded retries and budgets, idempotency keys on tool calls,
offline `FakeModel` tests, diagnostics that name the fix, write
tools that do not compile without an `allow` check, standardized
`KAIT-E*` error codes, and an
experimental agent manifest (`agent.manifestJson()`, opt-in).
Whether weaker coding agents succeed more often with this surface
is being measured, not claimed; see Roadmap.

**How fast is it?** Framework overhead is measured against LangChain
Python and TypeScript with fake models (no API calls) in
`benchmarks/`; the methodology is documented there. Numbers will be
published once they are reproduced on a quiet machine — with a real
model call, provider latency dominates end-to-end time regardless of
framework.

## API stability

Library modules compile with Kotlin `explicitApi()`, so every public
declaration is deliberate. APIs marked `@ExperimentalKaitApi` may
change before 1.0 and require opt-in
(`@OptIn(ExperimentalKaitApi::class)`): the agent manifest
(`manifest()` / `manifestJson()`), re-ask (`reask`, `maxReasks`,
`streamOnlyAcceptedText`), `KaitRun.attributes`, and the Ktor route
helpers (`conversationIdFor`, `writeAgentSse`, `kaitHttpError`).
Everything else is the stable surface; experimental APIs graduate by
removing the annotation in a release note, never silently.

## Modules

| Module | What it is |
|---|---|
| `kait-core` | `createAgent`, middleware hooks, tools, state, checkpointer interface, retry, call limits, budget, write checks |
| `kait-middleware` | Optional middleware: guardrails, tool timeouts and output limits, run listeners, summarization |
| `kait-openai` | OpenAI provider: Chat Completions (Ollama, vLLM, …) and Responses API modes |
| `kait-ktor` | Ktor plugin: JSON + SSE chat routes, auth-namespaced history |
| `kait-test` | `FakeModel` for offline tests |

## Requirements

- JDK 17+
- Kotlin 2.x
- Gradle (Kotlin DSL recommended)

## Roadmap

Shipped: `createAgent`, six middleware hooks, typed read and
write tools, the tool-call gate, structured output, streaming,
dynamic system prompts, tool retry in the tool contract, typed
model refusals, standardized error codes, an experimental
agent manifest, in-memory checkpointer, OpenAI provider
(Chat Completions and Responses), Ktor integration, production
middleware, and a fake model for tests. Pre-release; not yet on
Maven Central.

Being measured before anything else is promised: whether plain
Kotlin coroutines already express multi-agent orchestration
(`experiments/no-dsl-orchestration`), how many decisions the common
Ktor scenario requires, and whether weaker coding agents build
correct agents more often with a Kotlin-native surface than with a
framework DSL. New public concepts wait for those results.

Explicit non-goals for core: RAG catalogs, dozens of providers or
integrations, vector stores, graph designers, hosted UI.

## Contributing

Issues and pull requests are welcome. If you are new, look for issues labeled
`good first issue`.

## License

Apache License 2.0. See [LICENSE](LICENSE).
