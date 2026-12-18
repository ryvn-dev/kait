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
  can move money, delete data, or retry a side effect — then
  authorization, approval, and idempotency become part of
  registration, and a missing policy fails fast with a diagnostic
  that names the fix. Decisions, not knowledge-base articles.
- **Agent Experience (AX) — correctness by construction.** The
  design target is that even the weakest coding agent can build a
  highly customised agent and get it right: one obvious way per
  task, constrained and validated building blocks, standardized
  `KAIT-E*` error codes, a machine-readable capability manifest,
  and examples that compile verbatim. Don't make the agent remember
  what the system can enforce.
- **Thinking-order writing.** You express intent in the order you
  think it — model, tools, prompt, middleware — not in the order a
  graph runtime demands. Execution Model is not Programming Model:
  no nodes, no edges, no state reducers to wire before the first
  answer. If you know LangChain's `create_agent`, you already know
  Kait's shape, rebuilt the Kotlin way.

No annotation-driven wiring, no reflection, no code generation, no
graph runtime, no framework lock-in. The only annotation you write
is `@Serializable` on your own data classes.

> **Status:** pre-release. Kait is under active development, not yet
> published to Maven Central, and the API may change before 1.0.
> Coordinates below show the intended 0.1 artifacts. Feedback is very
> welcome. Shipped today: typed tools and write capabilities, the
> policy gate, structured output, streaming, middleware hooks,
> dynamic system prompts, tool retry in the tool contract, typed
> model refusals, error codes, and the capability manifest.
> Roadmap, not shipped: middleware role typing, `kait doctor`,
> recipes, Nursery, durable execution, AX Bench.
>
> Kait is an independent project, not affiliated with LangChain.

## Why Kait?

The JVM already has capable AI frameworks, but they tend to be
Java-first, Spring-bound, or heavy. Kait is for Kotlin developers
who want an agent in their backend without adopting a whole new
programming model:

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
the history.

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
        model = "gpt-4o-mini",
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
| `cleanupTimeout` (total `afterAgent` cleanup bound) | 10 seconds | `cleanupTimeout = null` to disable |
| `maxProviderAttempts` (provider requests per run, retries included) | 64 | `maxProviderAttempts = 16` |

Tool errors are fed back to the model instead of failing the request
(set `throwOnToolError = true` to change that). That includes
malformed tool-argument JSON from the provider: the tool is never
executed with invented input; the model receives an error result and
can call again with valid arguments.

If the provider truncates output (`finishReason = LENGTH`), plain
`invoke` returns the partial text with `result.finishReason ==
FinishReason.LENGTH` — check it before treating the text as complete.
A tool call truncated mid-flight is not executed; the model gets an
error result instead.

Collecting a stream starts one run; collect it once — a second
collection runs the agent (and its tools) again. Tool events carry
the provider call `id` so parallel calls of one tool can be paired.
Per-thread serialization is per process: two replicas serving one
thread can overwrite each other, so route a thread to one instance
or accept last-write-wins until checkpoint versioning lands.

Streaming failure contract: `agent.stream(...)` throws a typed
`KaitException` (for example `ProviderException`, or
`KaitTimeoutException` when the invoke timeout fires) from the flow
if the provider fails, including mid-stream and on a stream that
ends before its terminal marker; `AgentEvent.Completed` is emitted
only on success, and its `finishReason` may be `LENGTH` for
truncated output. Retries never replay a streaming model call after
the first chunk has been emitted — tokens already delivered cannot
be retracted, so a mid-stream failure surfaces instead of
duplicating text. Exceptions thrown by your collector propagate
as-is and are not retried. Tool errors are `ToolFinished` events
with `isError = true`, not throws, unless `throwOnToolError` is
set. Cancelling the collecting coroutine (for example on client
disconnect) cancels the model stream and any running tools;
`afterAgent` hooks still run to completion for cleanup, so keep
them fast. The default provider HTTP client sets no engine request
timeout, so the invoke `timeout` above is the governing deadline;
an injected client's own timeouts are yours to configure.

## Tools

The JSON schema is generated from your data class — you never write it by
hand:

