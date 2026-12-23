# Limits, retries and middleware

What a running agent needs beyond a first working one: the full retry
and timeout contract, custom middleware hooks, the built-in budgets,
guardrails, tool limits, listeners, and summarization, and what a call
returns. The
[quickstart](quickstart.md) and the [guides](README.md#guides) cover getting started.

## Time limits and retries

[Go to production](guide/production.md#time-limits-and-retries) says
which of these to set, and lists the
[defaults](guide/production.md#defaults). This is what each one does.

| | Behaviour |
|---|---|
| `timeout` | One deadline for the whole run, from waiting for a busy `conversationId` to saving history: every model call, retry, tool, and structured repair. On expiry the run throws `KaitTimeoutException`; `afterAgent` cleanup still runs first, so the call can return up to `cleanupTimeout` later. |
| Retried errors | `RateLimitException` (429) and `ProviderException` with status 408, 409 or 5xx, or none (no response, a dropped stream, a reply without an answer). Never other 4xx, an OpenAI 429 for an exhausted quota (`insufficient_quota`, a `ProviderException` with status 429), cancellation, a stream after its first `Token` (held text under the experimental `streamOnlyAcceptedText` can still retry), or a failure caused, anywhere in its cause chain, by an HTTP protocol error (`ProtocolException`), a refused certificate (`CertificateException`, `SSLPeerUnverifiedException`), or an interrupted read or write other than a socket timeout (`InterruptedIOException`): sending the same request again fails the same way. A provider that sends `x-should-retry` decides for a refused call, as in the official OpenAI clients: `true` retries any status, still at most `maxRetries` times, and `false` retries none, a 429 included, which then is a `ProviderException` with status 429 (experimental `ProviderException.shouldRetry`). `openAi(...)` reports a 2xx reply it cannot read (another format, or over its size limit) with a `ProtocolException` cause, so it is asked once. The error thrown in the end carries the failures of the earlier attempts as `suppressed`. |
| Waits | Before retry n (from 1) the wait is drawn evenly from the upper half of a window that starts at 200 ms and doubles, at most 5 s: 100 to 200 ms, then 200 to 400 ms, up to 2.5 to 5 s. When the provider sent a readable `retry-after-ms` or `Retry-After` on a failure that is retried anyway, the retry waits exactly that long instead; `0` retries at once. A wait over 60 s (`maxRetryAfter`), or one that would end after the run's `timeout`, is not started: the call fails at once with the provider's error, whose `retryAfter` names the wait. Neither wait header makes another failure retryable. |
| Count | `maxRetries = 3` means up to 4 provider requests per model call. `maxProviderAttempts` caps requests per run, including requests made through the experimental `KaitRun.callModel` such as the summary call. |
| Position | The built-in retry is the innermost `wrapModelCall`: your hooks, `modelCallLimitMiddleware`, and `listenerMiddleware` (one record) see one model call however many requests it took. `use(retryMiddleware(...))` replaces it, at the position you register it. Only a retry middleware registered directly replaces it: one wrapped inside your own middleware adds a second retry around the built-in one, so set `maxRetries = 0` then. |
| Your own retry loop | Set `maxRetries = 0`, or each attempt of your loop makes up to `maxRetries + 1` provider requests. |

`modelCallTimeout` bounds each provider request. On a stream it
bounds the wait for the provider's next chunk, not the time your
collector spends on each event, so a slow client cannot fail a fast
provider. A request that runs over is retried like a network failure;
when the retries run out the run throws `KaitTimeoutException` with
`perModelCall = true`. `timeout` still bounds the whole run. If you
bound a call yourself, inside `wrapModelCall` or inside your own
`ChatModel` implementation, use `withTimeoutOrNull` and throw your own
exception, not `withTimeout`: its `TimeoutCancellationException` is a
`CancellationException`, so the call is not retried, and the run fails
with an `IllegalStateException` that says where it was cut off and has
the timeout as its cause (`CallbackTimeoutTest`), which the Ktor routes
answer with a plain 500. The same holds for a time limit of your own in
any hook, in a tool's `allow` check and in a `wrapToolCall` middleware.
When the run's `timeout` has expired as well by then, the run fails with
its `KaitTimeoutException` instead.
A `withTimeout` inside a tool's handler is that tool's failure: the
model reads a read's as an error result, and a write's outcome is
unknown (KAIT-E123).

`toolCallTimeout` (experimental, default none) bounds each run of a
tool's handler, each retry with its own bound; a tool declared with its
own `timeout` uses that instead, under the same rules. The policy gate, a
person's approval, the wait for a slot and the waits between retries do
not count. A run that goes over is cancelled and fails with
`ToolTimeoutException` (KAIT-E113), and whatever the handler returns or
throws after that is dropped, even from a handler that blocked without
suspending. A read retries it under its `ToolRetryPolicy.Transient` like
any other failure, and otherwise ends with KAIT-E113. A write retries
with the same idempotency key, arguments and operation only under
`Transient`; any other write that runs over ends as
`UnknownToolOutcomeException` (KAIT-E123) with the timeout as its cause,
is never run again, and in a durable turn leaves its step started,
because it may have landed. The run's `timeout`, cancelling the caller
and a lost lease end the call as they would without the bound, even
when they come at the same instant, and a timeout the handler runs into
itself stays the tool's own failure. A write whose handler returns within
the bound is completed, with or without a bound, also when its caller was
cancelled while the handler ran; one whose handler the cancellation
stopped, or that returned after the bound, has an unknown outcome. The
bound must be from 1 millisecond to 24 hours (KAIT-E216).

The agent applies a tool's own `timeout`, so a tool exported through
`kait-mcp` and called from outside an agent runs without it, and a tool
added with `externalTool` or taken from an MCP server has none:
`toolCallTimeout` bounds that one. `toolTimeoutMiddleware` bounds the whole call, retries and waits
included.

A model call made by middleware or a tool during a run, such as a
judge model asked by a guardrail, goes through
`currentCoroutineContext()[KaitRun]!!.callModel(request)` (experimental).
It may use any model instance. The agent's `modelCallTimeout`,
`maxRetries`, `maxProviderAttempts` and `withBudget` apply to it,
`providerAttempts` counts it, and its usage is added to the run usage
that `budgetMiddleware` checks. Your `wrapModelCall` middleware does
not run on it, so an output guardrail that asks a judge does not
re-enter itself. `summarizationMiddleware` sends its summary request
this way. A model you call directly with `ChatModel.complete` is not
metered. Calling `callModel` after the run ended throws
`KaitConfigurationException` KAIT-E125.

## Advanced: middleware hooks

Most applications never need this chapter. When cross-cutting
behaviour does not fit in ordinary Kotlin around the agent,
middleware hooks into every step of the agent loop as plain
suspend lambdas:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/production/hooks/Hooks.kt#hooks -->
```kotlin
val agent = createAgent {
    model = openAi("gpt-6-luna")
    systemPrompt = "You are a helpful assistant."
    tools { /* ... */ }

    middleware {
        // Once per run, before the loop starts.
        beforeAgent { state ->
            state.withMessages(state.messages.takeLast(20)
                .dropWhile { it is Message.ToolOutput })
        }

        // Before every model call. Return the (possibly updated) state.
        beforeModel { state ->
            logger.info("step ${state.step}, ${state.messages.size} messages")
            state
        }

        // Around every model call. Swap models, retry, fall back, cache.
        wrapModelCall { request, handler ->
            handler(request.withModel(if (request.step == 0) strongModel else cheapModel))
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

Tool retries happen inside the tool call, inside every `wrapToolCall`
layer, so `toolTimeoutMiddleware` is an overall bound on the whole call
including its retry attempts and backoff, wherever it is listed. The
experimental `toolCallTimeout`, or the tool's own `timeout`, bounds each attempt
([above](#time-limits-and-retries)). A timed-out read
ends as an error result and is not retried; a timed-out write ends
`Unknown` (`ReadToolTimeoutRetryTest`).

Usage accounting follows what the run actually spent. Every provider
response behind a `wrapModelCall` counts, however many times the wrapper
calls its handler, and usage a wrapper adds to the response it returns
(for its own side call, say) counts too: per field, the run is charged
the provider total plus whatever the returned usage adds on top of the
last provider response, so a wrapper cannot hide provider tokens by
returning less. A cached response returned
without calling the handler is charged exactly the usage it carries, so
return `usage = null` (or `Usage()`) for a cache hit that should cost
nothing.

What a call signalled belongs to the runtime too. A `wrapModelCall`
may rewrite the message, but a `Length` finish reason or a refusal on
the last provider response it got stands, so a response rebuilt with
`ModelResponse(message, usage)` cannot run a truncated tool call or
turn a refusal into an empty answer (`WrapModelCallGuaranteeTest`).
A `wrapToolCall` may rewrite a result's text, but once its handler
ran, an `Unknown` outcome stays `Unknown`, a write keeps the outcome
it ran with and an error flag that follows it, and the result answers
the call it wrapped; only a read's error flag and outcome are the
middleware's to change. Every layer gets that settled result back
from its handler, so a listener registered outside a rewriting
middleware records the write's own outcome. Returning without
calling the handler runs nothing, and that result stands
(`WrapToolCallOutcomeTest`). Return only after the handler returned: a
write whose handler is still running when the middleware returns or
throws ends `Unknown` (KAIT-E123), whatever the handler does later, and a
handler that has not started by then never starts (`LeftBehindWriteTest`).
A middleware may call its handler from a coroutine scope of its own: the
model or tool still runs under this run's budgets, limits, lease checks
and record (`OffloadedHandlerTest`).

A tool call from a reply cut off at the output-token limit
(`finishReason = Length`) never runs, since its arguments may be cut
off too. The loop answers it with an error result asking the model to
call again with complete arguments (`ToolException` under
`throwOnToolError`), and an experimental run scope's tool port refuses a call that
a truncated reply of that model step carried, as a `Rejected` result
(KAIT-E114) (`TruncatedToolCallTest`). Arguments a strategy copies
out of a truncated reply into a call of its own are not recognised:
check `finishReason` before using them.

For reusable middleware, implement the `AgentMiddleware` interface instead —
every hook has a no-op default, so you override only what you need:

<!-- snippet: kait-test/src/test/kotlin/dev/ryvn/kait/test/ReadmeExamplesTest.kt#audit-middleware -->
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
  `declaredIdempotencyKey`, `operationId`, `idempotencyKey`) is what
  `wrapToolCall` receives. `operationId` is Kait-assigned
  (`runId:step:index`, with `%`, `:` and `@` in the run id written
  `%25`, `%3A` and `%40`) and is the `idempotencyKey` when the tool is
  declared with `WriteRepeat.NewWrite`. It is the same on a later attempt only when the
  run id is: in an experimental run scope opened with your run id, or
  an experimental `stream(..., runId)` given one. `invoke` and `stream` without a run id mint a new run id
  on every call, so there it changes on every retry (see
  [When a write can run twice](#when-a-write-can-run-twice)). In a child run scope,
  `runId` is the child's own id while `operationId` keeps the root
  scope's run id. Pass it to
  `handler` unchanged: a changed copy fails the run with `KAIT-E119`,
  because the gate approved the original.
- `currentCoroutineContext()[KaitRun]` is the per-run scope: `runId`, a
  mutable `attributes` map shared by every middleware in the run, and
  `counter(name)`, both experimental. Prefix your keys so they cannot collide with
  another middleware's.
- `ToolSpec` (`name`, `description`, `parameters` JSON schema) is how
  a tool appears in `ModelRequest.tools`; `GuardrailStage` (`Input`,
  `Output`) is `GuardrailTripwireException.stage`;
  `CleanupTimeoutException` (`KAIT-E107`) is thrown when `afterAgent`
  cleanup runs past `cleanupTimeout`.
- `RetryMiddleware`, `ModelCallLimitMiddleware`, and
  `ToolCallLimitMiddleware` are the classes behind the factories
  below; use the factories.

### What each limit counts over

Every limit counts over one of four scopes. A `call` is one model or
tool call. A `reply` is the tool calls of one model reply. An
`invocation` is one `invoke`, `stream`, `start` or `resume`: a
resume starts it again. A `turn` runs from `start` to its end, over
every pause and restart; for `invoke` and `stream` it is the
invocation. `agent.manifest()` (experimental) lists the limits that
are set in `limits.declared`, each with its `scope` and `max`, and
says for each tool in `tools[].approval` whether a person is needed
and whether the rule counts over the `call` or the `turn`. The limit of
a middleware has a number after its name, from 1 in the order they
were added: the second cap on `search` is `toolCalls:search#2`.

| Limit | Scope | In the manifest |
|---|---|---|
| `maxSteps` | `turn` | `maxSteps` |
| `maxParallelTools` | `reply` | `maxParallelTools` |
| `timeout` | `invocation` | `timeoutSeconds` |
| `maxProviderAttempts`, child agents included | `turn` | `maxProviderAttempts` |
| `structuredRepairAttempts` | `invocation` | `structuredRepairAttempts` |
| `maxReasks` | `turn` | `maxReasks` |
| `cleanupTimeout` | `invocation` | `cleanupTimeoutSeconds` |
| `maxRetries` | `call` | `retries` |
| `modelCallTimeout`, each attempt | `call` | `modelCallTimeoutSeconds` |
| `toolCallTimeout`, each attempt | `call` | `toolCallTimeoutSeconds` |
| `modelCallLimitMiddleware(maxModelCalls)` | `turn` | `modelCalls#n` |
| `toolCallLimitMiddleware(maxToolCalls)` | `turn` | `toolCalls#n` |
| `toolCallLimitMiddleware(tool, maxToolCalls)` | `turn` | `toolCalls:<tool>#n` |
| `budgetMiddleware(maxTokens)`, child agents included | `turn` | `budgetTokens#n` |
| `budgetMiddleware(maxCost)`, child agents included | `turn` | `budgetCost#n` |
| `requireApproval(onlyWhen)` | `call` | under the tool |
| `requireApproval(because, onlyWhen)`, one tool's calls | `turn` | under the tool |
| `ToolRetryPolicy.Transient(maxAttempts)` and a tool's own `timeout` | `call` | under the tool |
| `toolTimeoutMiddleware`, `toolOutputLimitMiddleware` | `call` | the middleware's name only |
| `withBudget { }` | the block, in one process | no |

No limit counts over several turns, one customer or one day: keep
such a total in your own database, and check it in `allow`, in
`onlyWhen` or in the tool.

Built-in middleware ships as factory functions, each tied to a
production need: `retryMiddleware()` (429/5xx/network retries with
jittered backoff — already on by default via `maxRetries`; never
replays a stream after its first `Token`),
`modelCallLimitMiddleware(maxModelCalls)` (cost guardrail; counts every
logical model call per run; built-in retries repeat
only the provider call inside it, capped by `maxProviderAttempts`), and
`toolCallLimitMiddleware(maxToolCalls)` (runaway-loop guardrail; counted
per run, so one shared instance is safe across concurrent
requests; `toolCallLimitMiddleware("search", maxToolCalls = 3)`,
experimental, caps the calls of one tool, and naming a tool the agent
does not have is KAIT-E216). Register them with `middleware { use(retryMiddleware()) }`.
Budgets, guardrails, tool limits, write checks, listeners, and
summarization are covered in [Production middleware](#production-middleware).

State returned by hooks is honored: an `afterModel` hook that
rewrites the assistant message controls the result text and which
tool calls execute (removing tool calls blocks them, with no orphan
tool results), and an `afterAgent` replacement is what `invoke`
returns and `Completed` carries. History is committed before
`afterAgent` hooks run, so their rewrites never change saved
history, and hooks see `RunEnd.Completed` only after the commit
succeeds (a failed commit reaches them as `RunEnd.Failed`).

To reject an answer and ask the model again, call `reask` inside
`afterModel` (experimental, opt-in; see [API stability](compatibility.md#stable-and-experimental-api)). The rejected answer never becomes part of the
conversation: it is not returned or saved, and its tool calls never
run. Each re-ask costs a step and counts in usage; after
`maxReasks` (default 2) rejections the run fails with
`AnswerRejectedException` (`KAIT-E121`). Until the run ends, the
model still sees the rejected answer and the feedback where they
were given: before every message that came after them, such as a
later tool call and its result, also when a `beforeModel` hook
replaces the messages with copies (`beforeModel` itself does not see
them).

<!-- snippet: kait-test/src/test/kotlin/dev/ryvn/kait/test/ReadmeExamplesTest.kt#reask -->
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
`reask` on a stream fails (`KAIT-E122`). Set the experimental
`streamOnlyAcceptedText = true` and each answer's text is sent
only after `afterModel` accepted it, as the hooks left it; tool
events stay live. An `afterAgent` rewrite is never streamed:
`Completed` carries it, but tokens already sent and the history
committed before the hooks do not, so redact in `afterModel`, not
`afterAgent`. The trade is latency: text arrives when the
answer is complete instead of word by word.

Things that surprise:

- Tokens reach the client before `wrapModelCall` and `afterModel` see
  the response, unless the experimental `streamOnlyAcceptedText = true` is set (above).
- Appending a user message in `afterModel` without the experimental `reask` fails
  (`KAIT-E122`): it would never be answered. Removing or blanking
  the answer in `afterModel` or `afterAgent` also fails with
  `KAIT-E122` instead of returning an empty success; an
  `afterAgent` blanking fails the invoke, but the original answer
  was already committed to saved history.
- A middleware wrapping another must forward its `tools`, read once at
  build time; a tool not forwarded is silently missing.
- A `Deny` from `allow` or `restrictTools` does not pause the run: the
  model gets an error result and continues (`ToolDeniedException` with
  `throwOnToolError = true`).
- On `Agent<C>` the second positional `invoke` and `stream` argument is
  always the context, which has no default, and the third the
  conversation id: `invoke(message, ctx, conversationId)`. With
  `C = String`, `invoke(message, "conv-1")` passes `"conv-1"` as the
  context, so name the conversation id there.
- A route you write yourself must namespace the client's
  `conversationId` under the authenticated principal, with a key no
  other principal can produce, as `kaitAgent` does, and pass null for
  a null or blank id. The experimental
  `conversationIdFor(principalId, conversationId)` is one way
  ([Writing your own route](guide/ktor.md#writing-your-own-route)).
- Typed context does not isolate tenants by itself. Passing a tenant in
  `Agent<C>` context scopes your `allow` checks and tool queries, but
  history is keyed by `conversationId` alone: two tenants that both use
  `"chat"` share one history. Namespace the id with the tenant (and the
  principal) yourself, with the experimental
  `conversationIdFor(principalId, conversationId, tenant)` for
  example, or set the Ktor plugin's experimental `tenantOf`, so every
  built-in route namespaces ids under the tenant and the principal. The same applies to
  durable work: an approval only permits the exact tenant it was bound
  to (`ApprovalBinding.tenant`), and idempotency keys should carry the
  tenant, as in `idempotencyKey = { input, context -> "${context.tenantId}:${input.orderId}" }`.

## Production middleware

The guardrails a production chatbot needs ship as more factory
functions. Each one is ordinary middleware: register it with
`use(...)`, combine as many as you need, and share one instance
across requests — per-run state lives in the run, never on the
instance.

`budgetMiddleware` is in `kait-core`. The
others live in the `kait-middleware` artifact (package
`dev.ryvn.kait.middleware`), which the default `kait`
artifact already includes; depend on
`io.github.ryvn-dev:kait-middleware:0.2.0-alpha.2` directly only if
you assemble the modules yourself. Their exceptions, `GuardrailTripwireException` and
`ToolTimeoutException`, stay in `kait-api`.

| Factory | Module | Default | On a hit |
|---|---|---|---|
| `budgetMiddleware(maxTokens, maxCost, pricing)` | `kait-core` | no default; pass a limit | `BudgetExceededException` |
| `inputGuardrailMiddleware(name) { text -> }` | `kait-middleware` | — | `GuardrailTripwireException` before any model call |
| `outputGuardrailMiddleware(name) { text -> }` | `kait-middleware` | — | `GuardrailTripwireException` |
| `toolTimeoutMiddleware(timeout, perTool)` | `kait-middleware` | `onTimeout = ErrorResult` | error result the model sees, or `ToolTimeoutException` |
| `toolOutputLimitMiddleware(maxChars, perTool)` | `kait-middleware` | `onOverflow = Truncate` | truncated text with a notice, or an error result; a completed write stays successful |
| `listenerMiddleware(listener)` | `kait-middleware` | — | observes only |
| `summarizationMiddleware(model, triggerTokens)` | `kait-middleware` | `keepMessages = 20`; at most `triggerTokens` of history in the summary request; the run's `maxRetries` and `modelCallTimeout` | older history replaced by one summary |

### Cost and content guardrails

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/production/guardrails/Guardrails.kt#guardrails -->
```kotlin
val agent = createAgent {
    model = openAi("gpt-6-luna")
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
and charged after a call, so every call already in flight when the
limit is crossed completes. The overshoot is bounded by the calls in
flight: one model call when calls are sequential, as in the agent
loop, and every parallel call on an experimental run scope's model port that
passed its check (`ParallelCallBoundsTest`). A final answer that
crosses the limit is still returned. When a provider reports no usage, the call is estimated
with `TokenEstimator.Approximate` (about four characters per token). The OpenAI provider
reports no usage when a count is missing, negative or not an integer (`12.0` and `"12"`
read as 12), never zeros. A call reported with 0 output tokens whose reply has text or
tool calls keeps its reported input and has its output estimated, here and in `withBudget`.
In an experimental run scope the same two checks run on the scope's
managed model port, through the same `beforeModel` and `afterModel`
hooks, against the scope's usage: before each `model.complete` or
`model.stream` call and after one whose response asks for tools. A
run scope's usage is kept in memory, so a scope opened again in another
process starts from zero. A turn's is kept with the turn: a resume, in
any process, goes on from it (`LimitScopesTest`).

An experimental run scope is one run for the agent's middleware. `beforeAgent` runs
once before the block and `afterAgent` once after it, with how it
ended: `Completed`, `Failed`, `Cancelled`, or `Failed` with
`KaitTimeoutException` when the scope's deadline expired. So a
listener sees the scope's run start and end, under the scope's run
id. Each model port call, `complete` or `stream`, runs between
`beforeModel` and `afterModel` around the `wrapModelCall` chain, so
the input guardrail (on the latest user message of each call, each
distinct text once per scope), the output guardrail, summarization
and your own policies run there; a reask asks again within the same
call and step, up to `maxReasks`. A child scope runs its own
`beforeAgent` and `afterAgent` under its own run id and shares the
root scope's usage, step counter, deadline and attempt cap.

What a scope does not have: conversation history and a checkpointer.
`beforeAgent` and `afterAgent` see no messages, the scope's step
counter and its usage, and a state they return is not used; the
`Completed` result they see has empty text. `afterModel`'s last new
assistant message is what the port call returns, and its other
message edits are dropped. A reask on a streamed call is KAIT-E122
unless `streamOnlyAcceptedText` is set, as on `stream`.

`model.stream(request)` streams one model call as a cold flow: each
collection is a new call at the next step, it is retried only before
its first chunk, and cancelling the collector cancels the call. Pass
`runScope(context, events = { event -> ... })` to receive the scope's
`ToolStarted` and `ToolFinished` events for tool port calls and
`Token` events for streamed model calls, with child scopes, in one
gapless sequence under the root scope's run id. No terminal event is
sent: the scope's return or throw ends it. The collector runs inline,
one event at a time, and an exception it throws fails the port call
that sent the event. Nested `invoke` runs, `callAfterApproval` and
`KaitRun.callModel` send nothing to it.

To cap a strategy that composes several invokes, wrap it in
`withBudget(maxTokens = ..., maxCost = ..., pricing = ...) { ... }`:
every invoke inside, including parallel children and nested scopes,
charges one shared meter (nested limits both apply). A run started
inside with the suspending, experimental `RunRegistry.start`, or through the experimental `kaitRuns` routes
under a `withBudget` around the request, charges it too, also after
the block returned (`RunRegistryTest`, `RunObservationTest`). It is the same
soft ceiling — checked before each provider call and charged after,
so every call already in flight when the limit is crossed completes
and the overshoot is bounded by the calls in flight, one call when
they are sequential — and it composes with per-invoke
`budgetMiddleware` limits; either can stop the work. Both count
what a failed attempt is known to have used: the usage the provider
reported before it broke or with an answer that came after the run was
cancelled, or an estimate when it had begun to answer
or a timeout or a cancellation cut it off. An attempt the provider
refused, or that never reached it, counts nothing, and a retry is
checked against the budgets again before it is sent
(`FailedAttemptBudgetTest`, `BlockingCancelTest`). The other bounds
are not overshot by parallel calls: `modelCallLimitMiddleware`, the
tool-call limit and `maxProviderAttempts` count a call before it
starts, and the run deadline cancels the calls in flight
(`ParallelCallBoundsTest`).

The input guardrail checks the latest user message once, before the
first model call; a tripwire throws and saves nothing to history. In
an experimental run scope, which starts with no user message, it checks the latest
user message of each model port call instead, each distinct text
once per scope.
The output guardrail checks every final answer (responses that call
tools are skipped) and is never retried. Under `invoke` a blocked
answer is never returned. Under `stream()` the check runs after the
response is complete, so its tokens were already delivered: the
flow then throws instead of emitting `Completed`. If a client must
never see blocked text, set the experimental `streamOnlyAcceptedText = true`: text is
held until the check passes, so a blocked answer sends no `Token`.
Exception messages name the
guardrail and your reason, never the checked text.
A model call that a tool or middleware makes with the experimental `KaitRun.callModel`
skips every `wrapModelCall` middleware, so the guardrails, listeners
and `budgetMiddleware`'s pre-call check never see it.

### Tool timeouts, output limits, and write checks

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/production/tooling/ToolLimits.kt#tool-limits -->
```kotlin
val agent = createAgent {
    model = openAi("gpt-6-luna", reasoningEffort = "none")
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
            idempotencyKey = { input, _ -> "refund:${input.orderId}" },
        ) { input, _, key -> payments.refund(input.orderId, key) }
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
`ToolTimeoutException` instead). A result the handler returned just as
the limit ended is kept. For a write tool that had not returned, the
outcome is unknown either way: `Throw` surfaces
`UnknownToolOutcomeException` (KAIT-E123) and the error result
carries `outcome = Unknown`, telling the model not to retry under
a new identity. Cancellation is cooperative, so
blocking code must be interruptible, and side effects that already
happened are not undone. The run `timeout` still bounds the whole
invoke and surfaces as `KaitTimeoutException`. Name the tools in
`perTool` as they are registered: middleware cannot see an agent's
tools when it is built, so an entry that matches no tool is not refused
there. The first call of a tool without an entry logs one WARN naming
the entries that match no tool offered to the model or called so far.
The output limit
trims the result the model sees after the tool returns, with a
notice asking for a narrower request; it does not bound what the
tool fetches, and `onOverflow = ToolOutputOverflow.ErrorResult`
replaces oversized output with an error result. Error results are
always truncated, in both modes, and the truncation notice itself
can push the text past `maxChars`. A write tool whose call completed
is never turned into an error: in both modes its result stays
successful (`outcome = Completed`), truncated (`Truncate`) or replaced
(`ErrorResult`) by a notice that the write completed and its output
was too large, and neither notice nor a truncated write error asks
the model to call the tool again (`ToolOutputLimitMiddlewareTest`).

A handler that blocks its thread, as a JDBC or a blocking HTTP call
does, runs to its end after a cancellation; only then does the run
stop, and it starts nothing after it (`BlockingCancelTest`). Run such a
call in `runInterruptible(Dispatchers.IO)`, and a cancellation or a
timeout interrupts its thread:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/production/tooling/BlockingHandler.kt#interruptible-handler -->
```kotlin
fun invoiceAgent(chatModel: ChatModel, ledger: Ledger) = createAgent {
    model = chatModel
    tools {
        writeTool<Invoice>(
            "book_invoice",
            "Book an invoice in the ledger",
            allow = { input, _ ->
                if (ledger.isOpen(input.id)) ToolDecision.Allow
                else ToolDecision.Deny("the invoice is closed")
            },
            idempotencyKey = { input, _ -> "book:${input.id}" },
        ) { input, _, key ->
            runInterruptible(Dispatchers.IO) { ledger.book(input.id, key) }
        }
    }
}
```

A write interrupted this way has an unknown outcome: the ledger may
have booked it. A driver that ignores the interrupt still runs to its
end, so give it a timeout of its own as well, such as JDBC's
`setQueryTimeout`.

The gate, not middleware, is the authorization boundary: a
`wrapToolCall` can short-circuit a call it was allowed to see, but
it can never approve a call the gate denied. The full gate runs where
the agent runs the call: in the loop and on an experimental run scope's ports. A
tool called outside them, through the experimental `List<Tool>.asUnmanagedPort(...)`
or a `ManagedTool` from `buildManaged` (both experimental; kait-mcp's export uses them),
gets its own `allow` check and idempotency key but no
`restrictTools` rule, and no middleware.
Argument decoding is lenient about scalar types: a JSON number or
boolean sent for a string field reaches the handler as its text form,
and a numeric string sent for a number field is parsed, so validate
values that matter in the write check. A `writeTool` must pass `allow`, which receives the decoded input
and the run context and returns `ToolDecision.Allow` or
`ToolDecision.Deny(reason)`. A rule for every tool goes on the
agent: `restrictTools("name") { request, context -> ToolDecision.Allow }`.
Both run in the core gate before any `wrapToolCall` middleware: the
tool's own `allow` first, then each `restrictTools` rule in
registration order, and the first `Deny` stops the call. A denied
call never runs and never reaches `wrapToolCall` (a caching
middleware cannot answer it, and `toolCallLimitMiddleware` does not
count it; `onToolRejected` hooks still observe it), and the model sees `Error: tool call denied: <reason>`;
with `throwOnToolError = true` the run fails with
`ToolDeniedException` instead. An `allow` or rule that throws
denies the call. `allow` is a `suspend` function, so it can ask a
person and wait for the answer; the wait counts against the run
`timeout` (120 seconds by default), and `toolTimeoutMiddleware`
does not bound that wait. `invoke` and `stream` cannot be paused,
stored, and continued later; the experimental turns of `start` and
`resume` can, for a write tool declared with `requireApproval`
([approval by a person](guide/approval.md)), and in a run scope
the experimental [durable step](durable-steps.md) is the
resumable boundary. Side-effecting
tools can dedupe retried runs on a key derived from the call
(`ToolCallRequest.idempotencyKey`); under `WriteRepeat.NewWrite` the key is the
operation id, which changes with every `invoke` or `stream` call and
repeats whenever a run id is reused (see
[When a write can run twice](#when-a-write-can-run-twice)).

### Tool retry

`retry = ToolRetryPolicy.Transient(maxAttempts, initialBackoff)` on
`readTool` or `writeTool` retries a failed call within the same tool
call: up to `maxAttempts` attempts including the first (default 3).
Before retry n (from 1) it waits a time drawn evenly from the upper
half of a window that starts at `initialBackoff` (default 200 ms) and
doubles, at most 5 s or `initialBackoff` when that is longer: by
default 100 to 200 ms, then 200 to 400 ms, up to 2.5 to 5 s. Without
it a tool runs once (`ToolRetryPolicy.Never`).

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/production/tooling/ToolRetry.kt#tool-retry -->
```kotlin
val retryingAgent = createAgent {
    model = openAi("gpt-6-luna", reasoningEffort = "none")
    tools {
        readTool<StockQuery>(
            "check_stock",
            "Check stock for a product",
            retry = ToolRetryPolicy.Transient(maxAttempts = 3),
        ) { input -> warehouse.stock(input.sku) }
        writeTool<ChargeInput>(
            "charge_card",
            "Charge the customer's card for an order",
            allow = { input, _ ->
                if (input.cents <= 5_000) ToolDecision.Allow
                else ToolDecision.Deny("charges over 50.00 need a human")
            },
            idempotencyKey = { input, _ -> "charge-${input.orderId}" },
            retry = ToolRetryPolicy.Transient(maxAttempts = 3, initialBackoff = 500.milliseconds),
        ) { input, _, key -> cards.charge(input.orderId, input.cents, key) }
    }
}
```

- Every attempt sends the same idempotency key, the one the tool
  derives, so the other system can tell a retry from a new write.
  A write tool with a retry policy needs a key function: registering
  one with `repeat = WriteRepeat.NewWrite` fails with
  `KaitConfigurationException` KAIT-E209, because any attempt may have
  taken effect.
- A handler exception is retried, including a `ToolException`, which
  says the attempt had no effect, and an attempt that ran past
  its `toolCallTimeout` or the tool's own `timeout` (KAIT-E113). A denial, a configuration error,
  invalid arguments, an `UnknownToolOutcomeException` the handler
  throws, cancellation (a timeout the handler ran into itself
  included), fatal JVM errors and a failure the provider retry also
  never repeats (protocol, certificate, interrupted I/O other than a
  socket timeout) are never retried.
- When the last attempt of a write fails with anything but a
  `ToolException`, the call ends `Unknown` (KAIT-E123): reconcile by
  the key before trying again. So does a write whose last attempt
  threw `ToolException` after an earlier attempt failed some other
  way: the `ToolException` says only that its own attempt did
  nothing, and the earlier one may have landed. A write ends `Failed`
  only when every attempt threw `ToolException`.
- A write that a `wrapToolCall` middleware left running, because it
  returned or threw before the handler did, has ended `Unknown`: no
  further attempt is scheduled, and one that was waiting, or whose start
  was being recorded, does not run (`LeftBehindWriteTest`).
- The retries happen inside the tool call, so `wrapToolCall`
  middleware, `toolCallLimitMiddleware` and listeners see one call
  however many attempts it took. They are separate from the
  provider retries (`maxRetries`) above.

### Run observability

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/production/observability/Metrics.kt#metrics-listener -->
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
    model = openAi("gpt-6-luna")
    middleware { use(listenerMiddleware(MetricsListener())) }
}
```

`AgentListener` has four no-op callbacks: `onRunStart`,
`onModelCall`, `onToolCall`, and `onRunEnd`, which also runs when the
run fails; `RunSummary.end` is `RunEnd.Completed`, `Failed(error)`,
or `Cancelled`. Every record carries the `runId`, so records of
concurrent runs can be told apart, and `ToolCallRecord.outcome` says
how a tool call ended (`Completed`, `Failed`, `Rejected`, `Cancelled`
or `Unknown`). Middleware `afterAgent { state, end, context -> ... }` sees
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
recorded as a failed model call or a failed read; `onRunEnd` still
reports `RunEnd.Cancelled`. The run `timeout` is a failure, not a
cancellation: a model call it cuts off is recorded as failed, with
the `TimeoutCancellationException` as its error, a read it cuts off is
recorded as `Cancelled`, and `onRunEnd` and `afterAgent` see
`RunEnd.Failed` with a `KaitTimeoutException`. A started write that
either of them cuts off is recorded as `Unknown`, because it may have
taken effect, and one whose handler was not called yet as `Cancelled`.
A write with a step of its own, as in a turn, keeps its known
outcome when its handler had already ended and that end was recorded.
`onToolCall` is called after every `wrapToolCall` middleware returned,
those outside the listener too, and, where an execution store keeps how
the call ended, once that end is recorded; `duration` does not include
the recording. Its outcome is the one the call's `ToolFinished` event
has. It is `Unknown` for a write, or a call after approval, whose end the
store did not take, or whose start may be stored although recording it
failed. When a middleware throws after a write's handler returned, the
outcome is `Completed`, with the exception in `error`; a read whose
middleware fails that way is `Failed` (`ListenerCutOffToolTest`). A
listener that is told of a call that failed, or whose run is over, is
stopped after 10 seconds.

To see afterwards what one run did, a turn or a run scope that an
execution store keeps, print its run record,
`store.runRecord(runId)`: what may have landed, and what to do next
([what happened to this run](durable-steps.md#what-happened-to-this-run)).

To send runs, model calls and tool calls to OpenTelemetry as spans
without content, pass `openTelemetryListener` (experimental,
unpublished `kait-otel`) to `listenerMiddleware`: see
[Tracing with OpenTelemetry](guide/tracing.md).

Kait also logs through the SLF4J API, with no binding of its own, so
the lines go wherever the application's logging sends them. Each line
names the run id when it is known and the KAIT code when there is
one. Kait writes no message text, tool arguments or results, headers,
API keys or idempotency keys into the line itself. Most WARN and ERROR
lines also attach the exception, which is logged with its own message:

- The message of KAIT-E123 contains the write's idempotency key, since
  that is what you ask the other system about. If your key function
  builds keys from customer data, such as a customer number or an email
  address, that data reaches your logs. Build the key from an opaque id
  instead, or from a keyed hash (HMAC) of that data, which stays the same
  when the request is repeated; otherwise protect these logs as customer
  data.
- An exception of your own code, of the database driver or with a
  provider's error text in it says what its author wrote, which can
  quote an argument. `openAi(...)` removes its API key from a provider's
  error text.

The lines are:

| Level | Logger | When |
|---|---|---|
| ERROR | `dev.ryvn.kait.ktor.KaitRoutes` | A built-in route answers a failure with a 500; the cause is attached |
| WARN | `dev.ryvn.kait.core.RetryMiddleware` | A model call failed on every retry attempt |
| WARN | `dev.ryvn.kait.core.ToolCalls` | A tool call failed on every attempt of its retry policy |
| WARN | `dev.ryvn.kait.core.ToolCalls` | A tool call failed and the model reads an error result (it threw, timed out, was cancelled while its run was active, or a write's outcome is unknown), once per call, unless the line above was logged for it or the experimental `onToolError` hook is set; the cause is attached unless it is a `ToolException` |
| WARN | `dev.ryvn.kait.core.DurableSteps` | The block of a durable step with a `retry` policy failed on every attempt, so the step stays started; the cause is attached |
| WARN | `dev.ryvn.kait.core.DurableSteps` | The block of a read step with a `retry` policy failed on every attempt, so the step is recorded as failed; the cause is attached |
| WARN | `dev.ryvn.kait.core.DurableSteps` | The store failed while a step's outcome or a run event was recorded, before each new try; the cause is attached |
| WARN | `dev.ryvn.kait.store.jdbc.JdbcTransactions` | The database aborted a store transaction because of another one, each time |
| WARN | `dev.ryvn.kait.middleware.ListenerMiddleware` | The first failure of a listener given no `onListenerError` |
| WARN | `dev.ryvn.kait.middleware.ToolTimeoutMiddleware` | A `perTool` entry matches no tool offered or called so far, once per middleware, at the first call of a tool without an entry |
| DEBUG | the retry loggers above, `dev.ryvn.kait.openai.OpenAiChatModel` | Each retry, with its attempt and wait |

### Long conversations

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/production/summary/Summarization.kt#summarizer -->
```kotlin
val summarizer = openAi("gpt-6-luna")

val agent = createAgent {
    model = openAi("gpt-6-luna")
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
what the checkpointer saves. The summary request holds at most
`triggerTokens` estimated tokens of history, so a history that is far
over the trigger does not overflow the summary model: the oldest
messages over that are left out, an earlier summary last, and one WARN
line says how many. The experimental overload with
`maxSummaryInputTokens` sets another bound, for a summary model with a
smaller context window. A summary call that fails fails the run
and leaves stored history untouched. So does a summary that is empty, was
cut off at the output limit or was stopped by a content filter
(KAIT-E301): raise the summary model's output limit, lower
`maxSummaryInputTokens`, or pass another model. A summary whose finish
reason is `Unknown` is used. The summary call goes through
the experimental `KaitRun.callModel`, so the agent's `maxRetries`, `modelCallTimeout`,
`maxProviderAttempts` and `withBudget` apply and `providerAttempts`
counts it; an attempt over `modelCallTimeout` is retried, then the
run throws `KaitTimeoutException` with `perModelCall = true`. If the kept messages alone are
still over the trigger, the run does not compact again while it
stays over; it compacts again once history drops under and grows
back. Token counts are estimates (`TokenEstimator.Approximate` by
default); pass your own `estimator` for an exact tokenizer.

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
cut-off reply runs ([limitations](limitations.md#tools-and-concurrency)).
Where a typed answer is expected, a reply cut by a content filter
[ends the run](guide/structured-output.md#how-the-reply-is-checked).

## When a write can run twice

Kait does not guarantee that a write tool runs at most once. It hands the handler an
idempotency key (`writeTool(...) { input, context, key -> }`) so the
other system can tell a repeat from a new write; only that system can
make the effect happen once.

Every write tool chooses its key. `idempotencyKey = { input, context
-> ... }` derives it from the call, so it depends only on what you
derive it from. `repeat = WriteRepeat.NewWrite` says a repeated
call is a new write, and Kait keys the call itself: by the operation
id, `<run id>:<step>:<index>`, the run id, the model step (from 0) and
the call's place in that step (from 0), or
`<run id>:<step id>@<version>:<step>:<index>` for a call on an
experimental run scope inside `durableStep`. A tool called outside a
run through an experimental `ManagedTool` from `buildManaged` under
`WriteRepeat.NewWrite` gets `external:<name>:<random UUID>`, new on every
call. A tool exported with kait-mcp's `kaitTools` gets such a key too,
unless the request carries a key of the form an imported write sends;
then its key is `<name>:<that key>`, the same when the caller repeats the
call. Tools imported with kait-mcp's `mcpTools` are registered with
`WriteRepeat.NewWrite`: an imported write sends a SHA-256 of the
key Kait hands it, in a run the operation id, as `sha256:<hex>` in the
`tools/call` request's `_meta` under `dev.ryvn.kait/idempotencyKey`
(`McpPeerTest`), so the run id, which can name the user and tenant,
never reaches the server.
That is a Kait convention, not part of MCP, so the server tells a
repeated call from a new one only if it reads that key, as a tool
exported with `kaitTools` does.

A write tool runs more than once in these cases:

| Case | What runs again | `WriteRepeat.NewWrite` key on the repeat | Key function's key on the repeat |
|---|---|---|---|
| The write ends `Unknown` (it timed out, or threw something other than `ToolException`), and the model calls the tool again | the handler, at a later model step | new: the step changed, `<run>:0:0` then `<run>:1:0` | the same, when derived from the same input |
| The tool has `retry = ToolRetryPolicy.Transient(...)` | the handler, up to `maxAttempts` times within one call (`UnknownWriteOutcomeTest`) | none: a write tool with a retry policy needs a key function (KAIT-E209) | the same on every attempt |
| A client retries a turn that failed after the write: a provider error, a timeout, or a crash before the turn's history was saved (history is saved at turn end) | the whole turn | new: `invoke`, and `stream` without a run id, mint a new run id on every call | the same, when derived from the same input |
| Two turns on one conversation run at once | both turns, and both writes take effect; one history save fails with KAIT-E124 and that turn's messages are not saved (`SqliteConcurrentConversationTurnsTest`) | different: two run ids | the same, when the inputs match |
| A plain `tools.call(...)` in an experimental run scope, after a restart or from two processes running the same store run id (`TwoProcessTest`); also calling it again with the same step and index in one scope | the call: nothing about it is recorded | refused before it runs (KAIT-E218) when the scope has an execution store and the call is outside `durableStep`; otherwise the same, since the run id is yours and `<run id>:<step>:<index>` repeats | the same |
| A reconciler records a result for a Started (experimental) durable step whose owner is still running it, and the work is run again after that record (`SqliteLiveOwnerReconcileTest`) | the owner's block still runs to its effect, and its own record fails with KAIT-E126; whoever runs the work again (a new step version, a person) repeats it | new: a new step version gets a new operation id | the same, when derived from the same input: the other system deduplicates |

A write that completed is not reported as failed, so the model is
not invited to repeat it: `toolOutputLimitMiddleware` keeps a
completed write successful whatever the size of its output, with a
notice that says the write happened (`ToolOutputLimitMiddlewareTest`).
No `wrapToolCall` middleware can change a write's outcome after it
ran: an unknown write stays `Unknown` and a completed one `Completed`
in its `ToolFinished` event, the result the model and the caller
get, and the experimental durable steps and approval calls; a middleware may change only
the text (`WrapToolCallOutcomeTest`). One that ends while the write still
runs leaves it `Unknown` (`LeftBehindWriteTest`).

When the key changes, a system that drops repeated keys cannot tell
the repeat from a new write. Give a write tool a key derived from the
business intent (an order id, the id of a confirmed booking), not from
the request or the run.

When the key collides, two different writes share one key. The
`WriteRepeat.NewWrite` key repeats whenever a run id is reused: two different turns
streamed with the experimental `stream(message, context, runId, conversationId)` under
one run id give their first writes the same key, `<run id>:0:0`, and a
system that drops repeated keys then drops the second, legitimate
write or returns the first one's result. Pass a new run id for each
turn. Two child scopes of one experimental run scope that name the same step and
index also share one key, because a child keeps the root scope's
operation ids.

A resumed experimental run scope can name a different write at a step and index an
earlier process already used, because the strategy, or the model
behind it, decides again. Under `WriteRepeat.NewWrite` the new write gets
the old write's `<run id>:<step>:<index>`, a system that drops
repeated keys answers it with the old write's result, and the run
reports success for a write that never happened. Within one process
Kait refuses that reuse (KAIT-E215), but it keeps nothing about it in
the store. So a run scope opened with an execution store refuses a
`WriteRepeat.NewWrite` write tool, called through its tool port outside
`durableStep`, before the tool runs: `KaitConfigurationException`
KAIT-E218. Pass a key function or call the write inside
`durableStep`. Inside `durableStep` the operation id is
`<run id>:<step id>@<version>:<step>:<index>`, so a step rerun under a
new version, or another step at the same step and index, gets its own
key. That key does not stop a repeat: the step's record in the
execution store does, since a completed step never runs its block
again. One collision remains (`ResumedOperationIdTest`): a key
function's key is passed on as it is, so one not derived from the
write's arguments can name two writes. A scope without a store keeps
`<run id>:<step>:<index>`.

Only the experimental `durableStep` and `callAfterApproval` refuse to run work again.
They record the intent in the execution store before the effect, and
an attempt that finds it Started, with no recorded outcome, throws
KAIT-E126 instead of running it; a recorded result is returned
without running it, and a durable step bound to other input than the
call's `boundTo` throws KAIT-E133 instead of returning it. A Failed
durable step does not run again either,
but a Failed record does not show that the effect did not happen
([Durable steps](durable-steps.md)). The block of a `readStep` runs
again until its end is recorded, so a write in it is refused (KAIT-E146).
Everything else above runs again, and the key is the only defence: reconcile an `Unknown`
by its key before you try again.

A Started step may belong to a process that is still running it:
outside a run lease an execution store records no owner, lease or
heartbeat, so a run listed by `listResumableRuns` may be in progress
elsewhere. A run created inside `withRunLease` (experimental,
see [Run leases](durable-steps.md#run-leases)) is held by one
worker at a time, and a later lease never enters a step an earlier
one left started. A
recovery job that reconciles such a step (asks the other system,
finds nothing yet, records it as failed) wins the record, the owner's
effect happens anyway, and the owner's `completeStep` fails with
KAIT-E126. Run recovery only by the numbered procedure in
[Reconciling a started step](durable-steps.md#reconciling-a-started-step):
reconcile only runs whose owner you know is gone, or steps whose
`StepRecord.Started.startedAt` is older than a bound you choose that
exceeds your longest step, and send the same idempotency key on any
retry. A turn whose own write got no answer throws KAIT-E126 at once,
while the other system may still be working on the call, so a job that
then finds nothing
[records nothing and asks again later](durable-steps.md#when-the-other-system-has-no-record-of-it).

## A run that 0.2 left answered and unfinished

0.2.0-alpha.1 and 0.2.0-alpha.2 could leave a turn stuck for good: the
turn wrote, saved its conversation with the answer, and then the store
failed, or the process stopped, before the finish of the run was stored.
With any middleware of your own, a guardrail or an `afterModel` hook as
much as an `afterAgent` hook, every `resume` of it throws KAIT-E106.
Later versions finish such a turn on `resume` unless an `afterAgent`
hook may have run, but a run that is already stuck stays so, because
its record says that hooks were running and cannot say that there were
none. You recognise one by all of these:

- `listResumableRuns` lists it, with status `Running`, long after its
  caller got the answer or an error;
- its state has `"phase":"committing"` and `"cleanup":true`, and
  `StoredRun.outcomeUnknown` is empty, so no write is open;
- the conversation named in its state ends with the turn's answer, the
  one in `exception.result` of the KAIT-E106;
- that exception says "its afterAgent hooks were running".

If the agent had an `afterAgent` hook or a `listenerMiddleware`, first
check what the hook does and make it right by hand, since it may have
run in part. If it had none, nothing is missing. Then call
`store.finishRun(runId)` (experimental). It gives up three things: the
run's own copy of the history and the answer, of which only the owner
is kept, so make sure the conversation has them first; every later
`resume` of the run, which gets `RunFinished`; and any `afterAgent` hook
that did not run, which will never run for this turn. The run's steps
and approvals stay readable, the conversation is not touched, and the
next turn on it starts as usual (`EarlierVersionStuckRunTest`).
