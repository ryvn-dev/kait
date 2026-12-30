# Limits, retries and middleware

> Kait 0.4.0-alpha.1. All pages: https://ryvn-dev.github.io/kait/llms.txt

This page describes what a running agent needs beyond a first working one: the full retry and timeout contract, custom
middleware hooks, and the built-in budgets, guardrails, tool limits, listeners, and summarization. It also lists what a
call returns. To get started, see the [quickstart](https://ryvn-dev.github.io/kait/quickstart/index.md) and the [guides](https://ryvn-dev.github.io/kait/documentation/index.md#guides).

## Time limits and retries

[Go to production](https://ryvn-dev.github.io/kait/guide/production/index.md#time-limits-and-retries) says which of these to set, and lists the
[defaults](https://ryvn-dev.github.io/kait/guide/production/index.md#defaults). This table says what each one does.

| | Behaviour |
|---|---|
| `timeout` | One deadline for the whole run, from waiting for a busy `conversationId` to saving history. It covers every model call, retry, tool, and structured repair. On expiry, the run throws `KaitTimeoutException`. `afterAgent` cleanup still runs first, so the call can return up to `cleanupTimeout` later. |
| Retried errors | Kait retries `RateLimitException` (429), and `ProviderException` with status 408, 409 or 5xx, or none (no response, a dropped stream, a reply without an answer). It never retries other 4xx, an OpenAI 429 for an exhausted quota (`insufficient_quota`, a `ProviderException` with status 429), or cancellation. It never retries a stream after its first `Token`, though held text under the experimental `streamOnlyAcceptedText` can still retry. It never retries a failure caused, anywhere in its cause chain, by an HTTP protocol error (`ProtocolException`), a refused certificate (`CertificateException`, `SSLPeerUnverifiedException`), or an interrupted read or write other than a socket timeout (`InterruptedIOException`), because sending the same request again fails the same way, or by an interrupted thread (`InterruptedException`, `ClosedByInterruptException`), which was asked to stop. If a provider sends `x-should-retry`, that header decides for a refused call, as in the official OpenAI clients. `true` retries any status, still at most `maxRetries` times. `false` retries none, a 429 included, which then is a `ProviderException` with status 429 (experimental `ProviderException.shouldRetry`). `openAi(...)` reports a 2xx reply it cannot read (another format, or over its size limit) with a `ProtocolException` cause, so it is asked once. The error thrown in the end carries the failures of the earlier attempts as `suppressed`. |
| Waits | Before retry n (from 1), the wait is drawn evenly from the upper half of a window. The window starts at 200 ms and doubles, to at most 5 s: 100 to 200 ms, then 200 to 400 ms, up to 2.5 to 5 s. If the provider sent a readable `retry-after-ms` or `Retry-After` on a failure that is retried anyway, the retry waits exactly that long instead, and `0` retries at once. A wait over 60 s (`maxRetryAfter`), or one that would end after the run's `timeout`, is not started. The call then fails at once with the provider's error, whose `retryAfter` names the wait. Neither wait header makes another failure retryable. |
| Count | With `maxRetries = 3`, a model call makes up to 4 provider requests. `maxProviderAttempts` caps requests per run, including requests made through the experimental `KaitRun.callModel` such as the summary call. |
| Position | The built-in retry is the innermost `wrapModelCall`. Your hooks, `modelCallLimitMiddleware`, and `listenerMiddleware` (one record) see one model call however many requests it took. `use(retryMiddleware(...))` replaces the built-in retry, at the position you register it. Only a retry middleware registered directly replaces it. One wrapped inside your own middleware adds a second retry around the built-in one, so set `maxRetries = 0` then. |
| Your own retry loop | Set `maxRetries = 0`. Otherwise each attempt of your loop makes up to `maxRetries + 1` provider requests. |

`modelCallTimeout` bounds each provider request. On a stream it bounds the wait for the provider's next chunk, not the
time your collector spends on each event, so a slow client cannot fail a fast provider. A request that runs over is
retried like a network failure. When the retries run out, the run throws `KaitTimeoutException` with
`perModelCall = true`. `timeout` still bounds the whole run.

To bound a call yourself, inside `wrapModelCall` or inside your own `ChatModel` implementation, use `withTimeoutOrNull`
and throw your own exception. Do not use `withTimeout`. Its `TimeoutCancellationException` is a `CancellationException`,
so the call is not retried. The run then fails with an `IllegalStateException` that says where it was cut off and has the
timeout as its cause (`CallbackTimeoutTest`), and the Ktor routes answer that with a plain 500. The same holds for a time
limit of your own in any hook, in a tool's `allow` check and in a `wrapToolCall` middleware. If the run's `timeout` has
expired as well by then, the run fails with its `KaitTimeoutException` instead.

A `withTimeout` inside a tool's handler is that tool's failure. The model reads a read's as an error result, and a
write's outcome is unknown (KAIT-E123).

`toolCallTimeout` (experimental, default none) bounds each run of a tool's handler, each retry with its own bound. A tool
declared with its own `timeout` uses that instead, under the same rules. The bound must be from 1 millisecond to 24 hours
(KAIT-E216). The policy gate, a person's approval, the wait for a slot and the waits between retries do not count.

A run of the handler that goes over is cancelled and fails with `ToolTimeoutException` (KAIT-E113). Whatever the handler
returns or throws after that is dropped, even from a handler that blocked without suspending. What happens next depends
on the tool:

- A read retries the timeout under its `ToolRetryPolicy.Transient` like any other failure. Otherwise it ends with
  KAIT-E113.
- A write retries it only under `Transient`, with the same idempotency key, arguments and operation.
- Any other write that runs over ends as `UnknownToolOutcomeException` (KAIT-E123) with the timeout as its cause, because
  it may have landed. Kait does not run it again on its own; the model can still ask for it again
  ([when a write can run twice](#when-a-write-can-run-twice)). In a durable turn it leaves its step started.

The run's `timeout`, cancelling the caller and a lost lease end the call as they would without the bound, even when they
come at the same instant. A timeout the handler runs into itself stays the tool's own failure.

A write whose handler returns within the bound is completed, with or without a bound, even when its caller was cancelled
while the handler ran. A write whose handler the cancellation stopped, or that returned after the bound, has an unknown
outcome.

The agent applies a tool's own `timeout`, so a tool exported through `kait-mcp` and called from outside an agent runs
without it. A tool added with `externalTool` or taken from an MCP server has none, and `toolCallTimeout` bounds that one.
`toolTimeoutMiddleware` bounds the whole call, retries and waits included.

Middleware or a tool can make a model call of its own during a run, for example when a guardrail asks a judge model. Make
that call with `currentCoroutineContext()[KaitRun]!!.callModel(request)` (experimental). It may use any model instance:

- The agent's `modelCallTimeout`, `maxRetries`, `maxProviderAttempts` and `withBudget` apply to it.
- `providerAttempts` counts it, and its usage is added to the run usage that `budgetMiddleware` checks.
- Your `wrapModelCall` middleware does not run on it, so an output guardrail that asks a judge does not re-enter itself.

`summarizationMiddleware` sends its summary request this way. A model you call directly with `ChatModel.complete` is not
metered. Calling `callModel` after the run ended throws `KaitConfigurationException` KAIT-E125.

## Advanced: middleware hooks

Each Kotlin snippet from here to the end of the page shows the imports that the ones above it do not.

Most applications never need middleware hooks. Use them when cross-cutting behaviour does not fit in ordinary Kotlin
around the agent. They hook into every step of the agent loop as plain suspend lambdas:

```kotlin
import dev.ryvn.kait.Message
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi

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

`before*` hooks run in registration order, `after*` hooks in reverse, and `wrap*` hooks nest with the first registered
outermost.

Tool retries happen inside the tool call, inside every `wrapToolCall` layer. `toolTimeoutMiddleware` is therefore an
overall bound on the whole call including its retry attempts and backoff, wherever it is listed. A read it times out ends
as an error result and is not retried, and a write it times out ends `Unknown` (`ReadToolTimeoutRetryTest`). The
experimental `toolCallTimeout`, or the tool's own `timeout`, bounds each attempt
(see [Time limits and retries](#time-limits-and-retries)).

Usage accounting follows what the run spent. Every provider response behind a `wrapModelCall` counts, however many times
the wrapper calls its handler. Usage that a wrapper adds to the response it returns, for example for its own side call,
counts too. Per field, the run is charged the provider total plus whatever the returned usage adds on top of the last
provider response, so a wrapper cannot hide provider tokens by returning less. A cached response returned without calling
the handler is charged exactly the usage it carries. For a cache hit that should cost nothing, return `usage = null` (or
`Usage()`).

What a call signalled belongs to the runtime too:

- A `wrapModelCall` may rewrite the message, but a `Length` finish reason or a refusal on the last provider response it
  got stands. A response rebuilt with `ModelResponse(message, usage)` therefore cannot run a truncated tool call or turn
  a refusal into an empty answer (`WrapModelCallGuaranteeTest`).
- A `wrapToolCall` may rewrite a result's text. After its handler ran, an `Unknown` outcome stays `Unknown`, a write
  keeps the outcome it ran with and an error flag that follows it, and the result answers the call it wrapped. Only a
  read's error flag and outcome are the middleware's to change.
- Every layer gets that settled result back from its handler, so a listener registered outside a rewriting middleware
  records the write's own outcome.
- If a middleware returns without calling the handler, nothing runs, and that result stands (`WrapToolCallOutcomeTest`).

Return only after the handler returned. A write whose handler is still running when the middleware returns or throws ends
`Unknown` (KAIT-E123), whatever the handler does later. A handler that has not started by then never starts
(`LeftBehindWriteTest`). A middleware may call its handler from a coroutine scope of its own: the model or tool still
runs under this run's budgets, limits, lease checks and record (`OffloadedHandlerTest`).

A tool call from a reply cut off at the output-token limit (`finishReason = Length`) never runs, because its arguments
may be cut off too. The loop answers it with an error result that asks the model to call again with complete arguments
(`ToolException` under `throwOnToolError`). The tool port of an experimental run scope refuses a call that a truncated
reply of that model step carried, as a `Rejected` result (KAIT-E114) (`TruncatedToolCallTest`). Arguments a strategy
copies out of a truncated reply into a call of its own are not recognised, so check `finishReason` before you use them.

For reusable middleware, implement the `AgentMiddleware` interface instead. Every hook has a no-op default, so you

override only what you need:

```kotlin
@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse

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

A reusable middleware may meet these lower-level types:

- A middleware contributes tools by overriding `tools`. Build the list with
  `ToolsBuilder<C>().apply { readTool<...>(...) }.build()`, or `add(tool)` an already built `Tool`.
- `wrapToolCall` receives a `ToolCallRequest` (`call`, `tool`, `runId`, `name`, `arguments`, `declaredIdempotencyKey`,
  `operationId`, `idempotencyKey`). Pass it to `handler` unchanged: a changed copy fails the run with `KAIT-E119`,
  because the gate approved the original.
- `operationId` is Kait-assigned (`runId:step:index`, with `%`, `:` and `@` in the run id written `%25`, `%3A` and `%40`)
  and is the `idempotencyKey` when the tool is declared with `WriteRepeat.NewWrite`. It is the same on a later attempt
  only when the run id is: in an experimental run scope opened with your run id, or an experimental `stream(..., runId)`
  given one. `invoke` and `stream` without a run id mint a new run id on every call, so there it changes on every retry
  (see [When a write can run twice](#when-a-write-can-run-twice)). In a child run scope, `runId` is the child's own id
  while `operationId` keeps the root scope's run id.
- `currentCoroutineContext()[KaitRun]` is the per-run scope: `runId`, a mutable `attributes` map shared by every
  middleware in the run, and `counter(name)`, both experimental. Prefix your keys so that they cannot collide with
  another middleware's.
- `ToolSpec` (`name`, `description`, `parameters` JSON schema) is how a tool appears in `ModelRequest.tools`.
- `GuardrailStage` (`Input`, `Output`) is `GuardrailTripwireException.stage`.
- `CleanupTimeoutException` (`KAIT-E107`) is thrown when `afterAgent` cleanup runs past `cleanupTimeout`.
- `RetryMiddleware`, `ModelCallLimitMiddleware`, and `ToolCallLimitMiddleware` are the classes behind the factories of
  the same names. Use the factories.

### What each limit counts over

Every limit counts over one of five scopes:

- A `call` is one model or tool call.
- A `reply` is the tool calls of one model reply.
- An `invocation` is one `invoke`, `stream`, `start` or `resume`. A resume starts it again.
- A `turn` runs from `start` to its end, over every pause and restart. For `invoke` and `stream` it is the invocation.
- A `storedKey` is every run, in every process on one execution store, for which your function returns the same key.

`agent.manifest()` (experimental) lists the limits that are set in `limits.declared`, each with its `scope` and `max`, and
with `because`, the reason you gave it. `limitTotal`, `toolCallLimitMiddleware(tool, maxToolCalls, because)` and
`budgetMiddleware(..., because = ...)` take one. It also stands at the end of the error of the call that the limit
stopped, after what Kait says of it: "The limit says: ...". In `tools[].approval` it says for each tool whether a person
is needed and whether the rule counts over the `call` or the `turn`. The limit of a middleware has a number after its
name, from 1 in the order they were added: the second cap on `search` is `toolCalls:search#2`.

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
| `maxToolOutputChars`, the text of one tool's output | `call` | `maxToolOutputChars` |
| `modelCallLimitMiddleware(maxModelCalls)` | `turn` | `modelCalls#n` |
| `toolCallLimitMiddleware(maxToolCalls)` | `turn` | `toolCalls#n` |
| `toolCallLimitMiddleware(tool, maxToolCalls)` | `turn` | `toolCalls:<tool>#n` |
| `budgetMiddleware(maxTokens)`, child agents included | `turn` | `budgetTokens#n` |
| `budgetMiddleware(maxCost)`, child agents included | `turn` | `budgetCost#n` |
| `budgetMiddleware(maxTokens, key)`, child agents included | `storedKey` | `budgetTotalTokens#n` |
| `limitTotal(max, key, amount)`, one tool's calls | `storedKey` | `total:<tool>#n` |
| `requireApproval(onlyWhen)` | `call` | under the tool |
| `requireApproval(because, onlyWhen)`, one tool's calls | `turn` | under the tool |
| `ToolRetryPolicy.Transient(maxAttempts)` and a tool's own `timeout` | `call` | under the tool |
| `toolTimeoutMiddleware`, `toolOutputLimitMiddleware` | `call` | the middleware's name only |
| `withBudget { }` | the block, in one process | no |
| `maxFileBytes`, one file a tool keeps | `call` | no |
| `maxFilesPerRun`, `maxFileBytesPerRun` | a run, over every resume of a turn | no |

Only the two with `storedKey` count over several turns, for one customer or one day:
[a limit over every run](#a-limit-over-every-run).

### A limit over every run

"At most 100.00 refunded per customer and day" and "at most 2 million tokens per customer and day" (experimental):

```kotlin
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.budgetMiddleware
import dev.ryvn.kait.core.createAgent
import java.time.LocalDate
import java.time.ZoneOffset

@OptIn(ExperimentalKaitApi::class)
fun refundAgent(model: ChatModel, store: ExecutionStore, bank: Bank) = createAgent<User>(model) {
    fun today() = LocalDate.now(ZoneOffset.UTC)
    executionStore = store
    tools {
        writeTool<Refund>(
            "refund", "Refunds an order.",
            allow = { _, _ -> ToolDecision.Allow },
            idempotencyKey = { refund, _ -> refund.id },
            limits = listOf(
                limitTotal(
                    max = 100_00,
                    key = { _, user -> "refund-cents/${user.customerId}/${today()}" },
                    amount = { refund, _ -> refund.cents },
                    because = "At most 100.00 is refunded to a customer in a day. Offer a voucher for the rest.",
                ),
            ),
        ) { refund, _, key -> bank.refund(refund.id, refund.cents, key) }
    }
    middleware {
        use(budgetMiddleware(maxTokens = 2_000_000, key = { user -> "tokens/${user.customerId}/${today()}" }))
    }
}
```

`key` names the total: what is counted, for whom, and in which period. Another date is another key, so nothing has to be
set back at midnight. `amount` is what the call counts, a whole number in the unit of `max`; a call with a negative one
does not run. Kait keeps the totals in the execution store, so they hold for every run and every process on it, over
pauses and restarts.

| The call | Its amount |
|---|---|
| starts | is held, in the change that records the start. A call that would take what is used and held over `max` does not run |
| completed | is used |
| failed, or was refused | is given back |
| has no known outcome | stays held until you [reconcile the call](https://ryvn-dev.github.io/kait/durable-steps/index.md#reconciling-a-started-step) |

- A call over the limit does not end the turn. The model reads first that the call did not run and nothing was done, then its
  amount and the maximum, that it should tell the user, and that it must not call again with a smaller amount or several
  smaller ones; then your `because`, as "The limit says: ...". It goes on from there.
- `because` is one text for every call that is refused, also for a customer who has some of the limit left. Write the rule
  and what to do instead, not what the customer had.
- Give every limit a `because` that names its period. The period is only in your `key`, which no text holds, so Kait's own
  text cannot say it. A model that is told no period may tell the user one of its own, such as "try again tomorrow".
- When the tool has a `requireApproval`, a call over the limit waits for a person, also where `onlyWhen` is false. The
  approver reads that it goes over in `PendingApproval.because`. An approved call counts, so later calls are refused or
  wait too.
- Tools whose `key` returns the same text share one total.
- A handler that returns a text such as "Error: ..." completed, so its amount is used. Throw `ToolException` when nothing
  took effect.
- Only a call with a step can be counted. `invoke`, `stream` and a run scope's `tools` port refuse a turn or a call that
  uses such a tool with [KAIT-E248](https://ryvn-dev.github.io/kait/errors/index.md#kait-e248); use `start`, or `callAfterApproval` in a run scope.
- Tokens are not held. The total is read before each request to the model, and what the request used is added after it, a
  failed one included as far as it is known. So requests that run at the same time can take the total over `maxTokens` by
  what they use, and a process that stops in a request leaves that one out. A total that is used up ends the run with
  [KAIT-E102](https://ryvn-dev.github.io/kait/errors/index.md#kait-e102).
- `store.limitTotal(key)` returns what is `used` and `held`, for a page of your own. Old totals stay in the store until you
  delete them: [Totals of limits](https://ryvn-dev.github.io/kait/stores/index.md#totals-of-limits).

Built-in middleware ships as factory functions:

- `retryMiddleware()` retries 429, 5xx and network failures with jittered backoff. It is already on by default through
  `maxRetries`, and never replays a stream after its first `Token`.
- `modelCallLimitMiddleware(maxModelCalls)` is a cost guardrail. It counts every logical model call per run. Built-in
  retries repeat only the provider call inside it, capped by `maxProviderAttempts`.
- `toolCallLimitMiddleware(maxToolCalls)` is a runaway-loop guardrail. It is counted per run, so one shared instance is
  safe across concurrent requests. `toolCallLimitMiddleware("search", maxToolCalls = 3)`, experimental, caps the calls of
  one tool, and naming a tool the agent does not have is KAIT-E216.

Register them with `middleware { use(retryMiddleware()) }`. [Production middleware](#production-middleware) covers
budgets, guardrails, tool limits, write checks, listeners, and summarization.

The run uses the state that hooks return. An `afterModel` hook that rewrites the assistant message controls the result
text and which tool calls execute. Removing tool calls blocks them, with no orphan tool results. An `afterAgent`
replacement is what `invoke` returns and `Completed` carries. History is committed before `afterAgent` hooks run, so
their rewrites never change saved history. Hooks see `RunEnd.Completed` only after the commit succeeds, and a failed
commit reaches them as `RunEnd.Failed`. A cancellation during the commit is not a failed commit: they see
`RunEnd.Cancelled` then, or `RunEnd.Failed` with a `KaitTimeoutException` when it was the run's `timeout`, as at any other
point of the run.

To reject an answer and ask the model again, call `reask` inside `afterModel` (experimental, opt-in; see
[API stability](https://ryvn-dev.github.io/kait/compatibility/index.md#stable-and-experimental-api)). The rejected answer never becomes part of the
conversation: it is not returned or saved, and its tool calls never run. Each re-ask costs a step and counts in usage.
After `maxReasks` (default 2) rejections, the run fails with `AnswerRejectedException` (`KAIT-E121`).

Until the run ends, the model still sees the rejected answer and the feedback where they were given: before every message
that came after them, such as a later tool call and its result. That holds even when a `beforeModel` hook replaces the
messages with copies. `beforeModel` itself does not see them.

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

By default, streamed `Token` events are delivered before `afterModel` runs, so a hook cannot retract them, and a `reask`
on a stream fails (`KAIT-E122`). Set the experimental `streamOnlyAcceptedText = true` and each answer's text is sent only
after `afterModel` accepted it, as the hooks left it. Tool events stay live. The trade is latency: text arrives when the
answer is complete instead of word by word.

An `afterAgent` rewrite is never streamed. `Completed` carries it, but tokens already sent and the history committed
before the hooks do not, so redact in `afterModel`, not `afterAgent`.

These behaviours can surprise you:

- Tokens reach the client before `wrapModelCall` and `afterModel` see the response, unless the experimental
  `streamOnlyAcceptedText = true` is set.
- Appending a user message in `afterModel` without the experimental `reask` fails (`KAIT-E122`), because it would never
  be answered. Removing or blanking the answer in `afterModel` or `afterAgent` also fails with `KAIT-E122` instead of
  returning an empty success. An `afterAgent` blanking fails the invoke, but the original answer was already committed to
  saved history.
- A middleware that wraps another must forward its `tools`, read once at build time. A tool not forwarded is silently
  missing.
- A `Deny` from `allow` or `restrictTools` does not pause the run. The model gets an error result and continues
  (`ToolDeniedException` with `throwOnToolError = true`).
- On `Agent<C>`, the second positional `invoke` and `stream` argument is always the context, which has no default, and
  the third the conversation id: `invoke(message, ctx, conversationId)`. With `C = String`, `invoke(message, "conv-1")`
  passes `"conv-1"` as the context, so name the conversation id there.
- A route you write yourself must namespace the client's `conversationId` under the authenticated principal, with a key
  no other principal can produce, as `kaitAgent` does. It must pass null for a null or blank id. The experimental
  `conversationIdFor(principalId, conversationId)` is one way
  ([Writing your own route](https://ryvn-dev.github.io/kait/guide/ktor/index.md#writing-your-own-route)).
- Typed context does not isolate tenants by itself. Passing a tenant in `Agent<C>` context scopes your `allow` checks and
  tool queries, but history is keyed by `conversationId` alone: two tenants that both use `"chat"` share one history.
  Namespace the id with the tenant (and the principal) yourself, for example with the experimental
  `conversationIdFor(principalId, conversationId, tenant)`. Or set the Ktor plugin's experimental `tenantOf`, so that
  every built-in route namespaces ids under the tenant and the principal.
- The same applies to durable work. An approval only permits the exact tenant it was bound to (`ApprovalBinding.tenant`),
  and idempotency keys should carry the tenant, as in
  `idempotencyKey = { input, context -> "${context.tenantId}:${input.orderId}" }`.

## Production middleware

The guardrails a production chatbot needs ship as more factory functions. Each one is ordinary middleware: register it
with `use(...)` and combine as many as you need. Share one instance across requests, because per-run state lives in the
run, never on the instance.

`budgetMiddleware` is in `kait-core`. The others are in the `kait-middleware` artifact (package
`dev.ryvn.kait.middleware`), which the default `kait` artifact already includes. Depend on
`io.github.ryvn-dev:kait-middleware:0.4.0-alpha.1` directly only if you assemble the modules yourself. Their exceptions,
`GuardrailTripwireException` and `ToolTimeoutException`, stay in `kait-api`.

| Factory | Module | Default | On a hit |
|---|---|---|---|
| `budgetMiddleware(maxTokens, maxCost, pricing)` | `kait-core` | no default; pass a limit | `BudgetExceededException` |
| `inputGuardrailMiddleware(name) { text -> }` | `kait-middleware` | none | `GuardrailTripwireException` before any model call |
| `outputGuardrailMiddleware(name) { text -> }` | `kait-middleware` | none | `GuardrailTripwireException` |
| `toolTimeoutMiddleware(timeout, perTool)` | `kait-middleware` | `onTimeout = ErrorResult` | error result the model sees, or `ToolTimeoutException` |
| `toolOutputLimitMiddleware(maxChars, perTool)` | `kait-middleware` | `onOverflow = Truncate` | truncated text with a notice, or an error result; a completed write stays successful |
| `listenerMiddleware(listener)` | `kait-middleware` | none | observes only |
| `toolSearchMiddleware { addAll(tools) }` (experimental) | `kait-middleware` | `maxResults = 5`, `ToolMatcher.Keywords` | a call to a tool that no search found does not run; [Many tools](https://ryvn-dev.github.io/kait/guide/tool-search/index.md) |
| `oldToolResultsMiddleware(keepExchanges) { readTool(...) }` (experimental) | `kait-middleware` | none: you pass `keepExchanges` | one line in place of each older result of those tools, in the request only; [Old tool results](https://ryvn-dev.github.io/kait/guide/old-tool-results/index.md) |
| `summarizationMiddleware(model, triggerTokens)` | `kait-middleware` | `keepMessages = 20`; at most `triggerTokens` of history in the summary request; the run's `maxRetries` and `modelCallTimeout` | older history replaced by one summary |

### Cost and content guardrails

```kotlin
import dev.ryvn.kait.TokenPricing
import dev.ryvn.kait.middleware.GuardrailResult
import dev.ryvn.kait.middleware.inputGuardrailMiddleware
import dev.ryvn.kait.middleware.outputGuardrailMiddleware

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

`budgetMiddleware` counts the run's usage against `maxTokens`, `maxCost` (priced by `TokenPricing`), or both. The budget
is a soft ceiling: it is checked before each model call and before tools run, and charged after a call. Every call
already in flight when the limit is crossed therefore completes. The overshoot is bounded by the calls in flight: one
model call when calls are sequential, as in the agent loop, and every parallel call on an experimental run scope's model
port that passed its check (`ParallelCallBoundsTest`). A final answer that crosses the limit is still returned.

When a provider reports no usage, the call is estimated with `TokenEstimator.Approximate` (about four characters per
token). The OpenAI provider reports no usage, never zeros, when a count is missing, negative or not an integer (`12.0`
and `"12"` read as 12). A call reported with 0 output tokens whose reply has text or tool calls keeps its reported input
and has its output estimated, here and in `withBudget`.

In an experimental run scope, the same two checks run on the scope's managed model port, through the same `beforeModel`
and `afterModel` hooks, against the scope's usage. They run before each `model.complete` or `model.stream` call and after
one whose response asks for tools. A run scope's usage is kept in memory, so a scope opened again in another process
starts from zero. A turn's is kept with the turn: a resume, in any process, goes on from it (`LimitScopesTest`).

For the agent's middleware, an experimental run scope is one run. `beforeAgent` runs once before the block. `afterAgent`
runs once after it and sees how it ended: `Completed`, `Failed`, `Cancelled`, or `Failed` with `KaitTimeoutException`
when the scope's deadline expired. A listener therefore sees the scope's run start and end, under the scope's run id.

Each model port call, `complete` or `stream`, runs between `beforeModel` and `afterModel` around the `wrapModelCall`
chain. The input guardrail, the output guardrail, summarization and your own policies therefore run there. The input
guardrail runs on the latest user message of each call, each distinct text once per scope. A reask asks again within the
same call and step, up to `maxReasks`.

A child scope runs its own `beforeAgent` and `afterAgent` under its own run id. It shares the root scope's usage, step
counter, deadline and attempt cap.

A scope does not have conversation history or a checkpointer. `beforeAgent` and `afterAgent` see no messages, the scope's
step counter and its usage, and a state they return is not used. The `Completed` result they see has empty text.
`afterModel`'s last new assistant message is what the port call returns, and its other message edits are dropped. A reask
on a streamed call is KAIT-E122 unless `streamOnlyAcceptedText` is set, as on `stream`.

`model.stream(request)` streams one model call as a cold flow. Each collection is a new call at the next step. It is
retried only before its first chunk, and cancelling the collector cancels the call.

To receive the scope's events, pass `runScope(context, events = { event -> ... })`. The collector gets `ToolStarted` and
`ToolFinished` events for tool port calls and `Token` events for streamed model calls, with child scopes, in one gapless
sequence under the root scope's run id. No terminal event is sent: the scope's return or throw ends it. The collector
runs inline, one event at a time, and an exception it throws fails the port call that sent the event. Nested `invoke`
runs, `callAfterApproval` and `KaitRun.callModel` send nothing to it.

To cap a strategy that composes several invokes, wrap it in
`withBudget(maxTokens = ..., maxCost = ..., pricing = ...) { ... }`. Every invoke inside, including parallel children and
nested scopes, charges one shared meter (nested limits both apply). So does a run started inside with the suspending,
experimental `RunRegistry.start`, or through the experimental `kaitRuns` routes under a `withBudget` around the request,
even after the block returned (`RunRegistryTest`, `RunObservationTest`).

`withBudget` is the same soft ceiling. It is checked before each provider call and charged after, so every call already
in flight when the limit is crossed completes. The overshoot is bounded by the calls in flight, one call when they are
sequential. It composes with per-invoke `budgetMiddleware` limits, and either can stop the work.

Both count what a failed attempt is known to have used. That is the usage the provider reported before it broke, or with
an answer that came after the run was cancelled. Otherwise it is an estimate, when the attempt had begun to answer or a
timeout or a cancellation cut it off. An attempt the provider refused, or that never reached it, counts nothing. A retry
is checked against the budgets again before it is sent (`FailedAttemptBudgetTest`, `BlockingCancelTest`).

Parallel calls do not overshoot the other bounds. `modelCallLimitMiddleware`, the tool-call limit and
`maxProviderAttempts` count a call before it starts, and the run deadline cancels the calls in flight
(`ParallelCallBoundsTest`).

The input guardrail checks the latest user message once, before the first model call. A tripwire throws and saves nothing
to history. An experimental run scope starts with no user message, so there the guardrail checks the latest user message
of each model port call instead, each distinct text once per scope.

The output guardrail checks every final answer (responses that call tools are skipped) and is never retried. Under
`invoke`, a blocked answer is never returned. Under `stream()`, the check runs after the response is complete, so its
tokens were already delivered, and the flow then throws instead of emitting `Completed`. If a client must never see
blocked text, set the experimental `streamOnlyAcceptedText = true`. Text is then held until the check passes, so a
blocked answer sends no `Token`.

Exception messages name the guardrail and your reason, never the checked text. A model call that a tool or middleware
makes with the experimental `KaitRun.callModel` skips every `wrapModelCall` middleware, so the guardrails, listeners and
`budgetMiddleware`'s pre-call check never see it.

### Tool timeouts, output limits, and write checks

```kotlin
import dev.ryvn.kait.middleware.toolOutputLimitMiddleware
import dev.ryvn.kait.middleware.toolTimeoutMiddleware
import kotlin.time.Duration.Companion.seconds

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

These limits act at the tool boundary. A timed-out tool is cancelled, and the model receives an error result it can react
to. `onTimeout = ToolTimeoutBehavior.Throw` fails the run with `ToolTimeoutException` instead. A result the handler
returned just as the limit ended is kept.

For a write tool that had not returned, the outcome is unknown either way. `Throw` surfaces
`UnknownToolOutcomeException` (KAIT-E123), and the error result carries `outcome = Unknown` and tells the model not to
do it again and to tell the user that it is not known whether it was done and has to be checked. The idempotency key to
check it by is in the exception, in the log and in [`store.openWrites()`](https://ryvn-dev.github.io/kait/durable-steps/index.md#reconciling-a-started-step).
Cancellation is cooperative, so blocking code must be interruptible, and side effects that already happened are not
undone. The run `timeout` still bounds the whole invoke and surfaces as `KaitTimeoutException`.

Name the tools in `perTool` as they are registered. Middleware cannot see an agent's tools when it is built, so an entry
that matches no tool is not refused there. The first call of a tool without an entry logs one WARN naming the entries
that match no tool offered to the model or called so far.

An agent already sends its model at most `maxToolOutputChars` of one output, and lets it
[read on](https://ryvn-dev.github.io/kait/guide/tools/index.md#a-long-output). The middleware sets a smaller limit, for all tools or for one, and the model cannot
read on in what it cut.

The output limit trims the result the model sees after the tool returns, with a notice that tells the model to call the tool
again with arguments that return less. It does not bound what the tool fetches. `onOverflow = ToolOutputOverflow.ErrorResult` replaces oversized output with an
error result. Error results are always truncated, in both modes, and the truncation notice itself can push the text past
`maxChars`.

A write tool whose call completed is never turned into an error. In both modes its result stays successful
(`outcome = Completed`). It is truncated (`Truncate`), or replaced (`ErrorResult`) by a notice that the write completed
and its output was too large. Neither notice nor a truncated write error asks the model to call the tool again
(`ToolOutputLimitMiddlewareTest`).

A handler that blocks its thread, as a JDBC or a blocking HTTP call does, runs to its end after a cancellation. Only then
does the run stop, and it starts nothing after it (`BlockingCancelTest`). To have a cancellation or a timeout interrupt
the thread, run such a call in `runInterruptible(Dispatchers.IO)`:

```kotlin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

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

A write interrupted this way has an unknown outcome, because the ledger may have booked it. A driver that ignores the
interrupt still runs to its end, so give it a timeout of its own as well, such as JDBC's `setQueryTimeout`.

The gate, not middleware, is the authorization boundary. A `wrapToolCall` can short-circuit a call it was allowed to see,
but it can never approve a call the gate denied.

A `writeTool` must pass `allow`, which receives the decoded input and the run context and returns `ToolDecision.Allow` or
`ToolDecision.Deny(reason)`. A rule for every tool goes on the agent:
`restrictTools("name") { request, context -> ToolDecision.Allow }`. Both run in the core gate before any `wrapToolCall`
middleware: the tool's own `allow` first, then each `restrictTools` rule in registration order. The first `Deny` stops
the call, and an `allow` or rule that throws denies the call.

A denied call never runs and never reaches `wrapToolCall`, so a caching middleware cannot answer it, and
`toolCallLimitMiddleware` does not count it. `onToolRejected` hooks still observe it. The model sees
`Error: tool call denied: <reason>`. With `throwOnToolError = true`, the run fails with `ToolDeniedException` instead.

Argument decoding is lenient about scalar types. A JSON number or boolean sent for a string field reaches the handler as
its text form, and a numeric string sent for a number field is parsed. Validate values that matter in the write check.

The full gate runs where the agent runs the call: in the loop and on an experimental run scope's ports. A tool called
outside them gets its own `allow` check and idempotency key, but no `restrictTools` rule and no middleware. That is a
call through the experimental `List<Tool>.asUnmanagedPort(...)` or a `ManagedTool` from `buildManaged` (both
experimental; kait-mcp's export uses them).

`allow` is a `suspend` function, so it can ask a person and wait for the answer. The wait counts against the run
`timeout` (120 seconds by default), and `toolTimeoutMiddleware` does not bound that wait. `invoke` and `stream` cannot be
paused, stored, and continued later. The experimental turns of `start` and `resume` can, for a write tool declared with
`requireApproval` ([approval by a person](https://ryvn-dev.github.io/kait/guide/approval/index.md)). In a run scope, the experimental
[durable step](https://ryvn-dev.github.io/kait/durable-steps/index.md) is the resumable boundary.

Side-effecting tools can dedupe retried runs on a key derived from the call (`ToolCallRequest.idempotencyKey`). Under
`WriteRepeat.NewWrite` the key is the operation id, which changes with every `invoke` or `stream` call and repeats
whenever a run id is reused (see [When a write can run twice](#when-a-write-can-run-twice)).

### Files a tool keeps

A tool that hands a file over with the experimental `toolFile` ([Files](https://ryvn-dev.github.io/kait/guide/files/index.md)) adds a second thing to keep
beside the run: the bytes. What is kept, where, and for how long:

| What | Where | Until |
|---|---|---|
| The part that names a file: id, length, type, name, run | In the tool's output, or in the user message it [came with](https://ryvn-dev.github.io/kait/guide/files/index.md#sending-files-with-a-message): the conversation's history, the stored step of the call, the turn's state | The conversation and the run are deleted. It holds no bytes. A part outlives its file: it records that a file was made, not that it is kept |
| The bytes, an agent without an execution store | `InMemoryFileStore`, 256 MiB by default | The store is over its size, when the files of ended runs go, the longest ended first; or the process ends |
| The bytes, an agent with a `JdbcExecutionStore` | The file tables of that database | `deleteFinishedRuns` deletes the run. Nothing deletes a run before you call it |
| The bytes, `fileStore = ...` of your own | Your storage | `deleteUnnamedFiles` finds the run gone |
| A file no result names: its call failed after the save, or the process stopped | The same store | `deleteUnnamedFiles`, once its run is finished or gone |

Schedule two calls, in this order, with every store that is not in memory: `deleteFinishedRuns(before)` and then
`deleteUnnamedFiles(executionStore, fileStore, savedBefore)`, each again while it returns its `limit`
([How long a file is kept](https://ryvn-dev.github.io/kait/guide/files/index.md#how-long-a-file-is-kept)). The first sets how long a download works: a file
never outlives its run, so a product that offers last month's files keeps last month's runs, or copies the files out.
The second costs one `loadRun` for each run that has files older than `savedBefore`; it was not measured.

Size the storage from `maxFileBytesPerRun` (64 MiB by default) times the runs you keep, and lower `maxFileBytes`
(16 MiB), `maxFilesPerRun` (32) and `maxFileBytesPerRun` to what your tools make; none of the three defaults was
measured as a need. The two limits of a run count the files the run names, also after a resume: a turn resumed in
another process starts from the files its stored steps and state name. A tool's file over a limit is an error result for the model, and nothing of
it is kept. A message's file over a limit is refused before the run starts (KAIT-E150).

Kait serves no file. Your download route checks its caller, passes the owner to `openFile`, and sends the stream as an
attachment with `X-Content-Type-Options: nosniff`: the name and the media type of a part are what a tool said, and a
model can make a tool write HTML.

### Tool retry

To retry a failed call within the same tool call, pass `retry = ToolRetryPolicy.Transient(maxAttempts, initialBackoff)`
to `readTool` or `writeTool`. It makes up to `maxAttempts` attempts including the first (default 3). Without it, a tool
runs once (`ToolRetryPolicy.Never`).

Before retry n (from 1), the wait is drawn evenly from the upper half of a window. The window starts at `initialBackoff`
(default 200 ms) and doubles, to at most 5 s, or `initialBackoff` when that is longer. By default that is 100 to 200 ms,
then 200 to 400 ms, up to 2.5 to 5 s.

```kotlin
import dev.ryvn.kait.ToolRetryPolicy
import kotlin.time.Duration.Companion.milliseconds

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

- Every attempt sends the same idempotency key, the one the tool derives, so the other system can tell a retry from a new
  write. A write tool with a retry policy needs a key function, because any attempt may have taken effect. Registering
  one with `repeat = WriteRepeat.NewWrite` fails with `KaitConfigurationException` KAIT-E209.
- A handler exception is retried. That includes a `ToolException`, which says the attempt had no effect, and an attempt
  that ran past its `toolCallTimeout` or the tool's own `timeout` (KAIT-E113).
- These are never retried: a denial, a configuration error, invalid arguments, an `UnknownToolOutcomeException` the
  handler throws, cancellation (a timeout the handler ran into itself included), fatal JVM errors, and a failure the
  provider retry also never repeats (protocol, certificate, interrupted I/O other than a socket timeout, an interrupted
  thread). An `InterruptedException` asks the work to stop, so the call ends after that one attempt.
- When the last attempt of a write fails with anything but a `ToolException`, the call ends `Unknown` (KAIT-E123).
  Reconcile by the key before you try again.
- A write whose last attempt threw `ToolException` after an earlier attempt failed some other way also ends `Unknown`.
  The `ToolException` says only that its own attempt did nothing, and the earlier one may have landed. A write ends
  `Failed` only when every attempt threw `ToolException`.
- A write that a `wrapToolCall` middleware left running, because it returned or threw before the handler did, has ended
  `Unknown`. No further attempt is scheduled, and one that was waiting, or whose start was being recorded, does not run
  (`LeftBehindWriteTest`).
- The retries happen inside the tool call, so `wrapToolCall` middleware, `toolCallLimitMiddleware` and listeners see one
  call however many attempts it took. They are separate from the
  [provider retries](#time-limits-and-retries) (`maxRetries`).

### Run observability

```kotlin
import dev.ryvn.kait.middleware.AgentListener
import dev.ryvn.kait.middleware.ModelCallRecord
import dev.ryvn.kait.middleware.RunSummary
import dev.ryvn.kait.middleware.ToolCallRecord
import dev.ryvn.kait.middleware.listenerMiddleware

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

`AgentListener` has four no-op callbacks: `onRunStart`, `onModelCall`, `onToolCall`, and `onRunEnd`, which also runs when
the run fails. The experimental `onToolRefused` is a fifth. It is called once for each tool call that a check, a person or a
limit refused before it ran (`ListenerRefusalTest`). `RunSummary.end` is `RunEnd.Completed`, `Failed(error)`, or `Cancelled`. Middleware
`afterAgent { state, end, context -> ... }` sees the same `RunEnd`, and state replacements are adopted only on
completion. Every record carries the `runId`, so you can tell records of concurrent runs apart.

Listeners observe only. Callbacks run inline, so keep them fast. A listener failure never changes the run unless you pass
`onListenerFailure = ListenerFailureBehavior.Throw`, for a mandatory audit sink. The failure goes to `onListenerError`,
and on a failed call it is also attached to the original error as suppressed. A listener that is told of a call that
failed, or whose run is over, is stopped after 10 seconds.

Each model call is recorded once, with its duration, usage, and error. The built-in retries run inside that call, so an
attempt that fails and is retried successfully is not recorded on its own. `call.attempts` counts the provider attempts
behind the call (retries and the final attempt included), and the duration covers every attempt.

`ToolCallRecord.outcome` says how a tool call ended (`Completed`, `Failed`, `Rejected`, `Cancelled` or `Unknown`). It is
the outcome the call's `ToolFinished` event has.

Cancellation always propagates and is not recorded as a failed model call or a failed read. `onRunEnd` still reports
`RunEnd.Cancelled`. The run `timeout` is a failure, not a cancellation:

- A model call it cuts off is recorded as failed, with the `TimeoutCancellationException` as its error.
- A read it cuts off is recorded as `Cancelled`.
- `onRunEnd` and `afterAgent` see `RunEnd.Failed` with a `KaitTimeoutException`.

A started write that a cancellation or the `timeout` cuts off is recorded as `Unknown`, because it may have taken effect,
and one whose handler was not called yet as `Cancelled`. A write with a step of its own, as in a turn, keeps its known
outcome when its handler had already ended and that end was recorded.

`onToolCall` is called after every `wrapToolCall` middleware returned, those outside the listener too. Where an execution
store keeps how the call ended, it is called once that end is recorded, and `duration` does not include the recording.
The outcome is `Unknown` for a write, or a call after approval, whose end the store did not take, or whose start may be
stored although recording it failed. When a middleware throws after a write's handler returned, the outcome is
`Completed`, with the exception in `error`. A read whose middleware fails that way is `Failed`
(`ListenerCutOffToolTest`).

To see afterwards what one run did, print its run record, `store.runRecord(runId)`: what may have landed, and what to do
next ([What happened to this run?](https://ryvn-dev.github.io/kait/durable-steps/index.md#what-happened-to-this-run)). The run is a turn or a run scope that an
execution store keeps.

To send runs, model calls and tool calls to OpenTelemetry as spans without content, pass `openTelemetryListener`
(experimental, in `kait-otel`) to `listenerMiddleware`. For metrics, pass `openTelemetryMetrics` (experimental, in the
same module). See [Tracing with OpenTelemetry](https://ryvn-dev.github.io/kait/guide/tracing/index.md).

Kait also logs through the SLF4J API, with no binding of its own, so
the lines go wherever the application's logging sends them. Each line
names the run id when it is known and the KAIT code when there is
one. Kait writes no message text, tool arguments or results, headers,
API keys or idempotency keys into the line itself. Most WARN and ERROR
lines also attach the exception, which is logged with its own message:

- The message of KAIT-E123 contains the write's idempotency key, because that is what you ask the other system about. If
  your key function builds keys from customer data, such as a customer number or an email address, that data reaches your
  logs. Build the key from an opaque id instead, or from a keyed hash (HMAC) of that data, which stays the same when the
  request is repeated. Otherwise protect these logs as customer data.
- An exception of your own code, of the database driver or with a
  provider's error text in it says what its author wrote, which can
  quote an argument. `openAi(...)` removes its API key from a provider's
  error text.

The lines are:

| Level | Logger | When |
|---|---|---|
| ERROR | `dev.ryvn.kait.ktor.KaitRoutes` | A built-in route answers a failure with a 500; the cause is attached |
| WARN | `dev.ryvn.kait.core.AgentBuild` | An agent with a write tool was built on an execution store without run leases, such as a wrapper written as `ExecutionStore by inner`, once per agent built ([wrapping a store](https://ryvn-dev.github.io/kait/stores/index.md#wrapping-a-store)) |
| WARN | `dev.ryvn.kait.core.RetryMiddleware` | A model call failed on every retry attempt |
| WARN | `dev.ryvn.kait.core.ToolCalls` | A tool call failed on every attempt of its retry policy |
| WARN | `dev.ryvn.kait.core.ToolCalls` | A tool call failed and the model reads an error result (it threw, timed out, was cancelled while its run was active, or a write's outcome is unknown), once per call, unless the line above was logged for it or the experimental `onToolError` hook is set; the cause is attached unless it is a `ToolException` |
| WARN | `dev.ryvn.kait.core.ToolCalls` | The model asked to read on in a cut output, and the execution store does not read the outputs it keeps (KAIT-E251) |
| WARN | `dev.ryvn.kait.core.MessageFiles` | A file of an earlier message is no longer in the file store, so a model request went without it, once per file in a run; the keys `runId`, `fileRunId` and `fileId` name it |
| WARN | `dev.ryvn.kait.core.DurableSteps` | The block of a durable step with a `retry` policy failed on every attempt, so the step stays started; the cause is attached |
| WARN | `dev.ryvn.kait.core.DurableSteps` | The block of a read step with a `retry` policy failed on every attempt, so the step is recorded as failed; the cause is attached |
| WARN | `dev.ryvn.kait.core.DurableSteps` | The store failed while a step's outcome or a run event was recorded, before each new try; the cause is attached |
| WARN | `dev.ryvn.kait.store.jdbc.JdbcTransactions` | The database aborted a store transaction because of another one, each time |
| WARN | `dev.ryvn.kait.middleware.ListenerMiddleware` | The first failure of a listener given no `onListenerError` |
| WARN | `dev.ryvn.kait.middleware.ToolTimeoutMiddleware` | A `perTool` entry matches no tool offered or called so far, once per middleware, at the first call of a tool without an entry |
| WARN | `dev.ryvn.kait.middleware.ToolTimeoutMiddleware` | A write ran past its limit, so its outcome is unknown; the keys `tool` and `key` name it |
| DEBUG | the retry loggers above, `dev.ryvn.kait.openai.OpenAiChatModel` | Each retry, with its attempt and wait |

### Long conversations

```kotlin
import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.middleware.summarizationMiddleware

val summarizer = openAi("gpt-6-luna")

val agent = createAgent {
    model = openAi("gpt-6-luna")
    checkpointer = InMemoryCheckpointer()
    middleware {
        use(summarizationMiddleware(summarizer, triggerTokens = 60_000))
    }
}
```

Before each model call, if the estimated history reaches `triggerTokens`, one summary replaces the older messages. At
least the last `keepMessages` (default 20) are kept, starting at a user message so that tool calls stay paired with their
results. Token counts are estimates (`TokenEstimator.Approximate` by default). For an exact tokenizer, pass your own
`estimator`.

The summary comes from the model you pass explicitly. It is never streamed as tokens, its usage is added to the run, and
the compacted history is what the checkpointer saves.

The summary request holds at most `triggerTokens` estimated tokens of history, so a history that is far over the trigger
does not overflow the summary model. The oldest messages over that are left out, an earlier summary last, and one WARN
line says how many. The experimental overload with `maxSummaryInputTokens` sets another bound, for a summary model with a
smaller context window.

A summary call that fails fails the run and leaves stored history untouched. So does a summary that is empty, was cut off
at the output limit or was stopped by a content filter (KAIT-E301). For those, raise the summary model's output limit,
lower `maxSummaryInputTokens`, or pass another model. A summary whose finish reason is `Unknown` is used.

The summary call goes through the experimental `KaitRun.callModel`, so the agent's `maxRetries`, `modelCallTimeout`,
`maxProviderAttempts` and `withBudget` apply and `providerAttempts` counts it. An attempt over `modelCallTimeout` is
retried, then the run throws `KaitTimeoutException` with `perModelCall = true`.

If the kept messages alone are still over the trigger, the run does not compact again while it stays over. It compacts
again after history drops under the trigger and grows back.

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

If the provider truncates output (`finishReason = Length`), plain `invoke` returns the partial text with
`result.finishReason == FinishReason.Length`. Check it before you treat the text as complete. The tool calls of a reply
that ended with `Length` are not executed, and the model gets an error result instead. No other finish reason marks a
reply as cut off, and a call that a strategy of your own builds from a cut-off reply runs
([limitations](https://ryvn-dev.github.io/kait/limitations/index.md#tools-and-concurrency)). Where a typed answer is expected, a reply cut by a content filter
[ends the run](https://ryvn-dev.github.io/kait/guide/structured-output/index.md#how-the-reply-is-checked).

## When a write can run twice

A duplicate write, such as a second refund or booking, comes from a tool that is called again: after a retry, a timeout,
a restart, or a model that asks twice.

Kait does not guarantee that a write tool runs at most once. It hands the handler an idempotency key
(`writeTool(...) { input, context, key -> }`) so that the other system can tell a repeat from a new write. Only that
system can make the effect happen once.

Every write tool chooses its key:

- `idempotencyKey = { input, context -> ... }` derives it from the call, so it depends only on what you derive it from.
- `repeat = WriteRepeat.NewWrite` says a repeated call is a new write, and Kait keys the call itself.

Under `WriteRepeat.NewWrite`, the key depends on where the call runs:

- In a run, it is the operation id, `<run id>:<step>:<index>`: the run id, the model step (from 0) and the call's place
  in that step (from 0).
- On an experimental run scope inside `durableStep`, it is `<run id>:<step id>@<version>:<step>:<index>`.
- Outside a run, through an experimental `ManagedTool` from `buildManaged`, it is `external:<name>:<random UUID>`, new on
  every call.
- For a tool exported with kait-mcp's `kaitTools`, it is such a key too, unless the request carries a key of the form an
  imported write sends. Then it is `<name>:<that key>`, the same when the caller repeats the call.

Tools imported with kait-mcp's `mcpTools` are registered with `WriteRepeat.NewWrite`, unless `idempotencyKeys` gives the
tool a key function of its own. An imported write sends a SHA-256
of the key Kait hands it, in a run the operation id, as `sha256:<hex>` in the `tools/call` request's `_meta` under
`dev.ryvn.kait/idempotencyKey` (`McpPeerTest`). The run id, which can name the user and tenant, therefore never reaches
the server. That is a Kait convention, not part of MCP, so the server tells a repeated call from a new one only if it
reads that key, as a tool exported with `kaitTools` does. Without a key function that key is new in every turn, so it does
not help when the user asks again in a later message. With one the server gets the same key each time
(`McpRepeatAfterUnknownTest`).

A write can be made more than once in these cases:

| Case | What runs again | `WriteRepeat.NewWrite` key on the repeat | Key function's key on the repeat |
|---|---|---|---|
| The write ends `Unknown` (it timed out, or threw something other than `ToolException`), and the model calls the tool again, in the same turn or in a later one because the user says "I see nothing, do it again". In `invoke` and `stream` always; in a turn of `start` only where it does not find the earlier request, as said below the table | the handler, at a later model step or in another run | new: the step or the run changed, `<run>:0:0` then `<run>:1:0` | the same, when derived from the same input |
| The tool has `retry = ToolRetryPolicy.Transient(...)` | the handler, up to `maxAttempts` times within one call (`UnknownWriteOutcomeTest`) | none: a write tool with a retry policy needs a key function (KAIT-E209) | the same on every attempt |
| The HTTP client in your handler sends a request again by itself, as some do after a connection failure | the request, inside one run of the handler: Kait does not see it | the same, if the request carries it | the same, if the request carries it |
| A client retries a turn that failed after the write: a provider error, a timeout, or a crash before the turn's history was saved (history is saved at turn end) | the whole turn | new: `invoke`, and `stream` without a run id, mint a new run id on every call | the same, when derived from the same input |
| Two turns on one conversation run at once | both turns, and both writes take effect; one history save fails with KAIT-E124 and that turn's messages are not saved (`SqliteConcurrentConversationTurnsTest`) | different: two run ids | the same, when the inputs match |
| A plain `tools.call(...)` in an experimental run scope, after a restart or from two processes running the same store run id (`TwoProcessTest`); also calling it again with the same step and index in one scope | the call: nothing about it is recorded | refused before it runs (KAIT-E218) when the scope has an execution store and the call is outside `durableStep`; otherwise the same, since the run id is yours and `<run id>:<step>:<index>` repeats | the same |
| A reconciler records a result for a Started (experimental) durable step whose owner is still running it, and the work is run again after that record (`SqliteLiveOwnerReconcileTest`) | the owner's block still runs to its effect, and its own record fails with KAIT-E126; whoever runs the work again (a new step version, a person) repeats it | new: a new step version gets a new operation id | the same, when derived from the same input: the other system deduplicates |

Turn off such repeats of the HTTP client for writes, or send the key in a form that the other system honours.

An unknown write tells the model not to do it again. In `invoke` and `stream` nothing in Kait enforces that: the next call of
the tool reaches your handler as any other does. A turn of `start`, `resume` or `streamTurn` (experimental) does not send a
write while an earlier request for it is unsettled. It finds that request in two ways:

- An earlier model step of the same run called the same tool with the same arguments.
- An earlier model step of the same run, or another run that is not finished, called the same tool under the same key of the
  tool's own key function. The other arguments do not matter. A key that Kait made is never used for this.

So a `WriteRepeat.NewWrite` write is still sent again in the next run, and in the same run with other arguments. A call that a
person approved is sent too.

The model then tells the user that the earlier request is being checked. Kait checks nothing itself, so make that true:
`onToolRejected` hears which run, step and version it is, a warning is logged, and
[`store.openWrites()`](https://ryvn-dev.github.io/kait/durable-steps/index.md#reconciling-a-started-step) lists the write. A person or a job has to settle it with
`reconcileCompleted` or `reconcileFailed`; until then each such repeat is refused. After that the write can go out again, also
after `reconcileCompleted` (`RepeatAfterUnknownTest`).

The same key helps only as long as the other system remembers it. For a write that must not be repeated, two guards hold over
turns, processes and restarts (experimental):

- **A record under the id of the business operation**, inside the handler: [`recordedWrite`](https://ryvn-dev.github.io/kait/guide/record-a-write/index.md#one-write)
  for another system, [`transactionStep`](https://ryvn-dev.github.io/kait/guide/record-a-write/index.md#a-change-in-your-own-database) for your own database. Take
  the run id from the operation, such as `refund-42`. The key that the handler gets is no such id under
  `WriteRepeat.NewWrite`, where it is new for each call. This works with `invoke` and `stream` too. In a turn of `start` a
  lost answer leaves two open steps, the turn's and the record's. When the tool has a key function, a new run reads the
  recorded answer or makes the write again only once both are settled.
- **A limit of one for that id** on the tool of a durable agent: `limitTotal(max = 1, key = { refund, _ -> "refund/${refund.id}" },
  amount = { _, _ -> 1 })` ([a limit over every run](#a-limit-over-every-run)). A write with an unknown outcome keeps its hold
  until you reconcile it, so a second call does not run. When the turn finds the open request as above, the model reads that it
  is being checked. Otherwise it reads that the call did not run and nothing was done.
  That is about the second call only: say in `because` that an earlier request may have gone through. `invoke` and `stream`
  refuse such a tool, and an imported MCP tool takes no limit.

A write that completed is not reported as failed, so the model is not invited to repeat it. `toolOutputLimitMiddleware`
keeps a completed write successful whatever the size of its output, with a notice that says the write happened
(`ToolOutputLimitMiddlewareTest`).

No `wrapToolCall` middleware can change a write's outcome after it ran; it may change only the text
(`WrapToolCallOutcomeTest`). An unknown write stays `Unknown` and a completed one `Completed` in its `ToolFinished`
event, the result the model and the caller get, and the experimental durable steps and approval calls. A middleware that
ends while the write still runs leaves it `Unknown` (`LeftBehindWriteTest`).

When the key changes, a system that drops repeated keys cannot tell
the repeat from a new write. Give a write tool a key derived from the
business intent (an order id, the id of a confirmed booking), not from
the request or the run.

When the key collides, two different writes share one key. The `WriteRepeat.NewWrite` key repeats whenever a run id is
reused. Two different turns streamed with the experimental `stream(message, context, runId, conversationId)` under one
run id give their first writes the same key, `<run id>:0:0`. A system that drops repeated keys then drops the second,
legitimate write or returns the first one's result. Pass a new run id for each turn. Two child scopes of one experimental
run scope that name the same step and index also share one key, because a child keeps the root scope's operation ids.

A resumed experimental run scope can name a different write at a step and index an earlier process already used, because
the strategy, or the model behind it, decides again. Under `WriteRepeat.NewWrite`, the new write gets the old write's
`<run id>:<step>:<index>`. A system that drops repeated keys answers it with the old write's result, and the run reports
success for a write that never happened. Within one process Kait refuses that reuse (KAIT-E215), but it keeps nothing
about it in the store.

A run scope opened with an execution store therefore refuses a `WriteRepeat.NewWrite` write tool, called through its tool
port outside `durableStep`, before the tool runs: `KaitConfigurationException` KAIT-E218. Pass a key function or call the
write inside `durableStep`. A scope without a store keeps `<run id>:<step>:<index>`.

Inside `durableStep`, the operation id is `<run id>:<step id>@<version>:<step>:<index>`, so a step rerun under a new
version, or another step at the same step and index, gets its own key. That key does not stop a repeat. The step's record
in the execution store does, because a completed step never runs its block again. One collision remains
(`ResumedOperationIdTest`): a key function's key is passed on as it is, so one not derived from the write's arguments can
name two writes.

Only the experimental `durableStep` and `callAfterApproval` refuse to run work again. They record the intent in the
execution store before the effect:

- An attempt that finds it Started, with no recorded outcome, throws KAIT-E126 instead of running it.
- A recorded result is returned without running it. A durable step bound to other input than the call's `boundTo` throws
  KAIT-E133 instead of returning it.
- A Failed durable step does not run again either, but a Failed record does not show that the effect did not happen
  ([Durable steps](https://ryvn-dev.github.io/kait/durable-steps/index.md)).

The block of a `readStep` runs again until its end is recorded, so a write in it is refused (KAIT-E146). Everything else
in this section runs again, and the key is the only defence: reconcile an `Unknown` by its key before you try again.

A Started step may belong to a process that is still running it. Outside a run lease, an execution store records no
owner, lease or heartbeat, so a run listed by `listResumableRuns` may be in progress elsewhere. A run created inside
`withRunLease` (experimental, see [Run leases](https://ryvn-dev.github.io/kait/durable-steps/index.md#run-leases)) is held by one worker at a time, and a later
lease never enters a step an earlier one left started.

A recovery job that reconciles such a step (asks the other system, finds nothing yet, records it as failed) wins the
record. The owner's effect happens anyway, and the owner's `completeStep` fails with KAIT-E126. Run recovery only by the
numbered procedure in [Reconciling a started step](https://ryvn-dev.github.io/kait/durable-steps/index.md#reconciling-a-started-step). Reconcile only runs
whose owner you know is gone, or steps whose `StepRecord.Started.startedAt` is older than a bound you choose that exceeds
your longest step. Send the same idempotency key on any retry.

A turn whose own write got no answer throws KAIT-E126 at once, while the other system may still be working on the call. A
job that then finds nothing
[records nothing and asks again later](https://ryvn-dev.github.io/kait/durable-steps/index.md#when-the-other-system-has-no-record-of-it).

## A run that 0.2 left answered and unfinished

0.2.0-alpha.1 and 0.2.0-alpha.2 could leave a turn stuck for good. The turn wrote, saved its conversation with the
answer, and then the store failed, or the process stopped, before the finish of the run was stored. With any middleware
of your own, a guardrail or an `afterModel` hook as much as an `afterAgent` hook, every `resume` of it throws KAIT-E106.
Later versions finish such a turn on `resume` unless an `afterAgent` hook may have run. A run that is already stuck stays
so, because its record says that hooks were running and cannot say that there were none. You recognise one by all of
these:

- `listResumableRuns` lists it, with status `Running`, long after its
  caller got the answer or an error;
- its state has `"phase":"committing"` and `"cleanup":true`, and
  `StoredRun.outcomeUnknown` is empty, so no write is open;
- the conversation named in its state ends with the turn's answer, the
  one in `exception.result` of the KAIT-E106;
- that exception says "its afterAgent hooks were running".

If the agent had an `afterAgent` hook or a `listenerMiddleware`, first check what the hook does and make it right by
hand, because it may have run in part. If it had none, nothing is missing. Then call `store.finishRun(runId)`
(experimental). It gives up three things:

- The run's own copy of the history and the answer, of which only the owner is kept. Make sure the conversation has them
  first.
- Every later `resume` of the run, which gets `RunFinished`.
- Any `afterAgent` hook that did not run, which will never run for this turn.

The run's steps and approvals stay readable, the conversation is not touched, and the
next turn on it starts as usual (`EarlierVersionStuckRunTest`).