```kotlin
@Serializable
data class WeatherInput(val city: String)

val agent = createAgent {
    model = openAi(apiKey = System.getenv("OPENAI_API_KEY"), model = "gpt-4o-mini")
    systemPrompt = "You are a helpful assistant."

    tools {
        tool<WeatherInput>("get_weather", "Get the current weather for a city") { input ->
            weatherService.current(input.city)
        }
    }
}

val result = agent.invoke("What's the weather in Taipei?")
// Kait calls get_weather, feeds the result back to the model,
// and returns the final answer.
```

Plain `tool<...>` registrations are read tools: quiet by default, no
policy ceremony. A tool that modifies external state is a **write
capability**, and Kait makes its safety policies part of registration.
A write capability without an authorization policy or an idempotency
declaration fails to register, with a standardized diagnostic code
(`KAIT-E203` / `KAIT-E204`) naming the fix:

```kotlin
import dev.ryvn.kait.Approval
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
    model = openAi(apiKey = System.getenv("OPENAI_API_KEY"), model = "gpt-4o-mini")
    tools {
        capability<CreateOrder>("purchase.create", "Create a purchase order") {
            authorization { input, caller -> caller.canOrder }
            approval = Approval.Required
            approve { input -> input.requestId.isNotBlank() }
            idempotencyKey { input -> input.requestId }
            execute { input, _, key -> orders.createOnce(input, key) }
        }
    }
}
```

Authorization and approval run in the core policy gate before any
`wrapToolCall` middleware and before `execute`; a denial never
executes the write and surfaces as a typed outcome
(`ToolAuthorizationException`, `KAIT-E109`, or
`ToolApprovalDeniedException`, `KAIT-E110`) — fed back to the model as
a tool error, or thrown when `throwOnToolError = true`. The declared
idempotency key is computed at the policy gate (from input and
context: `idempotencyKey { input, context -> ... }`), replaces the
default `runId:callId` key on `ToolCallRequest.idempotencyKey`, and
is handed to `execute { input, context, key -> ... }`, so your
repository can deduplicate retries of the same logical write. Core
does not dedupe execution itself, and the default key changes on a
rerun; stability comes from your declared key being deterministic
for the same logical call. Declaring
`effect = ToolEffect.Read` inside `capability<...>` opts back into
the quiet path for read-only operations.

Every `KaitException` carries a stable diagnostic `code`:
`KAIT-E1xx` runtime, `KAIT-E2xx` configuration/registration,
`KAIT-E3xx` provider (full table in DESIGN.md). And
`agent.manifestJson()` returns a versioned, machine-readable
capability manifest — tools with effect and policy presence,
middleware, provider kind, and limits — so coding agents and
tooling can inspect what an agent may do without reading its code.

## Middleware

Middleware hooks into every step of the agent loop — the same six hooks as
LangChain's `create_agent`, as plain suspend lambdas:

