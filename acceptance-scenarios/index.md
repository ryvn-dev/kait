# Acceptance scenarios

> Kait 0.3.0-alpha.1. All pages: https://ryvn-dev.github.io/kait/llms.txt

These thirteen scenarios are the target for Kait's runtime work. Each one has a test class, so a scenario counts as closed
only when its test runs and passes.

## At a glance

| # | Scenario | Test class | State today |
|---|---|---|---|
| [1](#scenario-1) | A strategy written as plain Kotlin that calls the model and tools directly stays under the run's budget, tool gate, deadline and trace. | `ManagedStrategyOperationsTest` (kait-core) | Passes with the experimental managed run scope. |
| [2](#scenario-2) | Two frontends watching the same run never cause a second booking. | `RunObservationTest` (kait-ktor) | Passes with the experimental in-process `RunRegistry` and `kaitRuns` routes. |
| [3](#scenario-3) | Cancelling a parent cancels a child run the caller owns; a child run the runtime owns follows its stated ownership policy. | `ChildRunCancellationTest` (kait-core) | Caller-owned child passes. |
| 4 | A failing parallel read does not affect the other reads; a write cancelled by a failing sibling is not treated as rolled back. | `ParallelToolEffectsTest` (kait-core) | Passes: read isolation, serial writes by default, and a started write cancelled by a sibling failure is reported as unknown. |
| [5](#scenario-5) | When the model invents a new request id while retrying the same booking, the retry carries the same idempotency key as the first booking. | `RetriedBookingIntentTest` (kait-core) | Passes |
| [6](#scenario-6) | When an external write succeeds but its response times out, the outcome stays unknown and is not retried automatically without reconciliation. | `UnknownWriteOutcomeTest` (kait-core) | Half met. |
| 7 | An MCP tool whose server marks it `readOnlyHint` still cannot run when application policy denies it. | `McpReadOnlyClaimTest` (kait-mcp) | Passes. |
| [8](#scenario-8) | When two agents change the same conversation version, the conflict is reported and no run with side effects is repeated. | `ConversationVersionConflictTest` (kait-core), `CheckpointerContractTest` (kait-test) | Passes. |
| [9](#scenario-9) | A durable run restarted while waiting for approval resumes from the same snapshot; an expired quote needs a new approval. | `PendingApprovalResumeTest` (kait-core) | Passes with the experimental `callAfterApproval` on a store-backed run scope. |
| [10](#scenario-10) | When authority is revoked before a run resumes, new sensitive tool calls cannot use the old authority. | `RevokedAuthorityTest` (kait-core) | Passes |
| [11](#scenario-11) | If the required history commit fails, the frontend is never told first that the run completed durably. | `CompletionAfterCommitTest` (kait-ktor) | Passes |
| [12](#scenario-12) | A third-party strategy or MCP adapter uses only the public API: no friend module, no reflection, no core internals. | `ThirdPartyExtensionTest` (`preflight/consumer`) | Passes |
| [13](#scenario-13) | A plan that writes: an agent makes a plan, researchers read side by side, a person approves, and two writes go out. Stopped anywhere, the plan goes on and each write reaches the other system once. | `PlanThatWritesTest`, `TwoProcessTest` (kait-store-jdbc) | Passes with the experimental `turnStep` and `readChildren`. |

## What a test shows

A test that describes behaviour Kait does not have yet is disabled with a one-sentence reason. If today's API can
express it, the test asserts the intended behaviour and fails when enabled. If the API it needs does not exist yet, the
test body lists the steps (Given, When, Then) and stops with an explicit failure where the missing call goes.

A test named `current behaviour - ...` records what happens today, so that the change shows up when the runtime work
lands. `reliabilityTable` lists disabled tests under "Known gaps". Neither they nor the current-behaviour tests count
toward a scenario.

## The state of each scenario

A scenario that needs no more than its row in the table is not repeated here.

### Scenario 1

A current-behaviour test shows that a direct unmanaged model call is not charged to `withBudget`. The scope runs the
gate, the budget checks and every middleware hook: `beforeAgent` and `afterAgent` around the block, `beforeModel` and
`afterModel` around each model port call. Its model port streams, and an `events` collector receives tool and token
events. `RawPortStrategyConformanceTest` (kait-middleware) runs a draft, critique and revise strategy on the raw ports
under a guardrail, a policy, a listener, budget, deadline, attempt cap and cancellation. A scope has no conversation
history or checkpointer.

### Scenario 2

Two SSE observers, one of which disconnects and resumes with `Last-Event-ID`, see the same events, and the model runs
once per step and the booking once. Outside one registry, Kait does not stop a second booking. A current-behaviour test
shows that a second request on the chat stream route runs the turn again and calls the tool a second time with the same
idempotency key. The same holds across processes and restarts. Only a booking system that drops a repeated key books
once.

### Scenario 3

The run of a `childAgent` belongs to its parent's turn: cancelling the turn stops both runs, and a resume goes on with
both (`ChildAgentFailureTest`). The disabled test asks for a choice of ownership, such as a child that outlives its
parent. That does not exist.

### Scenario 5

Passes: the idempotency key comes from the caller's confirmed intent, so both calls carry it. Kait still calls the tool
twice, and the test's booking system drops the repeat.

### Scenario 6

The outcome is `Unknown`, and without a retry policy the write runs once. With `ToolRetryPolicy.Transient` it is sent
again with the same key, up to `maxAttempts`, before any reconciliation: the test counts 3 landed writes and asserts
that.

### Scenario 8

The agent holds the loaded version and saves once against it, for the versioned store and the default in-memory
checkpointer alike, even behind a wrapper that forwards `versioning`. The stale save fails with typed KAIT-E124 and
neither run repeats. Both runs' tools already ran before the conflict. A checkpointer that declares `LastWriterWins`
loses the earlier turn, as it says.

### Scenario 9

A new agent resumes by run id without re-running completed steps, books once after approval, and an expired or changed
quote asks for a new approval. `ApprovalCallTest` covers denial, crashes and racing resumers. `SqliteApprovalResumeTest`
and `PostgresApprovalResumeTest` (kait-store-jdbc) resume from a separate data source and store in the same JVM.
`TwoProcessTest` (kait-store-jdbc) restarts and races durable steps in real second JVMs. A plain tool call in a run
scope is not recorded and runs again there.

### Scenario 10

Passes: the tool's allow check and the agent's restrictions run again with the resuming process's context before an
approved call, so revoked authority blocks it. No token is stored in the run.

### Scenario 11

Passes: there is no `completed` event and no 200 response, and run-end hooks see `RunEnd.Failed`, because history is
committed before they run.

### Scenario 12

Passes: the experimental external-tool factory accepts an external JSON schema, and kait-mcp compiles against `kait-api`
alone, without friend access to kait-core.

### Scenario 13

The application is `PlanThatWrites.kt` beside the test, written as a user writes it, with scripted models and no key. It
is stopped before and after each of the 33 changes it stores, and each change is refused once: 99 runs on the in-memory
store, 99 on SQLite and 99 on PostgreSQL. After each a new process calls the same function again. Every time the other
system has each write once and in order, the plan and both of its turns are finished, and no step is left open.

`InMemoryPlanThatWritesTest` also searches every history with one fault and a part of those with two, lost answers of
the other system included ([Verify writes](https://ryvn-dev.github.io/kait/guide/verify/index.md)). `TwoProcessTest` kills a real JVM inside the approved write, on both
databases, and a second one ends the plan without that write again.

What the application does itself: it asks the other system about a write without a known outcome and records the answer.
Not covered: two processes killed in one plan, and a system that lets a write arrive after it said it had none.

## Two application scenarios

Beside the thirteen, two applications are built from the tool modules and tested as a whole. Each row says what a test
shows today; a test with a fake stands in where a gate has no daemon or no model.

| | Scenario | Tests | State today |
|---|---|---|---|
| A | A user uploads a workbook; it is stored; the assistant answers questions with read-only SQL it writes, and returns a chart drawn by code it writes. A restart loses nothing that was reported done. | `SheetChatTest`, `SheetChatRestartTest` (`examples/sheet-chat`), `SheetChartTest` (kait-tools-code) | Passes with a scripted model. The chart step runs against a fake `docker` command; `DockerSheetChartTest` draws a real chart and no gate runs it. |
| B | A user uploads a PDF of 400 pages and asks 30 questions in one conversation; every answer names the page it came from. | `PdfChatTest`, `LongPdfChatTest` (`examples/pdf-chat`) | Passes with a scripted model. The example keeps the last 20 messages of a conversation, so the model request stops growing at turn 6. |

### Scenario A

The upload is imported into SQLite before any agent runs. The model's SELECT runs on a read-only connection. The chart
program runs in a container on a copy of the same database, and its PNG is a file of the answer, read with `openFile`
by the turn's owner. A second set of objects over the same directory and database finds the upload, answers a question
from its rows and opens the chart of the earlier answer; an import cut before `store` returned is not in use, also when
the process was killed. Not shown: a machine that loses power, and what a real model writes.

### Scenario B

On a file of 400 pages the 30th answer names its page, and a citation of a page whose search result has left the
conversation is refused. The example keeps the last 20 messages of a conversation, `InMemoryCheckpointer(maxMessages =
20)`, so a request carries the search results of five earlier turns, each about 5,700 characters, and stops growing at
turn 6. The cost is that the model reads nothing of an older turn, its
question and answer included. Without that setting the request grows with every turn. Nothing drops a search
result because it is old or large, and a store that keeps every message sets no end. Not shown: what a real model
answers, and a real embedding index.

## Run the tests

To run the module tests, use `./gradlew test`. To run scenario 12 against the published artifacts, use
`./gradlew preflight`.
