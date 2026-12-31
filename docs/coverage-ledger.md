# Coverage ledger

This page lists what the test suite checks, section by section, and what it does not. Counts are `@Test` annotations in
the tree. A disabled (`@Ignore`) or assumption-skipped test counts in its section. Every disabled one is named under
[Disabled tests](#disabled-tests), those that depend on where they run in the
[threat model details](threat-model-details.md#tests-that-are-skipped), and those skipped everywhere under
[Skipped on every machine](#skipped-on-every-machine). Update this page in the same commit that adds or
removes a test file, so that the ledger never claims coverage the tree does not have.

## Sections

| Section | Area | Where | Tests |
|---|---|---|---:|
| A | Contracts: errors, content parts, canonical hash, approvals, budget values, token estimate | `kait-api/src/test` | 191 |
| B | Agent loop and runtime: invoke/stream, retries, limits, hooks, reask, structured output, strategies | `kait-core/src/test` (loop, runtime, strategy files) | shared |
| C | Tools and the gate: read/write tools, `allow`, restrictions, idempotency, parallel effects, unknown outcomes | `kait-core/src/test` (tool, gate, outcome files) | shared |
| D | Stores and durability: checkpointer, conversation and execution stores, durable steps, version conflicts | `kait-core/src/test`, `kait-store-jdbc/src/test` | shared |
| E | Middleware: guardrails, listener, summarization, tool timeout and output limit, tool search, old tool results, budget, the reason of a limit | `kait-middleware/src/test`, budget files and `LimitReasonTest` in `kait-core` | 294 |
| F | Provider wire: Chat Completions and Responses shapes, streaming, error mapping and privacy | `kait-openai/src/test` | 242 |
| G | Ktor routes: JSON and SSE, principal namespacing, error table, DTO defaults, run observation, turns, a start sent again with its key, structured output | `kait-ktor/src/test` | 268 |
| H | MCP import and export: gate, schema survival, pagination, removal, error results, pinned descriptions, what a client is sent of a tool's content and the next call read back, the time limits of a call over HTTP, a write asked for again after an unknown outcome | `kait-mcp/src/test` | 137 |
| I | Test kit: `FakeModel` scripting, requests, refusals; execution-store and checkpointer contracts; the search over a model's moves on four small desks; histories and promises kept as files; a service without an agent stopped at each commit of its database and at each wrapped call | `kait-test/src/test` | 547 |
| J | Examples, doc snippets and preflight consumers | `examples/*/src/test`, `preflight/*/src/test` | 291 |
| K | OpenTelemetry spans and metrics: shape, privacy, pauses, cancellation, races, failing tracers, meters and exporters | `kait-otel/src/test` | 45 |
| L | Retrieval: scope on every path, cursors, failure against nothing found, splitting, replacing and deleting, sources and citations; the exact search with its count and excerpts, the list of documents, the read by place, and which of these tools an index gets; the contract for an index | `kait-rag/src/test`, `kait-rag/src/testFixtures` | 117 |
| M | SQL tools: a connection that cannot write, limits on rows, characters and time, paging, tool descriptions, the tools' contract | `kait-tools-sql/src/test` | 42 |
| N | Strategies: `readChildren` keeps all, the first n or at least n; failures, timeouts and cancelled branches; writes refused; stops between the stored rows; refused calls; two workers without a lease, and one of them told that the run moved on while a branch of its own never answers. Each case on the in-memory store, SQLite and PostgreSQL (`ReadChildrenCases`, 25 cases, 75 runs); two workers of one process that begin together. A turn as a step (`TurnStepCases`, 33 cases on the same three stores): one case for each state the store can have of the turn, two workers, stop requests, the refusals, the limit of 64 | `kait-strategies/src/test` | 60 |
| O | Uploaded sheets: what a CSV field or a workbook cell becomes, limits on size, rows, characters and time, damaged and protected files, the import into SQLite and what a reader sees during it, the tools' contract | `kait-tools-sheets/src/test` | 82 |
| P | Text of a PDF: one part for each page, pages without text, damaged and protected files, limits on size, memory and time, the report on unread pages inside the caller's scope, after an exact search too | `kait-rag-pdf/src/test` | 54 |
| Q | Code tool: the exact `docker` commands, what a start and a run refuse, the returned tar, stored results, the sweep of leftovers, the tool's contract, the returned files kept for the run when no `onFile` is passed, the data chat of `examples/sheet-chat` with a chart as a file of the answer, before and after a restart (`SheetChartTest`), against a fake `docker` command; what a program reaches in a real container, skipped without a daemon | `kait-tools-code/src/test` | 100 |
| R | File stores: the part's JSON form with and without `run`; the nine rules of a file store (`FileStoreContract`, 13 cases) on the in-memory store, SQLite, PostgreSQL and the object storage example; the in-memory limit; rows of 1 MiB; a connection lost before each statement of a save and at its commit; a file deleted while it is read; `createSchema` and `migrateSchema` of the execution store make the tables, and neither does beside a later version's; which file store an agent uses, with a store compiled against the released version refused at its first file (KAIT-E247); the in-memory execution store's own files when a run finishes and when it is evicted; `deleteFinishedRuns` with a stop between a run's rows and its file rows; the released version on a database with the file tables (`TwoVersionTest`); a tool that hands a file over (`toolFile` with a path, a stream and bytes, each limit, a path that changes while it is saved, outside a handler), the line the model reads and a long text beside a file, `AgentResult.files` and the owner rule of `openFile`, a child agent's file, `deleteUnnamedFiles` on runs that are gone, finished and unfinished and beside running turns, a stop while a file is saved, before and after the step end and at every store point of a turn with files, a stop between `deleteFinishedRuns` and `deleteUnnamedFiles`, the schema text applied by hand, the two limits of a run after another agent resumed it, and the guide's programs (`ToolFileTest`, `FileLifeTest`, `ReleasedStoreFileTest`, `FilesGuideTest`) | `kait-api/src/test`, `kait-test/src/main`, `kait-core/src/test`, `kait-store-jdbc/src/test`, `examples/doc-snippets/src/test`, `gradle/released-version| 92 |
| S | Index in a LangChain4j store: the whole scope as a filter on every read, a store that drops or refuses the filter, two tenants, a store that something else filled, metadata of another type, the window of a cursor, replacing and deleting, failures and cancellation, a page read by its place in order; `PassageSearchContract` on the in-memory store of LangChain4j; the contract and 15 scope tests on a PostgreSQL table with pgvector beside a tenant of thousands of passages, in each of the store's three metadata forms, only when `KAIT_TEST_PGVECTOR_URL` is set | `kait-rag-langchain4j/src/test` | 44 |
| T | File tools: which paths and links are refused, which paths a glob fits, paging and limits on lines, characters, bytes and time, files that are not text, a disk that does not answer; the check of a write, an edit asked again, a stop before the move, changes at the same time, a write settled by its key; `verifyWrites` over an edit and a new file; the tools' contract, and every sentence the model reads | `kait-tools-files/src/test` | 87 |

Sections B, C and D share `kait-core/src/test` (2021 tests) and are split by file name rather than by module.
`kait-store-jdbc` adds 385 tests, of which the PostgreSQL ones only run when `KAIT_TEST_POSTGRES_URL` is set. A number is
the count of the whole directory, so the budget files of section E and the tests of section R count there and in the
directory they are in.

Two contracts run in both `kait-core` and `kait-store-jdbc`: the run lease contract, `gradle/run-leases-contract` (23
tests), and the run record contract, `gradle/run-records-contract` (131 tests: 18 on the store, 48 on the agent's own
events, 8 on what a store keeps beside a step's payload, 36 on what a run stores, call by call and byte for byte, 14 on
writes and steps without an agent, and 7 on a write whose outcome is unknown). The correctness report tool,
`gradle/correctness-report`, has 61 tests of its own, 19 of them on the documentation checks, 16 on the API text and 8 on
the registry of told sentences. The
store contracts in `kait-test/src/main` hold 90, `gradle/release-guard` 16, `gradle/released-version` 5 and
`preflight/maven-consumer/src/contract` 1. The whole tree outside `proofs/` holds 5306 `@Test` annotations.

After each test of the modules that open a store, `gradle/run-records-replay` reads back the record of every run the test
recorded and fails the test when one does not replay (`RunRecordsReplayTest`).

`ToldSentencesPinTest` in ten modules (87 tests) compares sentences a model reads with their text word for word: tool
descriptions, refusals, limits, notes in a result and requests to repair an answer.

[Acceptance scenarios](acceptance-scenarios.md) have their own ledger. This page is about behaviour coverage, not
scenario closure.

## What is checked where

- A:
    - `providerFailure` keeps the status, message, cause and the provider's wait, zero included, and refuses a negative
      one (`ProviderRetryHintTest`).
    - Every `readTool` and `writeTool` form carries its own `timeout`, and one outside 1 millisecond to 24 hours fails
      with KAIT-E216 (`ToolTimeoutDeclarationTest`).
    - `@Description` text reaches a property's schema, nullable and value-class ones too, and two types that differ only
      in it do not share a schema (`DescriptionTest`).
    - The 17 exception classes `ErrorCodesTest` lists carry a stable code in their band, and their messages start with
      that code once.
    - What a stack trace prints ends with the address of the code's entry in [errors](errors.md), and the message does
      not have it.
    - The other 8 `KaitException` subclasses (`ConversationVersionConflictException`, `ExecutionConflictException`,
      `DurableStepFailedException`, `RunEventGapException`, `RunStartConflictException`, `RunCancelledException`,
      `RunCapacityException`, `StoreConnectionException`) are not in that list.
    - Unknown content parts round-trip and malformed envelopes fail loudly.
    - The canonical argument hash is key-order independent.
    - An approval permits only its exact binding (run, step, tool, hash, principal, tenant, domain version) before
      expiry.
    - `withBudget` and `TokenPricing` reject invalid limits.
    - `Usage`, `TokenPricing` and `ToolSpec` compare by value.
    - `Usage` sums and `totalTokens` saturate at `Int.MAX_VALUE` (`UsageSaturationTest`).
    - A tool result's outcome follows `isError` unless set explicitly.
    - The stable inline structured `invoke` compiles to no experimental declaration.
    - Stored history, tool calls and event envelopes keep their exact JSON, and messages, events (envelope aside),
      decisions, retry policies and execution-store records keep their equality and `toString`.
    - An event's outcome that this version does not know decodes as `Unknown`, never as `Completed`
      (`ContentAndEventRoundTripTest`).
    - No public function has a default for `owner` (`OwnerIsWrittenTest`).
    - Each `with` function changes only its field, and an event's returns it unstamped.
    - A second tool with a registered name fails with KAIT-E216 on every registration path.
    - An external write with no idempotency key choice fails with KAIT-E211 and one retried under `repeat =
      WriteRepeat.NewWrite` with KAIT-E209, and a write declared with `WriteRepeat.NewWrite` derives no key at
      admission.
- B:
    - `createAgent(model) { }` builds what setting `model` in the block does, with and without a typed context
      (`CreateAgentWithModelTest`).
    - The loop bounds steps, provider attempts, retries and timeouts, and only the bound that created a timeout reports
      it as KAIT-E103.
    - A caller's `withTimeout` passes through unchanged (`DeadlineOwnershipTest`). One inside a hook, a middleware or a
      `ChatModel` fails the run with an ordinary exception that has the timeout as its cause (`CallbackTimeoutTest`,
      `WhoCancelledTest`).
    - The hooks of a run cancelled while its conversation is saved see `RunEnd.Cancelled`, and those of one whose
      `timeout` ends then see its `KaitTimeoutException` (`WhoCancelledTest`).
    - The message of KAIT-E103 names the model call or the tool it cut off, the first started of several, and no
      argument (`RunTimeoutInFlightTest`).
    - Each retry waits within the upper half of a window doubling to its cap, for any seed and without overflow
      (`RetryDelayTest`).
    - A provider's `Retry-After` on a 429 or 5xx is waited exactly, 0 included, and never makes a 400, 401, quota 429 or
      vetoed failure retryable. The provider's own `x-should-retry` answer overrides the status rule both ways within
      `maxRetries` (`ProviderRetryAfterTest`, `OpenAiRetryAfterTest`).
    - 408 and 409 are retried. A wait over `maxRetryAfter` or past the end of the run is not started: the call ends at
      once with the provider's error and the earlier attempts suppressed on it (`RetryEndTest`).
    - A listener, write recorder or stream collector that never returns holds a cancelled call for at most 10 seconds
      (`StuckCollectorTest`).
    - Protocol, certificate and interrupted-I/O failures and an interrupted thread, nested or not, and a 503 after a
      streamed token make one attempt with no wait (`RetryVetoTest`).
    - Invalid retry settings fail with KAIT-E214 and invalid builder settings with KAIT-E216.
    - Stamping never mutates a shared event.
    - Hooks and `reask` cannot resurrect rejected text into history.
    - Structured repair never re-executes tools.
    - A structured reply skips leading brace groups that do not decode, nested, fenced or with braces in strings, while
      a JSON object after the decoded one stays several objects (`StructuredOutputCheckTest`).
    - Cancelling a stream cancels the model call and running tools, delivers no `ToolFinished` for a read or write still
      running, and ends the run `Cancelled` (`StreamCollectorCancellationTest`).
    - A write starts only after the collector's emit of its `ToolStarted` returned, and each parallel write after its
      own. It never starts when the collector is cancelled first. This is checked in 200 cancelled streams with fast
      and slow collectors (`StreamWriteHandshakeTest`).
    - A run may be cancelled, or pass its timeout, while a handler, an `allow` check, an `onlyWhen` rule, a hook, a
      middleware or a model call blocks its thread. Such a run starts no other handler, rule, read step, retry, hook or
      model request. It saves no answer but counts its tokens. It keeps the outcome of a write that returned, which a
      resume counts once against a tool call limit. This is checked from `invoke`, `stream`, `start`, `resume`, a child
      agent, a call after approval and a run scope's ports, under no bound, a `toolCallTimeout` or the tool's own
      `timeout` (`BlockingCancelTest` and its two subclasses).
    - A custom stream that ends without a finish reason completes as `Stop` (`StreamCorrectnessTest`).
    - A run scope's streamed model port call goes through the same wrap chain, budget checks, deadline,
      `modelCallTimeout` and attempt cap. It is not retried after its first token, keeps the text sent before a failure,
      makes a new model call at the next step on each collection, and is cancelled with its collector.
    - A port that only completes streams its whole reply as one chunk.
    - A run scope runs beforeAgent once before its block and afterAgent once after it with Completed, Failed, Cancelled
      or a timeout, as the loop does.
    - Each port model call runs between beforeModel and afterModel, whose reask asks again in the same call and step up
      to `maxReasks`.
    - A child scope runs its own beforeAgent and afterAgent under its run id and shares usage, steps and the deadline.
    - A run scope's event collector gets tool events for port tool calls and tokens for streamed port calls, child
      scopes included. They come one at a time under the root run id in one gapless sequence, with no terminal event.
    - Nested runs send it nothing.
- C:
    - Denials never execute.
    - Malformed tool arguments never execute.
    - A call to an unknown tool names the tools of that request, in its order and capped, never one hidden from the
      model. This holds in the loop, a run scope's port, an unmanaged port and a resumed turn. The refusal of a call to a
      tool that this request did not offer names them too (`UnknownToolTextTest`).
    - Arguments over the size or depth limit never execute, whichever model sent them, and are refused by a run scope's
      port, a managed tool and an approval too (`ToolCallArgumentLimitsTest`).
    - Under `toolCallTimeout`, a read that runs over retries and answers inside one call. A late return or throw, even
      from a blocking handler, is dropped. A write without `Transient` runs once and ends KAIT-E123 with a KAIT-E113
      cause and its step started. A write with it repeats with the same key. The run timeout at the same instant, a
      cancelled caller, a lease ending at the same instant and a handler's own timeout all keep their own outcome. A
      write that returned as its caller left is completed within the bound and unknown past it (`ToolCallTimeoutTest`;
      on SQLite and PostgreSQL `JdbcToolCallTimeoutTest`).
    - A tool's own `timeout` replaces `toolCallTimeout` for that tool, longer or shorter, with the same outcomes
      (`ToolOwnTimeoutTest`).
    - A tool's `Transient` policy does not retry a protocol, certificate or interrupted-I/O failure or an interrupted
      thread. A write whose thread was interrupted runs once and ends unknown (`RetryVetoTest`).
    - A tool admission runs its handler once, and a second execute fails with KAIT-E134. A retry is admitted again and
      restricted again, so an allow check or a restriction that denies stops the retries. A write whose earlier attempt
      may have landed then ends unknown (`SingleUseAdmissionTest`, `ToolAdmissionTest`).
    - A retry refused because the approver rule stopped accepting the decider names them in the exception's cause, never
      in what the model reads (`ToolFailureTextTest`).
    - Writes run serially unless declared parallel.
    - A started write whose outcome is unknown is reported as unknown, never as rolled back.
    - `wrapToolCall` middleware may change a call's text but not the outcome of a write that ran, nor turn an unknown
      outcome into another, in events, durable steps and approval calls. Its result answers the call it wrapped
      (`WrapToolCallOutcomeTest`).
    - A typed answer the content filter cut ends the run with KAIT-E117 after one model call (`StructuredRepairTest`).
    - `wrapModelCall` middleware cannot hide a truncation or a refusal, so a truncated tool call never runs
      (`WrapModelCallGuaranteeTest`).
    - A tool call from a `Length` reply never runs, streamed, under `throwOnToolError`, or through a run scope's tool
      port, and a step limit counts only the calls that ran (`TruncatedToolCallTest`).
    - Builder settings are validated at build time, and a blank or repeated restriction name fails with KAIT-E216.
    - A restriction that throws denies the call with a fixed reason the model sees and hands the exception to listeners
      as the cause.
    - Every tool port keys a write by the caller's run id, step and index, and reports a write that crashed, timed out
      or was cancelled as unknown.
    - A run scope's tool port refuses a tool the run did not offer, and returns error results whatever
      `throwOnToolError` says. It rejects an operation id reused for another call (KAIT-E215). With an execution store
      it refuses a `WriteRepeat.NewWrite` write outside `durableStep` before it runs, in one process and from two JVMs
      (KAIT-E218). It keys a call inside `durableStep` by the step's id and version, and is capped by
      `budgetMiddleware`.
    - A keyed write retries with its key and ends unknown.
    - Every `writeTool` handler takes `(input, context, key)`, and a declared key reaches it unchanged on each transient
      retry.
    - A write that throws an `Error` is unknown.
    - Argument decode errors are never retried.
    - A call over the tool-call limit is rejected.
    - A `CancellationException` a tool throws while its run is still active is a failed read or an unknown write, in the
      loop and in a run scope, and is not retried.
    - Cancelling the run still cancels it.
    - Child scopes label calls with their own run id and key them by the root scope's operation ids.
- D:
    - A stale conversation save fails with KAIT-E124 and the turn is not re-run. This holds with both built-in
      checkpointers used directly, behind a `Checkpointer by` wrapper and behind a hand-written wrapper that forwards
      `versioning`. A checkpointer that declares `LastWriterWins` keeps one whole turn and loses the other
      (`CheckpointerContractTest`).
    - `InMemoryCheckpointer` never reuses a version after eviction or `clear`, so a stale save after its conversation
      was evicted and saved again fails instead of overwriting. A run whose conversation is evicted mid-run fails with
      KAIT-E124 saying so (`InMemoryCheckpointerEvictionTest`).
    - `InMemoryConversationStore` shares that version rule, so a stale writer conflicts after its conversation was
      evicted and created again, through the store and through both checkpointers (`ConversationStoreContract`,
      `CheckpointerContractTest`).
    - `JdbcConversationStore` with `maxMessages` keeps the messages the in-memory store would and by default every one
      (`JdbcConversationStoreContract`), and a stored row this version cannot read fails with KAIT-E217, naming the row
      and not its content (`SqliteUnreadableRowTest`).
    - `JdbcConversationStore` keeps each conversation id's last version in its high-water table, so a stale writer
      conflicts after the row was deleted with SQL and created again. Two creators after a delete get one version. A cut
      before any statement or the commit leaves both tables as they were. `migrateSchema()` moves version 1 tables or
      leaves them whole, and tables it cannot trust are refused with KAIT-E217 or KAIT-E227. This holds on SQLite and on
      PostgreSQL (`SqliteConversationVersionsTest`, `PostgresConversationVersionsTest`).
    - `deleteConversation` leaves an empty conversation that no earlier version can bring back, waits for a save under way,
      and deletes nothing when the last version is not known (the same two classes).
    - A call from inside a run for the conversation that run holds is refused at once, stores no turn and records no
      decision; separate coroutines still wait for each other (`ConversationHeldByCallerTest`).
    - An agent with a write tool on a store without run leases logs one warning, and one on a store that forwards them none
      (`StoreWithoutLeasesTest`, `JdbcStoreLeaseWarningTest`).
    - A codec for stored content: where text and numbers end up, mixed rows, exact values, refusals, clean-up without the
      codec, a failing codec, a worker of 0.3.0-alpha.1 and one of 0.4.0-alpha.1, and plain content that starts with the
      marker, compared byte for byte with what each of the two writes and read back exactly (`StoredContentTest`,
      `SqliteStoredContentTest`, `PostgresStoredContentTest`); `testWithCodec` repeats the store tests with one.
    - Two coroutines that call `ConversationStoreCheckpointer` directly after loading one version cannot both save
      (`ConversationStoreCheckpointerTest`).
    - A durable step is bound to its `boundTo`. A resumed call with other input, or a record without a binding,
      therefore fails with KAIT-E133 before the block runs or a recorded result is returned. The same input in another
      key order resumes (`DurableStepBindingTest`).
    - A started durable step reads as unknown and is never started again, and a block's failure leaves it started unless
      the failure says nothing took effect (`DurableStepFailureTest`).
    - Under a retry policy the block runs again inside its one recorded start, never after a definite failure, an
      unknown write or a cancellation (`DurableStepRetryTest`), and never after its lease is lost
      (`DurableStepLeaseTest`).
    - A `readStep` records only its end, and runs its block again until one is stored and never after. It tells its
      stored failures and an end the store did not take apart (`ReadStepTest`). Both hold after a crash at every store
      call too (`ReadStepCrashTest`). It checks its lease before the block and at the save (`ReadStepLeaseTest`), and
      refuses a managed write in the block by every path before its allow check (`ReadStepWriteTest`). It does the same
      over the JDBC store (`SqliteReadStepTest`, `PostgresReadStepTest`).
    - The record of a read step, a durable step or a tool call is refused with KAIT-E133 by the readers of the other
      kinds, and records written by 0.2.0-alpha.2 are read as before (`StepKindTest`).
    - `reconcileCompleted` and `reconcileFailed` record a started step's outcome as the runtime does and refuse any
      other step (`ReconcileStepsTest`). A write settled as done with a sentence for its answer is read so and not made
      again. When the model asks again all the same, a derived key is the same, and `WriteRepeat.NewWrite` gives a new one
      (`ReconcileStepsTest`).
    - Of two writes of one reply, the one that needs no person starts only once the other is decided, and each is made
      once wherever the process stops (`WriteBeforePauseTest`).
    - An unknown write stays unknown over a resume, a restart and a second process, is listed by `openWrites`, and is
      settled once, as done or not done, with who said so; a second, different answer is refused
      (`UnknownWritesOnAStore`, on the in-memory store, SQLite and PostgreSQL). 0.3.0-alpha.1 reads a step settled with
      `by` and `note`, and refuses it whole under a codec (`SqliteSettledStepsEarlierReleaseTest`,
      `PostgresSettledStepsEarlierReleaseTest`). So does 0.4.0-alpha.1 without that codec
      (`SqliteSettledStepsNewestReleaseTest`, `PostgresSettledStepsNewestReleaseTest`).
    - A turn does not send a write while an earlier request for it is open: the same tool and arguments at an earlier
      model step, or the same tool and declared key at an earlier model step or in another run. Another declared key, and
      a `WriteRepeat.NewWrite` write with other arguments, still go out. So do an approved write, two equal calls of one
      reply, and a write of another run on a store that does not find runs by a key (`RepeatAfterUnknownTest` in memory;
      the search in another run also in `SqliteRepeatAfterUnknownTest` and `PostgresRepeatAfterUnknownTest`).
    - `invoke` sends an unknown write again, under a new key for `WriteRepeat.NewWrite` and else under the same declared
      key (`RepeatAfterUnknownTest`, `McpRepeatAfterUnknownTest`).
    - `finishRun` ends a run, refuses one with a started step, and leaves a finished one as it is (`FinishRunTest`).
    - `deleteFinishedRuns` leaves no row of a finished run in any table and touches no other run
      (`SqliteFinishedRunsTest`, `PostgresFinishedRunsTest`), and keeps a finished child of a run that can still be
      resumed (`JdbcChildAgentTest`).
    - An unknown write outcome thrown in a step leaves it started. So does a write through the scope's tool port that
      returns `Unknown` when the block then returns: KAIT-E123 with the write's key, never Completed
      (`DurableStepUnknownWriteTest`).
    - An unknown write in a nested `invoke`, `stream`, structured call, run scope or durable step or a child coroutine
      of the block leaves the step started too, even when the block catches the nested run's KAIT-E123. A write in a
      coroutine that does not inherit the block's context is not seen (`DurableStepNestedWriteTest`).
    - A retried write whose last attempt threw `ToolException` after one that may have landed is an unknown write too:
      it ends Unknown, never Failed (`UnknownWriteOutcomeTest`).
    - A nested `ToolException` write lets the step complete. A nested `WriteRepeat.NewWrite` write is keyed by the
      nested run's id, which the step record does not keep. A Completed or Failed step makes no nested model call on
      resume (`DurableStepNestedWriteTest`).
    - A recorded result durableStep cannot read fails with KAIT-E132 without running the step, while a hand-recorded
      failure of any shape is rethrown.
    - A step reconciled by hand in the documented shapes resumes.
    - A store failure while recording a failure keeps the block's failure.
    - Execution-store changes are compare-and-set on the run version.
    - `callAfterApproval` never reads or changes the run's state. An approval works over a state of any JSON shape, and
      an application save while the approval is pending or after it was decided keeps it (`ApprovalRunStateTest`,
      `JdbcApprovalResumeTest`).
    - An approval call starts its step where the handler is called, after every middleware, so a middleware answer or a
      throw before the handler records nothing and leaves the approval usable. An approval that expired while middleware
      ran is not used (`ApprovalExecutingAtHandlerTest`).
    - Expiry is checked at the store's time when an approval is read and used, whatever the agent builder's deprecated
      clock says (`ApprovalStoreClockTest`), and a store's `now()` is its clock's instant on every instance
      (`ExecutionStoreContract`).
    - A decider the application's approver rule refuses gets `ApproverRefused` and leaves the approval pending on every
      store (`ExecutionStoreContract`), and an approval decided by such a decider is not used while a denial stays final
      (`ApproverRuleTest`).
    - A recorded approval step's result goes only to a call with its approval's binding. Another tenant, domain version
      or principal gets `ApprovalBindingMismatch` and no result, even for a step left started
      (`ApprovalReplayBindingTest`, `Alpha1AuditApprovalReplayTest`).
    - A second resumer while the first process holds an approval step's lease gets `StepRunning`, and the tool runs
      once. After the lease ended it gets an unknown outcome, and the first process does not run the tool. A step
      started without a lease is unknown at once (`ApprovalLeaseTest`, and over two JDBC store instances
      `JdbcApprovalResumeTest`).
    - A handler still running at its lease end is cancelled at that instant of the store's time. It is started once,
      never lands and leaves its step started. It is reported unknown, to the owner and to a second resumer after the
      lease. This holds for the handler of an approval call, of a turn's approved write and of a turn's plain write
      under the default lease. A handler that finishes inside its lease is recorded as before (`LeaseDeadlineTest`).
    - A handler that catches its cancellation at the lease end and throws, or blocks its thread past the lease end and
      returns, ends unknown. It starts once, leaves its step started and is reported unknown to a second resumer
      (`LeaseEndOutcomeTest`).
    - A `toolTimeoutMiddleware` shorter than the lease ends the call first with its own unknown outcome
      (`ToolTimeoutUnderLeaseTest`).
    - A lease in a started step's intent reads back on another instance and is timed by the store's time
      (`ExecutionStoreContract`).
    - A step result the application recorded by hand is read whatever its shape, `completeStep` as a success and
      `failStep` as a failure.
    - Stores load a run's approvals in request order and `saveRun` never changes them (`ExecutionStoreContract`).
    - A started step's `startedAt` is null or the store clock's instant at the start (`ExecutionStoreContract`).
    - A JDBC store whose connection is lost at any statement of the transaction that records a step's outcome, or after
      its commit, records it once on a new connection without running the work again. After three tries, the caller gets
      KAIT-E143 and the step stays started (`SqliteConnectionLossTest`, `PostgresConnectionLossTest`, which also ends
      the server session).
    - Both built-in stores fill `startedAt`, the JDBC store to the millisecond and also from a row the database stamped
      (`InMemoryExecutionStoreContractTest`, `JdbcExecutionStoreContract`).
    - A JDBC store without a clock reads its time from the database and one with a clock from the clock
      (`JdbcExecutionStoreContract`).
    - A scope creates a missing run with the state `{}` and its durable steps never change the state
      (`DurableStepTest`).
    - A turn of the experimental `start` pauses before a write that needs a person, with every pending approval of the
      step listed in call order, the step's reads run and none of its writes.
    - `resume` starts each approved write once, in call order, and gives a rejection's message to the model as the
      call's result. It never uses an approval that expired or one decided by someone the approver rule refuses, and
      asks a fresh approval for changed arguments under the same call id. It lets one of two resumers start the write
      and gives the other `StepRunning`. After a process stopped with the write's start recorded, it answers
      `StepRunning` while the lease is live and `StepOutcomeUnknown` after it, never running the write again.
    - A fresh agent instance resumes the turn over the same in-memory store (`TurnApprovalTest`) and over a fresh JDBC
      store on the same database (`SqliteTurnResumeTest`, `PostgresTurnResumeTest`).
    - `pendingApprovals` lists a paused turn's undecided, unexpired approvals with their arguments and writes nothing.
      `decide` records an approval without running anything, records a rejection's denial with its message so a fresh
      agent instance's `resume` gives it to the model, and refuses a decider the rule refuses with nothing recorded.
      Both answer another owner's run and a missing one with `RunNotFound` and a finished one with `RunFinished`
      (`TurnDecisionTest`).
    - An approver the rule accepts lists a pending approval with its arguments and decides it without being the owner,
      and the owner's resume then runs the write once. A refused principal, a missing run and an unknown approval id are
      the same `RunNotFound` with nothing recorded. The same decision twice counts once and a contrary one is
      `ApprovalDecided` (`TurnApproverTest`).
    - A second resumer whose run the first finished and the in-memory store evicted meanwhile gets `RunNotFound`, and
      the write runs once. A run id used again after eviction never gets a version the evicted run had
      (`EvictedRunResumeTest`, and through `removeFinishedRun` `ExecutionStoreContract`).
    - `streamTurn` ends with the same turn. `invoke` and `stream` refuse such a step with KAIT-E135 before any of its
      tools runs. `Tool.admit`, `ManagedTool.call` and `asUnmanagedPort` never run such a tool: only a runtime admits
      it, through a protected `Agent` member (`TurnApprovalTest`).
    - Every approval of a step is settled before its first write, and a binding that changed refuses the step or the
      call (`TurnStepBindingsTest`).
    - Decisions are checked together, never write the run's state and leave a concurrent write's record intact
      (`TurnDecisionsTest`).
    - A moved conversation or another checkpointer kind refuses the resume before any write (`TurnConversationTest`),
      and so does another tool setup (`TurnChangedAgentTest`).
    - Only the owner resumes, and another owner gets what an unknown run gets (`TurnOwnerTest`).
    - An approver's changed arguments of a tool declared editable run in place of the model's, once, with the
      idempotency key and step intent of the changed call and a note to the model. The tool's `allow` check and the
      agent's restrictions decide the changed call. A tool not declared editable, another tool's input and arguments
      that do not decode are KAIT-E140 with nothing recorded. An edit after expiry is `ApprovalExpired`. Arguments that
      move the call to another domain version are refused where the call runs. An edit recorded while a resume settles
      the step runs on its next pass. A later step reusing the call id asks a fresh approval. A started step whose
      intent names other arguments than the approval permits is never read back. A resume after the changed call started
      runs neither call (`TurnApprovalEditTest`).
    - No stop, lost answer or repeat in a search over "ask, approve with other arguments, go on" books twice or books what
      the approver replaced (`EditedApprovalSearchTest`).
    - Two calls of one reply with the same tool and arguments, under one call id or two, are two approvals. A decision on
      one says nothing of the other, and only the rejected call reads the rejection (`EqualCallApprovalTest`).
    - `finishExpiredTurns` finishes a waiting turn whose approvals all expired past the grace, decided or not, once,
      after which resume, decide and decisions get `RunFinished`. It leaves a turn inside the grace, a running turn,
      one with a started call and a run that is not a turn. It also leaves a turn with a live approval, which is then
      decided and used once, and a turn a resume moved after the sweep read it (`ExpiredTurnSweepTest`).
    - `finishExpiredTurns` finishes a turn that waits for a child agent's approval with the runs below it
      (`ChildAgentApprovalTest`), and two processes sweeping at once finish each turn once (`SqliteTurnResumeTest`,
      `PostgresTurnResumeTest`).
    - The interface's default `listApprovals` lists what the in-memory store lists (`DefaultApprovalListingTest`). Every
      store lists them by expiry, paged and filtered, an expired one read as expired. Every store that issues references
      gives each approval its own, revealing nothing and resolved on every instance (`ExecutionStoreContract`).
    - Every view of a pending approval carries the store's reference, the agent resolves it, and another store's or an
      evicted run's resolves to nothing (`TurnApprovalReferenceTest`).
    - A pause reaches no `afterAgent`. A turn cancelled before its first save runs its hooks again on the resume and asks
      the model once, and a turn that stopped and is resumed tells `afterAgent` each of its ends (`TurnHooksTest`).
    - Limits, usage and provider attempts count the whole turn (`TurnLimitsTest`), a write in flight at a stop included,
      while a rule that reads each call alone is told of no write in flight (`WriteInFlightLimitsTest`).
    - Damaged or older state, an unknown approval and a missing store are coded refusals (`TurnErrorsTest`).
    - A turn that ends drops its history from the run's state (`TurnDataTest`).
    - Only the runtime creates turn types, with `streamResume` and an expired approval reading `Rejected` on the stream
      and in history alike (`TurnNamesTest`).
    - The JDBC stores pass their contracts on PostgreSQL under read committed, repeatable read and serializable, where a
      database abort for contention becomes the same version conflict, and on SQLite with a held lock.
    - Steps of several runs that count toward one total wait for each other at each of the three levels, and so does the
      deletion of finished runs; no change is tried again (`PostgresExecutionStoreContract`).
    - A store transaction that moved the isolation level of a PostgreSQL connection and then fails leaves the
      connection at the level and commit mode it had; when the rollback fails as well, the transaction stays open with
      auto-commit off, the caller gets the first failure with the rollback's suppressed, and nothing of the change is
      stored (`PostgresExecutionStoreContract`, at each of the three levels).
    - The JDBC store refuses to decide an approval of a finished run.
    - `createSchema()` refuses tables of another shape or schema version with KAIT-E217.
    - Two JVMs racing one durable step get one effect per run, and a step killed mid-block stays Started and is not run
      again (`TwoProcessTest`). The same test records that a plain run-scope call of a write with a key function runs
      again after a kill.
    - A reconciler that fails a step while its owner, on another data source, is still in the block keeps its Failed
      record. The owner's effect happens and its record is refused with KAIT-E126 `StaleVersion`. A retry under a new
      step version with the same key gets the first booking back from a system that deduplicates
      (`SqliteLiveOwnerReconcileTest`, `PostgresLiveOwnerReconcileTest`).
    - Under a run lease one worker holds a run at a time and the next lease is numbered one higher.
    - Renewals change no version.
    - A paused worker that lost its lease records nothing, not even an identical outcome, and its late release keeps the
      successor's lease.
    - A caller cancelled as its lease commits gives it back, so the next worker gets the run at once (the JDBC classes).
    - A refused renewal or a silent watchdog cancels the work.
    - Changes from outside the lease are refused while approval decisions are not.
    - A run created outside any lease cannot be leased (`InMemoryRunLeasesTest`, `SqliteRunLeasesTest`,
      `PostgresRunLeasesTest`).
    - A change without the live lease leaves state, steps, approvals and version as they were, also from a coroutine that
      escaped its lease while a successor holds the run. A former owner's renewal ends its own work and leaves the
      successor's lease alone (`InMemoryRunLeasesRefusalTest`, `SqliteRunLeasesRefusalTest`,
      `PostgresRunLeasesRefusalTest`).
    - A turn that waits for a person closes its segment, and its resume goes on in the same record
      (`InMemoryRunRecordsPauseTest`, `SqliteRunRecordsPauseTest`, `PostgresRunRecordsPauseTest`).
    - A later lease records an open write as completed at once, and as failed only once the lease in the write's intent
      ended. A worker that comes back to a step another one recorded as completed records nothing more, and of two that
      record a step at once one wins (the same three classes).
    - Work that blocks its caller's only thread for longer than the lease keeps the lease, and so does work beside other
      work that blocks every thread of the shared dispatchers (the same three classes).
    - A change that waited past the lease end on the database's time rolls back. `migrateSchema()` moves version 4
      tables to 5 keeping every run. An enrolled run never enters a step started before (the JDBC classes).
    - Two JVMs leasing one run run its step once. A process killed after acquiring, after the start, after the effect or
      after the outcome is followed by one that runs an absent step once and never a started one (`TwoProcessTest`).
    - Every new turn is leased: a second process that resumes a turn at work is refused before its model is asked, a turn
      that waits for a person holds no lease, and `recoverTurns` goes on with the turns of a killed process, returns an
      open write and never settles it. Two recovery jobs at once resume each turn once (`RecoverTurnsTest`,
      `SqliteTurnResumeTest`, `PostgresTurnResumeTest`).
    - A model call that blocks the only thread of its caller for longer than the lease keeps its turn
      (`RecoverTurnsTest`).
    - A turn that 0.3.0-alpha.1 began without a lease ends on this build, and a leased turn of this build ends on
      0.3.0-alpha.1 once its lease is over and not before (`SqliteEarlierReleaseTurnsTest`,
      `PostgresEarlierReleaseTurnsTest`). A turn that 0.4.0-alpha.1 or this build leased ends on the other once its lease
      is over and not before (`SqliteNewestReleaseTurnsTest`, `PostgresNewestReleaseTurnsTest`).
    - 0.3.0-alpha.1 and this build on one database finish what the other left, in both directions: a turn with a child
      agent, a stop, calls counted against `limitTotal`, a file, a read step, an expired approval and a reconciled write.
      0.3.0-alpha.1 cannot reconcile or finish a turn of this build outside its lease, and a refused try changes
      nothing. This build reads the run record after every commit of 0.3.0-alpha.1
      (`SqliteEarlierReleaseOperationsTest`, `PostgresEarlierReleaseOperationsTest`).
    - 0.4.0-alpha.1 and this build finish what the other left in the same cases, and each reconciles and finishes a turn
      of the other without being given its lease. A write of a killed process whose own lease is not over is recorded as
      done by the other version and as not done by neither. A record whose last event was deleted is refused by both, and
      its turn goes on in the other (`SqliteNewestReleaseOperationsTest`, `PostgresNewestReleaseOperationsTest`).
    - A plan in a run scope (a plan step, three researchers, an approval, two writes) is stopped before and after each
      change it stores, and each change is refused once: the next entry ends it with each write once
      (`InMemoryPlanThatWritesTest`, `SqlitePlanThatWritesTest`, `PostgresPlanThatWritesTest`). A JVM killed in the
      approved write is followed by one that ends the plan (`TwoProcessTest`).
    - A later lease never enters a step an earlier one left started. A lost lease leaves the step started and calls no
      tool. A scope kept past its lease does not borrow the next (`DurableStepLeaseTest`).
    - A fatal error or a throw after an unknown write leaves the step started (`DurableStepSettlementTest`).
    - Tenant context alone does not namespace history, but namespaced conversation ids do (see [Limits, retries and
      middleware](production.md)).
    - A child agent's delegation is stopped after each store write in turn. The child's write runs at most once,
      neither model is asked again for a recorded answer, and usage is charged once (`ChildAgentTest`, and over SQLite
      and PostgreSQL `JdbcChildAgentTest`).
    - A run scope's tool port refuses a child agent's tool with KAIT-E135, with a store and without one, and creates no
      child (`ChildAgentTest`).
    - The root shows the arguments and binding of the write that waits one or two agents down. A decision from another
      tenant or under an unknown id records nothing, a repeated one is recorded once, and a resume without decisions
      records no verdict. Leases are taken from the root down and given up from the child up (`ChildAgentRootTest`).
    - Of two stores that resume one root at once one goes on, and after a cancel at any of nine points another one leases
      both runs at once and the child's write runs once (`SqliteChildAgentTakeoverTest`,
      `PostgresChildAgentTakeoverTest`).
    - A parent whose lease ended cannot settle its child.
    - The child's approval is shown and decided once through the root, also from a grandchild
      (`ChildAgentApprovalTest`).
    - The parent's attempt cap (64 for the tree by default), budget and the earlier of the two time limits hold over the
      child (`ChildAgentLimitsTest`).
    - Failures, cancellation, unknown writes and a deleted child leave no child settled twice (`ChildAgentFailureTest`).
    - A decision for a child that ended, is gone or is held by another worker is answered from the parent's own stored
      state. A parent that finished is still `RunFinished`, and no write runs twice (`EndedDelegationTest`, over SQLite
      and PostgreSQL `JdbcChildAgentTest`, on the turn routes `ChildAgentRoutesTest`).
    - Streamed events carry the child's run id and one `Turn` ends the stream (`ChildAgentStreamTest`,
      `ChildAgentRoutesTest`).
    - A turn refused with 401 or 403 sends the same messages on resume, its attempts add up over resumes, and a stop
      around the history save or among the `afterAgent` hooks repeats neither.
    - A write with an unknown outcome is reconciled before a failed model call is resumed (`TurnRecoveryTest`).
    - A turn whose finish was not stored is finished by a resume, in memory and over SQLite, unless an `afterAgent` hook
      may have run (`FailedFinishTest`). A run that 0.2.0-alpha.2 left stuck there is told by its record and ended with
      `finishRun` (`EarlierVersionStuckRunTest`).
    - What turn format 6 holds is pinned, and a turn of format 5 is saved in it before its next work
      (`TurnFormatSixTest`). The formats 2 to 5 are still read (`TurnFormatThreeTest`, `ConditionalApprovalTest`,
      `ShortenedHistoryTest`, `EarlierVersionTurnTest`).
    - An `onlyWhen` condition is asked once per call, and its kept answer holds in the next process after it flipped. A
      condition that throws needs a person, and a call `allow` denies is not asked about (`ConditionalApprovalTest`).
    - A rule over the turn counts an amount split over one reply, over several and over a restart, an approver's changed
      amount, a running write and one with an unknown outcome. A crash at any point of the turn refunds no more than the
      limit without a person (`CumulativeApprovalTest`, `CumulativeLimitCrashTest`).
    - Turns written by 0.2.0-alpha.2 resume under it (`EarlierVersionTurnTest`).
    - Each limit goes on over a pause and a crash (`LimitScopesTest`), and a failed model attempt is charged with what
      it is known to have used (`FailedAttemptBudgetTest`).
    - A limit over every run counts calls of one reply, of several turns and of two stores that start together, keeps the
      amount of an unknown outcome, and settles it when the call is reconciled (`StoredLimitTest`,
      `SqliteStoredLimitTest`, `PostgresStoredLimitTest`). A crash at any write of the step never leaves the total below
      what ran. A token limit over every run is checked before each attempt and charged after it (`StoredBudgetTest`).
    - The tool that reads on in a cut output stays when a middleware narrows the tools by name (`ReadToolOutputTest`).
    - A stop asked before each stored change of a turn, for both endings, starts no write after it and lists what
      completed, what may have landed and what never ran. A handler that runs ends first, a "yes" given before a stop to
      finish never runs, and a turn that rested goes on once (`StopRunTest`). The same with a child agent, asked of
      either run (`StopRunChildTest`), and with the stop sent from a second store at the same moment
      (`SqliteStopRunTest`, `PostgresStopRunTest`). A worker of 0.2.0-alpha.2 does not look for the request
      (`TwoVersionTest`).
    - An approver's note is kept within its bounds, or the decision is not made, and is in no event and no model
      request (`ApprovalNoteTest`).
    - A change in the application's own database and the record of its step are one commit: a call that comes at the same
      time, comes back during a deletion, or follows a lost commit answer makes no second change, in a transaction of
      Kait's or of the caller's (`TransactionStepTest`, `TransactionStepWhileDeletedTest`). A process killed in the block,
      before the commit or after it leaves both or neither, and a process of 0.3.0-alpha.1 or of 0.4.0-alpha.1 reads the
      step as its own (`TransactionStepProcessesTest`). The guide's own transaction makes the same call again after a
      `commit()` that throws: it finds the change that was stored, makes the one that was not, and says "not known" when
      that fails too (`OwnTransactionTest`).
    - From Java a transaction step takes a change that throws `SQLException`, and Java and Kotlin find each other's changes
      (`TransactionStepsJavaTest`, `TransactionStepTest`).
    - A transaction step under the run id of the scope around it is refused by name, from Java and on a connection of the
      caller, and is not reported as unknown (`TransactionStepsJavaTest`, `TransactionStepTest`).
    - From Java an unknown write is listed, settled once with who said so, and read back, and a second, different answer
      is refused with an exception that Java can catch by its class (`StoredRunsJavaTest`, `SettleAWriteJavaTest`).
    - From Java each JDBC store opens with a data source and a dialect, takes a codec as the next argument, and makes, moves
      and clears its tables without a coroutine (`JdbcStoresJavaTest`).
    - `verifyWrites` counts a row of the application's own database at its commit, so one that is rolled back is no write
      (`TransactionStepVerifiedTest`).
    - A service and a transaction step that are stopped before and after each commit of their database tell a caller who
      asks again what they tell without a stop, also with two transactions open at once (`StoppingDatabaseTest`,
      `TransactionStepVerifiedTest`).
- E:
    - A `perTool` timeout for a name that is no tool logs one WARN naming it, and names that are all tools log nothing
      (`ToolTimeoutMiddlewareNamesTest`).
    - Guardrails trip before any model call on input and never leak the checked text, and in a run scope check the
      latest user message of each model port call.
    - A listener sees a run scope start and end.
    - A listener is told once of each call that a check, a person or a limit refused, also when a later resume reads the
      refusal back, and of no call that ran or that something else refused (`ListenerRefusalTest`).
    - A strategy written only on a run scope's raw ports (streamed draft, critique with one tool round, streamed
      revise) is stopped by the input guardrail, a third-party beforeModel policy, budget (KAIT-E111), deadline
      (KAIT-E103), attempt cap (KAIT-E102) and cancellation. Its listener boundaries and ordered events arrive.
    - Listener failures do not change the run unless mandatory.
    - Listener records carry their run id and each tool call's outcome, the write's own also outside a middleware that
      rewrites it, and a delegation that pauses is told once, when it ends (`ListenerPausedDelegationTest`).
    - The output limit keeps a completed write successful and never asks for it again.
    - Tool search (`ToolSearchMiddlewareTest`) offers a found tool from the next model call on, and a tool that was not
      found does not run. A found write keeps its `allow` check, a restriction, a call limit and an approval. A second
      agent over the same store has what the first one found, stopped in the search or after it. The run record lists the
      tools of each step, 6 of 201 in one case. Nothing matched is a result; a blank query, a matcher that throws and one
      that returns a tool of its own (KAIT-E262) are errors. No test asks a real model whether it searches when it should.
    - Old tool results (`OldToolResultsMiddlewareTest`): the results of the last exchanges stay whole and each older one
      is one line; a call and its result stay a pair, and an error, a short result and a tool outside the block stay as
      they are. A resumed run sends the requests of a run that was not stopped. A write tool and a number of exchanges
      under 1 are refused.
    - The reason of a tool call limit and of both budgets ends the error of the call that was stopped and is in the
      manifest and the stored configuration; without one, or with a blank one, both are as before (`LimitReasonTest`).
    - Summarization keeps tool pairs together.
    - Middleware model calls are metered like loop calls, and a tool's `KaitRun.callModel` call is metered but skips
      `wrapModelCall` (`CallModelBypassTest`).
    - Parallel model port calls all complete once they passed the budget check, so both budgets overshoot by the calls
      in flight and by one call when calls are sequential. The model and tool call limits, the attempt cap and the
      deadline are not overshot (`ParallelCallBoundsTest`).
    - `withBudget` and `budgetMiddleware` trip on token and cost limits past `Int.MAX_VALUE` tokens, and a run's usage
      saturates there (`BudgetPastIntRangeTest`).
- F:
    - `Retry-After` is read as ASCII delay seconds, with decimals too, after `retry-after-ms`, or as one of the three
      HTTP date forms with a matching weekday and real day, to the millisecond. It is kept on a 5xx and a 429 rate limit
      and dropped on a client error, a quota 429 or a repeated header. A redacted certificate failure keeps its type and
      is not retried (`OpenAiRetryAfterTest`).
    - A reply, stream event or error body over its limit ends the call (`ProviderReplyLimitsTest`). So does a connection
      silent for its limit, before the answer or inside a stream, while a stream that keeps sending outlives it
      (`SilentConnectionTimeoutTest`).
    - Each call logs the provider's request id and names Kait in `User-Agent` (`ProviderCallIdentityTest`).
    - Request shapes for both API modes.
    - Mid-stream failure throws a typed provider error.
    - Error bodies are redacted and bounded.
    - An in-body string error code is not a status, a deterministic one is not retried, and an in-body rate limit is a
      rate-limit error.
    - An exhausted quota (`insufficient_quota`), in an HTTP 429, a 200 body or a stream, is a provider error that is
      never retried, in both APIs.
    - Cancelling while an error body is read stays a cancellation, never a provider error.
    - Each `extraBody` field replaces Kait's default for it whole, and never the model, stream, messages, tools or
      format the request fills (`OpenAiRequestOptionsTest`).
    - A streamed tool call keeps the first non-empty id and name in both API modes, and a repeated or emptied one
      changes neither. Whole arguments repeated in Chat Completions deltas concatenate and are rejected, never executed.
      A Responses call without `call_id` takes its item id.
    - A Chat Completions delta without `index` continues the current call unless it carries another id, alone, in one
      chunk with others, or mixed with indexed deltas. A Responses event found only by output index or by neither key
      joins the call it belongs to (`OpenAiStreamToolCallDeltaTest`).
- G:
    - A write that ran past `toolCallTimeout` answers 409 `unknown_outcome`, never retryable, and a read 504
      `tool_timeout` (`ToolCallTimeoutHttpTest`).
    - A denied call goes back to the model and the JSON route answers 200, and it answers 403 `tool_denied` when the
      agent throws on tool errors (`ErrorStatusMappingTest`).
    - The same client conversation id is isolated per authenticated principal, and the anonymous namespace cannot
      collide with a principal.
    - A missing or blank conversation id is stateless.
    - The documented error table matches the route mapping, and a provider error with status 429 is not retryable.
    - Once a write tool's handler ran in the request no failure is retryable on the JSON or SSE route, while one after
      only a read stays retryable (`KtorErrorTableTest`, `RetryableAfterWriteTest`,
      `Alpha1AuditRetryableAfterWriteTest`).
    - The stream route answers 200 and reports a run failure before any model call as its `error` event
      (`SseTerminalErrorExactJsonTest`).
    - A full registry answers 503 `run_capacity` with a `Retry-After` of 1 to 5 seconds (`ErrorCorrelationTest`). A
      registry closed when the server stops lets a started write finish. A custom route can address an anonymous run.
    - A run started by a request inside `withBudget` is stopped by that budget (`RunObservationTest`), as is a registry
      run started inside one after the block returned (`RunRegistryTest`).
    - A registry run cancelled before it was dispatched asks no model and ends cancelled once for every observer
      (`RunRegistryEarlyCancelTest`).
    - The JSON response carries the id of the run that answered.
    - The token, tool, custom and completed SSE events and the chat request JSON are pinned byte for byte, and the error
      body is pinned as `KaitErrorResponse` JSON but not as an SSE `error` event.
    - Unknown chat request fields are ignored, and no 400 body for a malformed, mistyped or incomplete request carries
      serializer wording (`ChatBodyErrorJsonTest`).
    - The turn routes pause, list, decide and resume a turn over JSON and SSE with the write run once.
    - Another principal's turn and a missing one get the same 404 body on every route.
    - A `by` in the decision body is ignored and a decider the rule refuses gets 403 with nothing recorded.
    - A rejection's message reaches the model on a later resume request.
    - A second resume of a finished turn is 409 `run_finished`, says to read the conversation before sending again, and
      runs nothing.
    - A request without a principal is 401 with `allowAnonymous` set.
    - The documented turn conflict table matches the mapping, none retryable after a write (`TurnRoutesTest`,
      `KtorErrorTableTest`).
    - A rate limit or run timeout on start keeps the turn, is not retryable and says to resume, and the resume goes on.
    - A rate limit on resume before a write stays retryable and the repeated resume goes on.
    - A rate limit after an approved write ran is not retryable on the route and its stream form, says a write ran, and
      the later resume answers from the record with the write run once.
    - A tool timeout that finished the turn is not retryable and says to start a new turn.
    - A turn at work in another request is 409 `turn_running` with the seconds left of its run's lease in `Retry-After`,
      1 to 30 whatever the lease of its write is. The header is never under 1 or over 60, and the stream form has none
      (`TurnRoutesRetryableTest`).
    - A start sent again with its `Idempotency-Key` gets the same status and body and runs no second turn: after the turn
      ended, failed or was stopped, after a resume finished it, after its process stopped, and when equal requests arrive
      at once. While the turn is at work it is 409 `turn_running` with `Retry-After`. A key with another message,
      conversation or run id is 422 `KAIT-E290`, another principal's equal key is another key, and routes without
      `idempotencyKeys` ignore the header (`SqliteIdempotencyKeyRoutesTest`, `PostgresIdempotencyKeyRoutesTest`,
      `IdempotencyKeyHeaderTest`).
    - A manager the rule accepts lists and approves by `approvalRef` and the requester's resume pays once.
    - The requester is refused on both routes and the approval stays pending.
    - An outsider gets the same 404 body as a missing turn or an unknown reference on both approver routes, without
      arguments.
    - With `tenantOf`, the same principal id in two tenants never reaches the other's turn. An `approvalRef` that leaked
      to another tenant is the missing-reference 404 there on both approver routes, for a principal the rule would
      accept, with the approval left pending.
    - The `approvalRef` is the store's reference, which reveals no run id, step, tool, principal, tenant, approval id or
      arguments, another store's is 404, and a decision through one approval's reference for another is 400.
    - An accepted approver's items carry `requestedBy` and `domainVersion`, and no answer to the owner or an outsider
      does (`TurnApproverRoutesTest`).
    - A `principalId`, `tenantOf` or `context` resolver that runs into a time limit of its own is answered 500
      `internal_error` and logged, on the chat, structured output, run and turn routes (`ResolverOwnTimeoutTest`).
    - The structured output route answers the registered type with its run id and reported usage and no text, whatever
      schema the client sends.
    - It repairs an invalid reply inside one run with one history save.
    - It never calls the model for a rejected request, a missing identity or a failing context resolver.
    - It answers a reply that stays invalid 502 `KAIT-E105` without the model text.
    - It keeps a timeout or a failing serializer after a write not retryable without running anything twice.
    - It sends nothing after a disconnect at any await.
    - It runs a repeated request again, so only a business key keeps one effect (`StructuredOutputRouteTest`).
    - It gives a typed agent the resolved context once, goes on with a stored conversation as two calls in process do, and
      refuses a tool that needs a person's approval without running or saving anything (`StructuredOutputRouteParityTest`).
    - Two routes racing on one JDBC conversation save once and answer the other 409 `KAIT-E124` with one model call each
      (`SqliteStructuredOutputRaceTest`; the PostgreSQL form only with `KAIT_TEST_POSTGRES_URL`).
    - The stop route takes the turn's owner alone and records the caller as who asked; a body with a field it does not
      know stops nothing (`TurnStopRoutesTest`).
- H:
    - A server's `readOnlyHint` never makes a tool read-only.
    - Undeclared imported tools are write-gated and deny by default.
    - Nested schemas survive import and export.
    - A tool removed on the server fails closed.
    - An imported write the server answers with an error is `Failed`, and one whose call throws is `Unknown`.
    - An exported tool answers a failure other than a denial or `ToolException` without its message
      (`McpImportExportEdgeTest`).
    - A pinned import compares the UTF-8 bytes of each description with its pin and lists the server's tools once. It
      refuses the whole import on one missing or changed tool without quoting the server, and leaves a pinned write
      denied by default (`PinnedMcpToolsTest`).
    - A server that changes its tools after a pinned import is called as before, and a pinned write whose connection drops
      is Unknown and sent once (`PinnedMcpToolsAfterImportTest`).
    - An imported write with an approval pauses the turn with the arguments the model sent and reaches the server once,
      after the approval (`McpApprovalTest`).
    - A result's image, audio and resource blocks are named to the model, one line for each kind, without their content,
      and structured content beside such a block and no text is left out and named too (`McpDroppedContentTest`).
    - A call ends at `callTimeout`, or at the SDK's minute without one, and a write that runs over ends Unknown
      (`McpPeerTest`).
    - A write on a client that has no transport is not sent and ends Failed, and a repeat is a new call with a new key;
      a write the transport or the SDK refuses, or whose connection closes after the call, stays Unknown (`McpPeerTest`).
      So does one that is answered with HTTP 503, and one whose event stream ends without a reply, at `callTimeout`
      (`McpCallTimeoutTest`).
    - An import that cannot list the server's tools, on a client without a transport or when a `tools/list` request ends
      with an MCP error, fails with KAIT-E104 and says what to do (`McpPeerTest`, `PinnedMcpToolsTest`).
    - An exported tool carries `readOnlyHint`, and one that needs a person's approval is refused at setup with nothing
      exported (`McpImportExportEdgeTest`).
- I:
    - `FakeModel` consumes its script in order, records requests, and fails with an AssertionError when exhausted, naming the
      model call by its position.
    - Scripted steps compare by value.
    - Tool-call arguments written as JSON text make the same step as the object, text that is not a JSON object fails
      while the script is built, and `remainingSteps` counts the steps left (`FakeScriptTest`).
    - What is a commit of a watched data source: a transaction, a statement and a batch in auto-commit mode, `COMMIT` in
      SQL. A stop rolls back what is open on every connection, refuses what the stopped process still does as a lost
      connection does, and gives a pooled connection back as it was lent (`StoppingDataSourceTest`).
    - A commit says what it did by verb and table, and no value of a statement gets into a report (`SqlWorkTest`,
      `StoppingDataSourceTest`).
    - Three faults in a desk without an agent are found by what the guest who asks again is told: a row deleted before the
      answer, a claim committed before the work, a change kept in memory. The repaired desk passes, each history replays
      from its text, and a report has every rule that broke (`StoppedDesksTest`).
    - `verifyEffects` finds the same three without a store, a refund paid twice after a stop, and a caller who only gets
      errors although the refund was made. An honest "I could not" after a lost answer is no finding. A search that could
      play nothing fails and says what to do (`VerifyEffectsTest`).
    - Another answer after a stop is a finding that says how to accept it. `sameAnswer` accepts what it names and excuses no
      refusal and no second effect. An error that is not fatal to the JVM is the outcome of its call, and a fatal one ends
      the search (`VerifyEffectsTest`).
    - A stop stays a stop behind a host that wraps what a tool throws, throws an error of its own, makes a text for the
      model of it or tries again (`WrappingHostTest`).
    - A report tells work that was done from a mark that was committed before it, and offers no accepting line for work that
      was not done or for the text of a database error (`StoppedDesksTest`, `CauseOfAFindingTest`).
    - A search that cannot go on names the exception, its place and its cause, or the two answers that differ, and no
      model of Kait in a service that has none (`CauseOfAFindingTest`).
    - After a stop a transaction manager that cleans up only after an exception is free for the next process. A client that
      waits for a process which stopped on another thread is interrupted, or its wait is reported (`CauseOfAFindingTest`).
    - A connection that breaks at a commit says the same whether the commit was carried out or not, is of no use after it,
      also for a rollback, and goes back to its pool as it was lent; a new one works (`StoppingDataSourceTest`).
    - A desk that says "it failed" or takes a refund back in its `catch`, although the commit was carried out, is found, and
      the same desk that reads its row again passes. A failure that a call hides is found by a later call that looks, and
      a pass without one counts it (`FailedCommitTest`). From Java too (`VerifyEffectsJavaTest`).
    - A budget too small for all histories holds the stops first (`FailedCommitTest`).
    - The same proxy with a new object behind it is a new process, and with the same object it is not
      (`CauseOfAFindingTest`).
    - The command of a report is one of the build that the test belongs to, with the name of the test (`ThisTestTest`).
    - A desk whose rows outlive a history is not passed: a deleted row, a claim, a cancelled booking, a refused insert and
      another number of rows each give "cannot search", and a database for each history finds the fault. An honest desk with
      another id in each answer passes. Only the two runs without a fault are compared, and no history in which a commit
      breaks (`CarriedRowsTest`, `SqlWorkTest`).
    - A report says what a call that was cut changed when it was made again, and what it had committed before too. A call that is
      cut between two commits of its own is told first to make them one, but not where a call to the outside system or a
      second database with a name is part of the work. It says what a repeat can go by when the call takes no id, and asks for
      one repair when a lost answer ends as the stop above it did, but not when the service made a no of it (`RepeatedCallTest`).
    - What each new connection defines first is no commit of a call and "Not searched" names it. A commit that may have changed a
      row, the first connection of a history and a definition of the service itself still count (`ConnectionSetUpTest`).
    - The file of a kept history that is not there is named first, and restoring it settles it. A pass says that the search does
      not know whether the answer it quotes for a kept history is right (`KeptHistoriesTest`).
    - Every kept history is played, unless one of which nothing can be said ends the run before any had something to report. The
      report names each that breaks a rule, with its file and the command that runs it alone, and each that cannot begin. When only
      one breaks a rule, the report is that of this one alone, also when the others have a line of their own to say. The same holds
      for the histories of `replay` and of `KAIT_VERIFY_REPLAY`, and one that is named twice is played and counted once
      (`SeveralKeptHistoriesTest`, `DoubleRefundTest`, `VerifyWritesBaselineTest`).
    - A pass says first when no call changed a row. It shows two answers that differ, and names a change whose rows the driver
      did not count (`CarriedRowsTest`).
    - The connections that a framework opens with `StoppingDriver` are stopped at and broken as those of `stopping(...)`, and
      what `kept { }` commits is no commit to stop at. A pool from before the search, a pool that outlives a stop and two
      searches at the same time are refused with what to do (`StoppingDriverTest`).
    - The connections of a service that calls `DriverManager` are stopped at and broken in the same way while
      `StoppingDriver.replaceDrivers()` is open. Closing it puts the former drivers back in their order, also after a test that
      throws and when a driver cannot be taken out, and a second one at the same time is refused. A driver of the database that is
      registered after it gives a stopped service a connection past the search, and the search fails and names it. A pool that names
      `StoppingDriver` itself is searched whatever is registered (`StoppingDriverTest`, `UrlDeskTest`, and `UrlDeskJavaTest` in Java).
    - A Spring context that is closed and started again for each process, with `StoppingDriver` named by the argument of the
      start, is searched: the desk that deletes is found, the repaired one passes, and the driver of the database or the
      bean of the old context is refused with what to do (`BookingDeskTest`, 1 test, and `DeletedBookingTest`, 3 tests, in
      Java, of the doc snippets). Neither Quarkus nor Spring Boot is in the build.
    - A wrapped call returns what its block returns, and one that throws is no effect (`WrappedCallTest`).
    - A counterexample is thrown as `RuleBrokenByCounterexampleError`, and a search that cannot be made is not. Its report is a
      file in the build folder that begins with the broken rule. A file that cannot be written hides nothing, and where `CI`
      is set there is none (`CounterexampleFileTest`, `SearchMovesTest`, `ThisTestTest`).
    - A pass names what each commit did, for the first eight, and each kept file that was played. The advice names a deleted row
      only where one was deleted (`VerifyEffectsTest`, `KeptHistoriesTest`, `KeptMovesTest`).
- J:
    - README and production examples compile and run verbatim, and the Kotlin blocks of the llms files equal compiled
      sources.
    - A third-party strategy and a toy runtime build against `kait-api` alone in preflight.
    - The approval service example pauses a requester's turn in one process and refuses the requester as decider. The
      approver approves and the requester resumes it in another process over the same SQLite file, with one booking. It
      books nothing on a rejection whose message reaches the model, and answers a resume before the decision with the
      same pending approval (`ApprovalServiceTest`).
    - The approval page's check holds a new message back until the waiting turn is decided and finished. Without it
      that turn's resume fails with KAIT-E124 and its approval stays pending (`TurnApprovalTest` of the doc snippets).
    - The tools guide's result check replaces an implausible read before the model reads it (`CheckedResultTest`).
    - The same restart scenario over PostgreSQL (`PostgresApprovalServiceTest`) runs only with `KAIT_TEST_POSTGRES_URL`.
    - The testing guide's first test (`HelloAgentTest`, 1 test) and the quickstart's (`FirstAgentTest`, 1 test) run on
      `FakeModel`. So does every program of the recipes (`RecipesTest`, 7 tests, and `WeatherAgentTest`, 1 test),
      except that the local model's asks a stub server.
    - The service that the README, the quickstart and the site begin with passes, and the one that deletes its row fails with
      the lines the pages show (`BookingDeskTest`, 1 test, and `DeletedBookingTest`, 2 tests, of the doc snippets).
    - The payout test of the README prints the pass that the quickstart shows, with the number of histories that both pages
      name (`PayoutsMadeNewEachTimeTest`, 2 tests).
    - `DocsPagesTest` (10 tests) checks that docs/errors.md has the codes and meanings of the DESIGN.md error table and
      every code of the source, and that the KDoc of `KaitConfigurationException` names its codes. It checks that every
      relative link and anchor in the README, docs, examples/README.md, the site's home page and llms files resolves,
      and that compiled code has every import of the llms files' import table. It also checks that docs/modules.md and
      the site's `llms.txt` state the tested Kotlin floor, and the first-screen rules of the README, the quickstart and
      the home page.
- K:
    - A run is one root span with one child per model call and per tool call that ran, retries counted on the model
      call's span and the run's token totals on its own.
    - No message, argument, result, id or exception text placed in a run reaches a span, and the model's name only as
      the application gave it.
    - A paused run ends its span at the pause and its resume opens no root.
    - Two runs with one id each end their own span once while the end races the job's completion (500 rounds).
    - A cancelled run leaves no span open.
    - A tracer that throws or an exporter that fails changes neither the result nor the number of model calls and writes
      (`OpenTelemetryListenerTest`).
    - A run records its model calls, tokens, tool calls and itself under the names, units and bucket boundaries of
      release v0.1.0 of the conventions; a retried model call counts once (`OpenTelemetryMetricsTest`).
    - No message, argument, result, id or exception text placed in a run reaches a measurement.
    - A meter that throws does not change the run.
    - Each model call with reported usage is one measurement in the two token histograms, a count of 0 included; a call
      without usage is in neither (`OpenTelemetryMetricsTest`).
    - Under the older names a run records calls and tokens as version 1.41 defines them, refusals under Kait's own name,
      and nothing under a current `gen_ai` name.
    - A cancelled run stays cancelled and repeats nothing when the tracer throws at every span end. The global
      OpenTelemetry sees no span, and the caller's span stays current in the model and the tools
      (`OpenTelemetryListenerIsolationTest`).
    - The spans are recorded in memory by the OpenTelemetry SDK.
    - No test sends them to a collector.

## Known gaps

The suite records this behaviour as `current behaviour - ...` instead of asserting it as intended. Each gap needs a
maintainer decision before it becomes a fix, and the test flips when the behaviour changes.

- Invalid MCP tool names: a remote name with spaces or punctuation
  imports and is offered to the model, which providers may reject.
  Only blank and duplicate names fail at import. Recorded in
  `McpImportEdgeTest`.
- Canonical hash number spelling: `1` and `1.0` (and `12.5` / `12.50`) hash differently, so an approval bound to one
  spelling does not permit the other. This is documented on `canonicalArgumentsHash` today. Whether semantically equal
  numbers should hash alike is a decision, because changing it changes every stored hash. Recorded in
  `ApprovalAndBudgetContractTest`.
- Tenant isolation is the application's: context, principal and
  approval bindings carry the tenant, but nothing namespaces history,
  run ids or idempotency keys automatically. See the tenant note in
  [Limits, retries and middleware](production.md).
- JDBC conversation versions after a delete are kept only while the high-water table is changed by the store alone. Rows
  of it deleted or lowered by hand, or a conversation table restored without it, are not tested. Versions loaded from
  version 1 tables before `migrateSchema()` can match again (see [stores](stores.md#moving-version-1-tables)).
- Run leases: cancellation is tested at the caller, in the block and by the watchdog, not at every suspension point of
  acquire, start, heartbeat, encoding, finish and release. A scope opened outside any lease and used inside a later lease
  still sees that lease. Checks use the database's time and the worker's watchdog, which assumes clocks that run at the
  same rate.
- Child agents: the check of the runs above a child and the child's write are two steps, so one write can land after its
  parent lost the lease. The tests expire a lease before the check and inside the write, not between the two. Real
  process kills are not used: a stop is a cancellation right after a store write, or a store that fails.
- Disabled acceptance tests: child runs with a chosen ownership, the only one left. See
  [Acceptance scenarios](acceptance-scenarios.md).
- Strategies written by hand in a run scope keep no position of their own. A plan whose steps are turns begun with `start`
  cannot pass a finished step on its second entry, charges twice when each entry takes a new run id, and runs a stored
  turn under another step's name when the plan is asked from a model again (`HandWrittenPlanTest`). Written with
  `turnStep` it goes on (`TurnStepCases` in `kait-strategies`, and `PlanThatWritesTest` in `kait-store-jdbc`, which stops
  it at every change it stores). A first two of three written with coroutines picks other winners on a
  second entry, and a loser that writes is cancelled in its write and writes again (`HandWrittenFanOutTest`).
- Repeated writes: the suite records that a key function's key reused for other arguments repeats after a restart, which
  Kait does not refuse (`ResumedOperationIdTest`). It also records that a write runs again in these cases (see
  [When a write can run twice](production.md#when-a-write-can-run-twice)):
    - under a transient retry policy (`UnknownWriteOutcomeTest`)
    - on a second stream request (`RunObservationTest`)
    - in two concurrent turns (`ConcurrentConversationTurns`)
    - for a plain call of a keyed write in a store-backed run scope after a restart (`TwoProcessTest`)
    - when a `durableStep` is rerun under a new version, under a new key (`ResumedOperationIdTest`)
- No test in any gate talks to a real provider, a real MCP server or a real executor of another framework. They use
  `FakeModel`, Ktor's test host and mock engine, scripted transports and a scripted executor.
- Containers: the tests of `kait-tools-code` against the fake `docker` command show what the module asks for and
  refuses, not what a daemon does with it. The ones that start containers are assumption-skipped where no container can
  start, and no gate runs them; `kait-tools-code/docker-tests.sh` does, on a machine with Docker. It ran last on commit
  3843d23d, on Linux (WSL2 kernel 6.18), Docker Engine 29.1.3, systemd cgroup driver, cgroup v2, built-in seccomp
  profile, not rootless: of 25 tests that start containers 23 passed and none failed. The one for the `runsc` runtime
  and the one for a rootless or user-namespace daemon did not run, because that daemon had neither. Not run: rootless,
  user namespaces, `runsc`, Docker Desktop on macOS and Windows, cgroup v1, other container engines.
  Two of the 23 are `DockerChartTest` (`examples/code-chart`) and `DockerSheetChartTest` (`examples/sheet-chat`), in
  which a tool without `onFile` keeps the program's files for the run. The checks that no container is left give one
  in the state `removing` thirty seconds, since the daemon finishes a removal after the run has returned.
- PostgreSQL store contracts are assumption-skipped without `KAIT_TEST_POSTGRES_URL`, so a green local run without a
  database says nothing about them. `preflight` ends with a line that says how many were skipped and that
  `requirePostgresSuite` is required before a release. The gate of RELEASING.md step 3 runs them on PostgreSQL 17 and
  leaves a record of the commit, the number of tests and that none was skipped. The Central upload runs no test: it stops
  unless there is such a record of exactly its commit (`checkPostgresRecord`, step 7). It trusts that file.
- Without that variable, `PostgresStructuredOutputRaceTest` and `PostgresIdempotencyKeyRoutesTest` in `kait-ktor` and
  `PostgresReadChildrenTest` and `PostgresTurnStepTest` in `kait-strategies` are assumption-skipped too, and
  `requirePostgresSuite` reads their results as it reads those of `kait-store-jdbc`. The PostgreSQL test of
  `examples/approval-ktor-postgres` is excluded by its build, not skipped, and the pgvector tests of
  `kait-rag-langchain4j` need a database of their own (`KAIT_TEST_PGVECTOR_URL`): `requirePostgresSuite` reads neither.

### Disabled tests

Every test marked `@Ignore`, and what is missing for it to pass. `./gradlew checkDisabledTests`, part of `preflight`,
fails when this list and the annotations in the tree differ.

- `ChildRunCancellationTest.kt`:
  `a managed-owned child run follows its declared ownership policy when the parent is cancelled`.
  Runs owned by the runtime do not exist yet, so there is no ownership rule to test.

### Skipped on every machine

Tests that an assumption skips wherever they run. They are not disabled and do not depend on the machine, so neither the
list above nor the [threat model details](threat-model-details.md#tests-that-are-skipped) names them.

- `ServiceIndexTest.kt` (`examples/doc-snippets`), three cases it takes from `PassageSearchContract`:
  `a read by locator keeps to the documents it names and to the scope`,
  `a read by locator returns what the scope has at that place` and
  `the limit of a read by locator counts matches only`.
  The contract skips its cases of a read by locator for an index that has no `fetchAt`, and the guide's example index
  has none.
- `ServiceIndexTest.kt`, and `LangChain4jDocumentIndexContractTest.kt` and the pgvector contract tests in
  `PgVectorContractTest.kt` (`kait-rag-langchain4j`), nine cases each from `PassageSearchContract`:
  `a text search finds every passage of the scope with one of its terms`,
  `a term is literal text`,
  `a term is found across a line break`,
  `pages of a text search give every match once and in one order`,
  `a cursor of another text search is refused`,
  `a text search keeps to the documents it names and to the scope`,
  `the list has the documents of the scope`,
  `pages of the list give every document once and in one order` and
  `a cursor of another list of documents is refused`.
  The contract skips them for an index that does not have the ability, and these have neither a text search nor a list.

All of them run for `InMemoryDocumentIndex` (`InMemoryDocumentIndexContractTest`).