```kotlin
val agent = createAgent {
    model = openAi(apiKey = System.getenv("OPENAI_API_KEY"), model = "gpt-4o-mini")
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

        // Around every tool execution. Approve, audit, retry, redact.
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

Built-in middleware ships as factory functions, each tied to a
production need: `retryMiddleware()` (429/5xx/network retries with
jittered backoff — already on by default via `retries`; never
replays a stream after its first chunk),
`modelCallLimitMiddleware(limit)` (cost guardrail; counts every
model-call attempt, including retries, per run), and
`toolCallLimitMiddleware(limit)` (runaway-loop guardrail; counted
per run, so one shared instance is safe across concurrent
requests). Register them with `middleware { use(retryMiddleware()) }`.
Budgets, guardrails, tool limits, approval, listeners, and
summarization are covered in [Production middleware](#production-middleware).

State returned by hooks is honored: an `afterModel` hook that
rewrites the assistant message controls the result text and which
tool calls execute (removing tool calls blocks them, with no orphan
tool results), and an `afterAgent` replacement is what `invoke`
returns, `Completed` carries, and history saves. One caveat:
streamed `Token` events are already delivered before `afterModel`
runs, so redaction there cannot retract them — redact in
`wrapModelCall` or buffer tokens if the client must never see the
original text.

## Production middleware

The guardrails a production chatbot needs ship as more factory
functions. Each one is ordinary middleware: register it with
`use(...)`, combine as many as you need, and share one instance
across requests — per-run state lives in the run, never on the
instance.

`budgetMiddleware` and `approvalMiddleware` are in `kait-core`. The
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
| `toolTimeoutMiddleware(timeout, perTool)` | `kait-middleware` | `onTimeout = ERROR_RESULT` | error result the model sees, or `ToolTimeoutException` |
| `toolOutputLimitMiddleware(maxChars, perTool)` | `kait-middleware` | `onOverflow = TRUNCATE` | truncated text with a notice, or an error result |
| `approvalMiddleware(appliesTo) { request -> }` | `kait-core` | every tool, `onDeny = ERROR_RESULT` | error result the model sees, or `ToolDeniedException` |
| `listenerMiddleware(listener)` | `kait-middleware` | — | observes only |
| `summarizationMiddleware(model, triggerTokens)` | `kait-middleware` | `keepMessages = 20`, `retries = 2` | older history replaced by one summary |

### Cost and content guardrails

```kotlin
val agent = createAgent {
    model = openAi(apiKey = System.getenv("OPENAI_API_KEY"), model = "gpt-4o-mini")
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

The input guardrail checks the latest user message once, before the
first model call; a tripwire throws and saves nothing to history.
The output guardrail checks every final answer (responses that call
tools are skipped) and is never retried. Under `invoke` a blocked
answer is never returned. Under `stream()` the check runs after the
response is complete, so its tokens were already delivered: the
flow then throws instead of emitting `Completed`. Buffer tokens if a
client must never see blocked text. Exception messages name the
guardrail and your reason, never the checked text.

### Tool timeouts, output limits, and approval

```kotlin
val agent = createAgent {
    model = openAi(apiKey = System.getenv("OPENAI_API_KEY"), model = "gpt-4o-mini")
    tools {
        tool<OrderQuery>("search_orders", "Search a customer's orders") { input ->
            orders.search(input.customerId)
        }
        tool<RefundInput>("issue_refund", "Refund an order") { input ->
            payments.refund(input.orderId)
        }
    }

    middleware {
        use(toolTimeoutMiddleware(10.seconds, perTool = mapOf("search_orders" to 30.seconds)))
        use(toolOutputLimitMiddleware(maxChars = 8_000))
        use(approvalMiddleware(appliesTo = { it.name == "issue_refund" }) { request ->
            if (refundPolicy.allows(request.arguments)) ApprovalDecision.Allow
            else ApprovalDecision.Deny("refunds over the limit need a human")
        })
    }
}
```

These limits act at the tool boundary. A timed-out tool is
cancelled and the model receives an error result it can react to
(`onTimeout = ToolTimeoutBehavior.THROW` fails the run with
`ToolTimeoutException` instead); cancellation is cooperative, so
blocking code must be interruptible, and side effects that already
happened are not undone. The run `timeout` still bounds the whole
invoke and surfaces as `KaitTimeoutException`. The output limit
trims the result the model sees after the tool returns, with a
notice asking for a narrower request; it does not bound what the
tool fetches, and `onOverflow = ToolOutputOverflow.ERROR_RESULT`
replaces oversized output with an error result.

`approvalMiddleware` calls your `decide` function before each
matching tool call; a denied call never runs, and the model sees
the denial as an error result (`onDeny = ApprovalDenyBehavior.THROW`
fails the run with `ToolDeniedException`). Its decision is evaluated
by the core policy gate, not by its position in the middleware
list: capability authorization runs first, so a call it rejects
never reaches your approver, then rules declared with
`policy("name") { request, context -> PolicyDecision.Allow }` and
every `approvalMiddleware`, in order. Any `Deny` wins; a
`PolicyDecision.AwaitApproval` stops the call with
`AwaitingApprovalException` (`KAIT-E116`) and a policy `Deny` with
`PolicyRejectedException` (`KAIT-E115`), fed back as a tool error
unless `throwOnToolError = true`. A rejected call never reaches
`wrapToolCall` middleware, so a caching middleware cannot answer
it. Approval is synchronous:
the run waits for `decide` inside the invoke `timeout`. It is not a
human-in-the-loop pause and resume — a run cannot be suspended,
stored, and continued later. Side-effecting tools can dedupe retried
runs on `ToolCallRequest.idempotencyKey`.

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
    model = openAi(apiKey = System.getenv("OPENAI_API_KEY"), model = "gpt-4o-mini")
    middleware { use(listenerMiddleware(MetricsListener())) }
}
```

`AgentListener` has four no-op callbacks: `onRunStart`,
`onModelCall`, `onToolCall`, and `onRunEnd`, which also runs when the
run fails. With the built-in retries, every model-call attempt is
recorded, failures included, with its duration, usage, and error. Listeners observe
only. Callbacks run inline, so keep them fast; a listener failure
never changes the run (it goes to `onListenerError`, and on a failed
call it is also attached to the original error as suppressed) unless
you pass `onListenerFailure = ListenerFailureBehavior.THROW` for a
mandatory audit sink. Cancellation always propagates.

### Long conversations

```kotlin
val summarizer = openAi(apiKey = System.getenv("OPENAI_API_KEY"), model = "gpt-4o-mini")

