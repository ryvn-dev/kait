# Ktor error mapping

> Kait 0.4.0-alpha.1. All pages: https://ryvn-dev.github.io/kait/llms.txt

The built-in JSON and SSE routes map a run failure to an HTTP status and a structured error body
`{error: {type, message, retryable, code}}`.

## At a glance

| Part | What it covers |
|---|---|
| [Status or event](#status-or-event) | Which failures have an HTTP status, and which arrive on the stream |
| [KAIT codes](#kait-codes) | Status, error type and `retryable` of each code |
| [After a write ran](#after-a-write-ran) | Why no failure is retryable any more |
| [Requests refused before a run](#requests-refused-before-a-run) | 400, 401, 413, 415 and 500 |
| [Turn routes](#turn-routes) | The reasons of KAIT-E126, when to resume, and a request sent again with its key |
| [Run routes](#run-routes) | KAIT-E128 to KAIT-E131 |

## Status or event

The SSE route (`/chat/stream`) answers 200 to every request it accepts. It sends every run failure as the same body in
its terminal `error` event, including one before any model call (a configuration error such as KAIT-E210). The event
body has no status field: use its `type`, `retryable` and `code`, which match the table of KAIT codes on this page.

Only a request the route rejects before the run starts gets the JSON body with its status:

- 400 for a body that is not a valid chat request
- 401 without a principal
- 413 for a body or message over the plugin's limits
- 415 without a JSON Content-Type
- 500 when the principal resolver fails

Cancellation and client disconnect produce no error body or event.

An SSE stream whose run fails with an exception, an `IOException` included, ends with an `error` event. When writing to
the client fails, the client has left, and the stream ends without one.

## KAIT codes

Explicit mappings by KAIT code:

| Code | HTTP | Error type | Retryable (no write ran) |
| --- | --- | --- | --- |
| KAIT-E101 | 422 | limit_exceeded | false |
| KAIT-E102 | 422 | limit_exceeded | false |
| KAIT-E103 | 504 | timeout | true |
| KAIT-E104 | 500 | tool_error | false |
| KAIT-E105 | 502 | structured_output | false |
| KAIT-E106 | 500 | checkpoint_failed | false |
| KAIT-E111 | 422 | budget_exceeded | false |
| KAIT-E112 | 422 | guardrail_tripwire | false |
| KAIT-E113 | 504 | tool_timeout | true |
| KAIT-E114 | 403 | tool_denied | false |
| KAIT-E117 | 422 | model_refusal | false |
| KAIT-E121 | 422 | answer_rejected | false |
| KAIT-E123 | 409 | unknown_outcome | false |
| KAIT-E124 | 409 | conversation_version_conflict | false |
| KAIT-E126 | 409 | execution_conflict | false |
| KAIT-E128 | 410 | event_gap | false |
| KAIT-E129 | 409 | run_conflict | false |
| KAIT-E130 | 409 | run_cancelled | false |
| KAIT-E131 | 503 | run_capacity | true |
| KAIT-E139 | 404 | approval_not_found | false |
| KAIT-E140 | 422 | arguments_rejected | false |
| KAIT-E301 | 502 | provider_error | depends |
| KAIT-E302 | 429 | rate_limited | true |

`KtorErrorTableTest` checks every row of this table against the experimental `kaitHttpError`.

### KAIT-E301 and rate limits

`KAIT-E301` is retryable when the provider status is absent, 408, 409 or 5xx, unless the provider answered that itself
with `x-should-retry`. Otherwise it is not retryable, the same rule `maxRetries` follows. A rate limit is `KAIT-E302`.
An HTTP 429 that `openAi(...)` reads as an exhausted quota (`insufficient_quota`) is `KAIT-E301` with status 429, not
retryable, because sending it again fails the same way.

### Limits and budgets

| What was reached | Code | Error type |
| --- | --- | --- |
| `maxSteps` of one run | KAIT-E101 | limit_exceeded |
| `maxProviderAttempts`, or a call limit such as `modelCallLimitMiddleware`, of one run | KAIT-E102 | limit_exceeded |
| `budgetMiddleware(maxTokens, key)`: the tokens of every run with the same key | KAIT-E102 | limit_exceeded |
| `budgetMiddleware(maxTokens, maxCost, pricing)` of one run, or a `withBudget` block | KAIT-E111 | budget_exceeded |

The body of KAIT-E101 says "Simplify the request.". KAIT-E102 stands for a limit of one run and for a total over runs, and
its body says what to do about each:

> The agent reached a configured limit. If it is a limit of one run, simplify the request. If it is a total over several
> runs, the total is used up: a simpler request is refused too, until the total's next period.

The body does not tell the two cases apart. The message of the exception does. It names the limit: `budgetTotalTokens#1`
for a total. The next period begins when your `key` function gives another key. For an answer of your own, compare
`store.limitTotal(key).used` with your `maxTokens` before the run
([A limit over every run](https://ryvn-dev.github.io/kait/production/index.md#a-limit-over-every-run)).

### The `Retry-After` header

A 429 carries a `Retry-After` header with the provider's delay (`RateLimitException.retryAfter`) rounded up to whole
seconds. When the provider gave none, the 429 has no header, and clients use their own backoff. A 503 carries a
`Retry-After` of 1 to 5 seconds, drawn for each answer so that clients refused together do not come back together. A
retryable 409 `turn_running` or `step_running` carries one of 1 to 60 seconds ([`StepRunning`](#steprunning)). The SSE
`error` event, sent in a 200 response, has no header.

### The `runId` field

Once a run exists, the error body also names it in the experimental `runId` field, as the route's other answers name it.
On the run and turn routes that is the run id from the path, and on `/chat/stream` the run of the last event sent. The
field is absent before any run exists, on a 404, on a start refused at capacity (KAIT-E131), and on a chat `POST`, whose
run id the route learns only from a successful answer.

### The `why` and `since` fields

A body of type `unknown_outcome` or `step_running` also says why it is not known whether the write took effect and when it
began, in two experimental fields. Each is absent when the server does not know it (`UnknownWriteHttpTest`).

| `why` | What it says |
| --- | --- |
| `no_check` | the write gave no answer, and nobody asked the other system |
| `nothing_found` | the other system was asked and knows nothing of it, which does not say that it did not happen |
| `check_failed` | asking the other system failed |
| `still_running` | the worker that started the write may still be making it |

`since` is an instant such as `2026-01-05T10:00:00Z`. The body holds no idempotency key and nothing that a failed check
said. Your own code reads them on the server, from `openWrites` or from the exception
([Reconciling a started step](https://ryvn-dev.github.io/kait/durable-steps/index.md#reconciling-a-started-step)). There is no route that settles a write.

### Every other code

Every other KAIT code (KAIT-E107, KAIT-E118 to KAIT-E120, KAIT-E122, KAIT-E125, KAIT-E127, KAIT-E132 to KAIT-E135,
KAIT-E137, KAIT-E138, KAIT-E143, KAIT-E146 to KAIT-E149, KAIT-E207, KAIT-E209 to KAIT-E223, KAIT-E248 to KAIT-E250,
KAIT-E252 to KAIT-E255, KAIT-E259) falls back by outcome. Configuration errors return HTTP 500 with error type `configuration_error`, and other failures
return HTTP 500 with error type `kait_error`. Both are not retryable and keep their KAIT code in the body. A failure
that is not a Kait exception returns HTTP 500, error type `internal_error`, no code, and no internal detail.

### After a write ran

The Retryable column is for a request in which no write tool's handler was called. Once one was, the built-in JSON and
SSE routes answer every failure with `retryable: false`, whatever its code, because repeating the request could repeat
that write. They add to the message that a write already ran. Status, type and code stay as in the table. A client that
repeats only retryable requests therefore never repeats a write that ran (`RetryableAfterWriteTest`,
`Alpha1AuditRetryableAfterWriteTest`). A failure before any write, such as a rate limit on the first model call, keeps
its `true`, and a read tool does not change it.

### In a route of your own

The routes learn whether a write ran from the experimental `WriteCallRecorder` they install around the run. To give your
own route that maps errors with `kaitHttpError` the same rule, run the agent under a `WriteCallRecorder` and call
`kaitHttpError(error, afterWrite)`. A write in a coroutine that does not inherit the request's context is not seen. A
`RunRegistry` run records its own writes and tells them to the `kaitRuns` observer that gets its failure, so that
failure is not retryable either. An unknown write outcome is reported separately as `KAIT-E123` and is never marked
retryable.

## Requests refused before a run

These failures end a request before a run starts, and none of them is retryable:

- A POST whose Content-Type is not `application/json` (parameters such as `charset` are fine) returns HTTP 415
  `unsupported_media_type`. This holds on every built-in POST route, a resume without a body included, and is checked
  before anything else.
- Missing authentication returns HTTP 401 `unauthorized` (unless anonymous access is allowed). So does a request whose
  tenant resolves to nothing when the plugin's `tenantOf` is set.
- A body over the plugin's `maxRequestBytes` (1 MiB by default), by its Content-Length or once that many bytes were read,
  returns HTTP 413 `payload_too_large` with code `KAIT-E141`. So does a `message` over `maxMessageChars` (100000
  characters by default). This holds on every route that reads a body, decisions included.
- A body that is not a JSON object, a missing or non-string `message`, a `conversationId` that is neither a string nor
  null, a blank message, or an invalid conversation id (over 128 characters or containing control characters) returns
  HTTP 400 `bad_request`. The message names the field and the expected shape, never the JSON parser's own wording.
- A `principalId`, `tenantOf` or `context` resolver that throws returns HTTP 500 `internal_error`, also when a time limit
  of its own (`withTimeout`) cut it off. So does a principal or a tenant over 256 characters.

Unknown request fields are ignored, so a client that sends extra fields still gets an answer. A blank conversation id is
not invalid: the turn is stateless.

## Turn routes

The experimental turn routes (`kaitTurns`) map a failure as the JSON and SSE routes do, with these refinements:

- KAIT-E139, a decision for an approval the turn does not have or no longer waits for, is 404 `approval_not_found`. The
  turn itself is still there to resume.
- KAIT-E140 is 422 `arguments_rejected`, and nothing is recorded. It is an approval with changed arguments for a tool not
  declared editable, or arguments that do not decode as its input.
- An `ExecutionConflictException` (KAIT-E126) is mapped by its reason. Every reason not listed in the table of this
  section keeps the `execution_conflict` row. `KtorErrorTableTest` checks these rows against the routes' mapping.

### The reasons of KAIT-E126

| Reason (KAIT-E126) | HTTP | Error type | Retryable (no write ran) |
| --- | --- | --- | --- |
| `RunNotFound` | 404 | not_found | false |
| `ApproverRefused` | 403 | approver_refused | false |
| `RunFinished` | 409 | run_finished | false |
| `ApprovalExpired` | 409 | approval_expired | false |
| `ApprovalDecided` | 409 | approval_decided | false |
| `StepRunning`, for a turn at work | 409 | turn_running | true |
| `StepRunning`, for a write in the way | 409 | step_running | true |
| `StepOutcomeUnknown` | 409 | unknown_outcome | false |
| `StopRequested` | 409 | stop_requested | false |

### `RunNotFound`

`RunNotFound` is both a turn that does not exist and another principal's turn. The body is the same, so a caller cannot
learn that a run id is in use. This row and the `RunFinished` row are for a conflict about the turn's own run. One about
the run of a child agent, such as a run the store no longer has, keeps the `execution_conflict` row, because the turn is
neither missing nor finished.

### `RunFinished`

`RunFinished` says that the turn may have done its work, and to read the conversation before sending the message again.

> **Warning:** A client that lost the first answer and starts a new turn with the same message could repeat a write.

### `StepRunning`

`StepRunning` is the one retryable conflict. One of two leases stands in the way, and the error type says which:

- **`turn_running`: the lease of the run.** Another request is at work on this turn, whatever it waits for. This request
  is refused before the model is asked. The lease lasts 30 seconds and is renewed until the other request ends
  ([Recovering turns](https://ryvn-dev.github.io/kait/durable-steps/index.md#recovering-turns)).
- **`step_running`: the lease of a write.** The process that ran the turn is gone, and a write it started has no recorded
  end. A later resume never runs that write again. It answers with the write's result once recorded, or
  `unknown_outcome` once the lease ended.
  [This lease](https://ryvn-dev.github.io/kait/approval-in-the-loop/index.md#declaring-a-tool-that-needs-a-person) is by default the agent's run timeout plus
  30 seconds, or 10 minutes and 30 seconds for an agent without a run timeout. A turn without a run lease, such as one
  that Kait 0.3 or earlier started, has only this one, also while the write still runs.

After a write ran in the same request, it is not retryable either, like every other row.

The answer's `Retry-After` header is the time left until that lease ends, in whole seconds rounded up. It is at least 1
and at most 60: at most 30 for the lease of a run, and at most 60 for the longer one of a write, because the write can be
recorded long before its lease ends. The lease of a run at work is renewed, so a client that waits as the header says and
asks again may get `turn_running` more than once. The lease ends on the execution store's clock and the route reads its
own, so a difference between the two clocks moves the number. There is no header when the conflict
has no lease end to read, as when a decision meets another worker that holds the run of a child agent.

### When a failure is retryable

`retryable` is true only when repeating the same request can succeed (`TurnRoutesRetryableTest`):

- A failure that finished the turn, such as a tool timeout that failed the run (KAIT-E113), is not retryable. Its message
  says to start a new turn with a new run id, because a repeated request gets `run_finished`.
- A failure of a start request (`POST /turns/{runId}` or its stream) is not retryable, because the run now exists and
  starting it again conflicts. If the failure can pass and the turn kept its state (a rate limit, a provider failure with
  no status, 408, 409 or a 5xx, a timeout), the message says to resume the turn instead. The resume goes on from the
  recorded state.
- A turn also keeps its state after a failure that a repeated request alone does not fix, and the answer,
  `retryable: false`, does not say so. Such failures are a failed execution store (KAIT-E143, a 500 `kait_error`), a
  conversation that could not be saved (KAIT-E106), refused credentials (KAIT-E301 with 401 or 403) and a write with an
  unknown outcome (KAIT-E123, KAIT-E126). Fix the cause, or reconcile the write, and resume. The server's log and the
  run's [record](https://ryvn-dev.github.io/kait/durable-steps/index.md#what-happened-to-this-run) say which it was.
- On a resume request, a failure that can pass keeps its `true`: repeating the resume goes on from the same state.
- After a write ran in the request, nothing is retryable, and the message says a write ran, as for the JSON and SSE
  routes.

### A start request sent again

A client that lost the answer to `POST /turns/{runId}` cannot know whether the turn ran. With
[`idempotencyKeys`](https://ryvn-dev.github.io/kait/guide/ktor/index.md#when-a-client-asks-twice) it sends the same request again with the same `Idempotency-Key`
header. No answer below starts a second turn (`SqliteIdempotencyKeyRoutesTest`, `PostgresIdempotencyKeyRoutesTest`):

| The turn of the first request | The same request again gets |
| --- | --- |
| Completed, was stopped for good, or failed for good | The status and body it ended with, and the header `Idempotent-Replayed: true` |
| Is at work in another request, up to the save of its answer | 409 `turn_running` with `Retry-After` |
| Waits for an approval | 200 with the approvals it waits for |
| Was stopped by a resumable stop | 200 `stopped`. Only a resume wakes it. |
| Lost its process, or failed in a way that can pass | The turn goes on from its stored state, as a resume does |
| Ended, and its answer was not kept | 409 `run_finished` |

The stream route answers the same as events: the kept answer is its `turn` or `error` event, in a 200 response.

- **The key was sent with another request**: 422 `idempotency_key_reused` with code `KAIT-E290`, and nothing runs. The
  route compares the run id, the `message` and the `conversationId`. Fields it does not read are not compared.
- **The header is no key**: 400 `bad_request`, and nothing runs. A key is 1 to 255 printable ASCII characters, sent once.
  Send it in double quotes, as the
  [IETF draft](https://datatracker.ietf.org/doc/draft-ietf-httpapi-idempotency-key-header/) writes it, or without them
  when it has no space, comma or double quote. Both forms are the same key.
- **The run id was used without this key**: the answer of a request without a key, such as 409 `run_finished`.
- **A failure of the first request that can pass** has `retryable: true`, because sending it again with its key is safe.

An answer is not kept when the process stops between the end of the turn and the save of the answer, or when a job of
yours finishes the turn with `agent.resume` or `recoverTurns` and not through the routes. The same request then gets 409
`run_finished`: read the conversation for the answer. After a process stopped there, it gets `turn_running` first, until
the lease of that process ends, at most 30 seconds.

### Requests the turn routes refuse

The turn routes answer 401 `unauthorized` without a principal, even when `allowAnonymous` is set, or, with the plugin's
`tenantOf`, without a tenant. They answer 400 `bad_request` for an invalid run id, chat request, decision body or
stop body, which may hold `resumable` and `reason` only. The
code is `KAIT-E142` for decision `arguments` over 1048576 characters or nesting objects and arrays deeper than 64
levels.

### Approver routes

On the approver routes (`/approvals/{approvalRef}`), `ApproverRefused` answers as `RunNotFound` does, 404 `not_found`
with the same body, so a principal the approver rule refuses cannot tell a turn it may not see from one that does not
exist. A reference the execution store did not issue, such as another store's, gets the same answer. With the plugin's
`tenantOf`, a decider whose tenant differs from the turn's gets that same 404 before the rule is asked. A decision whose
body names another approval than the reference does is 400 `bad_request`, with nothing recorded. Every other row applies
unchanged.

## Run routes

KAIT-E128 to KAIT-E131 come from the experimental run routes (`kaitRuns`):

- KAIT-E128: an observer asked for events the run no longer keeps.
- KAIT-E129: a start reused a run id with a different request.
- KAIT-E130: the run was cancelled.
- KAIT-E131: the registry holds as many unfinished runs as it allows (`RunCapacityException`). No run started, so
  retrying is safe. Only that exception maps to `run_capacity`.

The run routes also answer 404 `not_found` for a run the principal cannot see and 400 `bad_request` for an invalid run id
or event cursor.