val agent = createAgent {
    model = openAi(apiKey = System.getenv("OPENAI_API_KEY"), model = "gpt-4o")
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
and leaves stored history untouched. If the kept messages alone are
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
    model = openAi(apiKey = System.getenv("OPENAI_API_KEY"), model = "gpt-4o-mini")
    tools {
        tool<AccountInput>("lookup_account", "Look up an account") { input, context ->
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
val result = agent.invoke(message, threadId = sessionId, context = RequestContext(userId, tenantId))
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
parsed, Kait feeds the parse error back as a correction turn
inside the same run (`structuredRepairAttempts`, default 1), then
throws `StructuredOutputException`. Repair never re-executes
tools (the repair turn offers none), shares the invoke `timeout`
and same-`threadId` lock, and the bad reply plus correction turn
are stripped before history is saved — checkpoint history holds
one clean turn. Non-object root schemas skip the native format
and use the prompt schema only; `structuredOutputStrict = false`
on `openAi(...)` turns strict mode off for compatible endpoints.
Validation has three layers — JSON syntax, schema, and your domain
rules: pass a validator lambda to `invoke<T>` returning an error
string or `null`, and domain failures feed the same repair turn. If the provider truncates the
reply (`finishReason = LENGTH`), Kait throws
`StructuredOutputException` immediately — truncated JSON is never
returned as a successful value; raise the provider max output
tokens or shorten the prompt.

## Conversation memory

Pass a `threadId` and a checkpointer, and history persists across calls:

```kotlin
val agent = createAgent {
    model = openAi(apiKey = System.getenv("OPENAI_API_KEY"), model = "gpt-4o-mini")
    checkpointer = InMemoryCheckpointer()
}

agent.invoke("My name is Ryvn.", threadId = "user-42")
val result = agent.invoke("What's my name?", threadId = "user-42") // remembers
```

`InMemoryCheckpointer` bounds memory with `maxMessages` per thread
(default 100, orphan tool results trimmed) and `maxThreads`
(default 1000, least-recently-used eviction).

Concurrent runs on the same `threadId` are serialized per agent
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
            model = openAi(apiKey = System.getenv("OPENAI_API_KEY"), model = "gpt-4o-mini")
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
  (`{"text": "..."}`), `tool_started` (`{"name": ..., "arguments": {...}}`),
  `tool_finished` (`{"name": ..., "result": ..., "isError": false, "outcome": "Completed"}`,
  where `outcome` is `Completed`, `Failed`, `Rejected`, or `Cancelled`),
  `completed` (same shape as the JSON response), and a terminal
  `error` event (below). `: heartbeat` comment lines are sent every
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
`guardrail_tripwire`, and `needs_human` (422), `authorization_denied`,
`approval_denied`, `policy_rejected`, and `awaiting_approval` (403),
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
`agent.invoke<MyType>(message, threadId, context)` — derive
`threadId` from the principal the same way; there is no separate
structured-output endpoint in v0.1.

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

Four small apps under `examples/`, each one file of application code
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
| `@tool` decorator | `tool<Input>("name", "description") { ... }` |
| `AgentMiddleware` subclass, sync + async twins | `AgentMiddleware` interface, suspend hooks only |
| `@before_model` etc. decorators | `middleware { beforeModel { ... } }` lambdas |
| state dict patches / `Command` | immutable `AgentState`, return the new state |
| `response_format=` | `agent.invoke<T>(...)` |
| checkpointer + `thread_id` | `checkpointer = ...` + `threadId` |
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
| Status (Dec 2026) | Pre-release, v0.1 in development | Mature, large ecosystem | Mature within Spring | JetBrains; new features paused per JetBrains' 2026 announcement |

## FAQ

**Is there a LangChain for Kotlin?** LangChain4j targets the JVM with
a Java-style API. Kait is a Kotlin-native toolkit modeled on
LangChain Python's `create_agent` + middleware design, rebuilt with
coroutines, `Flow`, and DSLs. It is an independent project, not
affiliated with LangChain.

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
by setting `baseUrl`. For OpenAI keys that grant only the Responses
API, pass `api = OpenAiApi.Responses`. Provider-specific options
(for example `reasoningEffort` or arbitrary `extraBody` fields)
live in the provider module and do not leak into core types.
`extraBody` overrides optional fields such as `tool_choice` and
`temperature`; structural fields (`model`, `messages`/`input`,
`tools`, the structured-output format) are reserved and always
written by Kait.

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
capabilities that cannot register without authorization and
idempotency policies, standardized `KAIT-E*` error codes, and a
versioned capability manifest (`agent.manifestJson()`). The 2027
roadmap extends this with a `kait doctor` contract checker,
verifiable recipes, and a public AX Bench measuring coding-agent
success — proposals, not yet shipped; see Roadmap.

**How fast is it?** Framework overhead is measured against LangChain
Python and TypeScript with fake models (no API calls) in
`benchmarks/`; the methodology is documented there. Numbers will be
published once they are reproduced on a quiet machine — with a real
model call, provider latency dominates end-to-end time regardless of
framework.

## Modules

| Module | What it is |
|---|---|
| `kait-core` | `createAgent`, middleware hooks, tools, state, checkpointer interface, retry, call limits, budget, approval |
| `kait-middleware` | Optional middleware: guardrails, tool timeouts and output limits, run listeners, summarization |
| `kait-openai` | OpenAI provider: Chat Completions (Ollama, vLLM, …) and Responses API modes |
| `kait-ktor` | Ktor plugin: JSON + SSE chat routes, auth-namespaced history |
| `kait-test` | `FakeModel` for offline tests |

## Requirements

- JDK 17+
- Kotlin 2.x
- Gradle (Kotlin DSL recommended)

## Roadmap

Direction: correctness by construction, simplicity by default —
predictable, diagnosable, recoverable agent systems for Kotlin
developers and coding agents, without feature-parity bloat. New
capabilities ship as opt-in modules and earn public-API promotion
on evidence.

- **0.1** — `createAgent`, six middleware hooks, tools, structured output,
  in-memory checkpointer, OpenAI provider (Chat Completions and
  Responses), Ktor integration, production middleware, fake model for
  tests. Alpha on Maven Central first, then 0.1.0.
- **2027 Q1 — Minimal correct runtime.** Shipped so far: write
  capabilities with required authorization/idempotency, standardized
  error codes, versioned capability manifest. Next: middleware role
  separation (Observer/Transformer/Interceptor over the six hooks,
  safety invariants core-enforced), run/retry/cancellation contract
  audit, `kait doctor` v1, installable alpha then 0.1.0. Acceptance:
  doctor measurably raises coding-agent repair rate on a fixed task
  set; weakest-tier success is the headline metric.
- **2027 Q2 — Feature system and persistence ecosystem.** Formal
  feature contract (retry, fallback, redaction, approval);
  four-state persistence (run, conversation, long-term memory,
  execution journal) with adapter guarantee declarations and startup
  compatibility validation; sealed tool retry policies; MCP
  interoperability (Kotlin-native first, no integration catalog).
- **2027 Q3 — Nursery (opt-in).** Coroutine-native agent interaction:
  typed messages/artifacts, structured concurrency, shared budget
  metering, context isolation. Ships only if it adds semantics
  beyond raw coroutines; durable workflow stays a separate module.
- **2027 Q4 — AX Bench and ecosystem.** Public reproducible benchmark
  across coding-agent capability tiers, including a Change Impact
  Test: evolve a built agent (retry, provider swap, persistence
  switch, approval tool) and measure patch locality and breakage.
- **1.0** — API freeze, documentation site, stable release on Maven Central.

Explicit non-goals for core: RAG catalogs, dozens of providers or
integrations, vector stores, graph designers, hosted UI. Guiding
principles: don't make the agent remember what the system can
enforce; a local change should have a local, predictable effect.

## Contributing

Issues and pull requests are welcome. If you are new, look for issues labeled
`good first issue`.

## License

Apache License 2.0. See [LICENSE](LICENSE).
