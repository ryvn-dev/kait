# Coverage ledger

What the test suite checks, section by section, and what it does not.
Counts are `@Test` annotations in the tree; a disabled (`@Ignore`) or
assumption-skipped test counts in its section and is called out under
known gaps. Update this page in the same commit that adds or removes a
test file, so the ledger never claims coverage the tree does not have.

## Sections

| Section | Area | Where | Tests |
|---|---|---|---:|
| A | Contracts: errors, content parts, canonical hash, approvals, budget values, token estimate | `kait-api/src/test` | 115 |
| B | Agent loop and runtime: invoke/stream, retries, limits, hooks, reask, structured output, strategies | `kait-core/src/test` (loop, runtime, strategy files) | — |
| C | Tools and the gate: read/write tools, `allow`, restrictions, idempotency, parallel effects, unknown outcomes | `kait-core/src/test` (tool, gate, outcome files) | — |
| D | Stores and durability: checkpointer, conversation and execution stores, durable steps, version conflicts | `kait-core/src/test`, `kait-store-jdbc/src/test` | — |
| E | Middleware: guardrails, listener, summarization, tool timeout and output limit, budget | `kait-middleware/src/test`, budget files in `kait-core` | 227 |
| F | Provider wire: Chat Completions and Responses shapes, streaming, error mapping and privacy | `kait-openai/src/test` | 218 |
| G | Ktor routes: JSON and SSE, principal namespacing, error table, DTO defaults, run observation, turns, structured output | `kait-ktor/src/test` | 216 |
| H | MCP import and export: gate, schema survival, pagination, removal, error results, pinned descriptions | `kait-mcp/src/test` | 82 |
| I | Test kit: `FakeModel` scripting, requests, refusals; execution-store and checkpointer contracts | `kait-test/src/test` | 78 |
| J | Examples, doc snippets and preflight consumers | `examples/*/src/test`, `preflight/*/src/test` | 139 |
| K | OpenTelemetry spans: shape, privacy, pauses, cancellation, races, failing tracers and exporters | `kait-otel/src/test` | 23 |
| L | Retrieval: scope on every path, cursors, failure against nothing found, splitting, replacing and deleting, sources and citations; the contract for an index | `kait-rag/src/test`, `kait-rag/src/testFixtures` | 51 |
| M | SQL tools: a connection that cannot write, limits on rows, characters and time, paging, tool descriptions, the tools' contract | `kait-tools-sql/src/test` | 38 |
| N | Strategies: `readChildren` keeps all, the first n or at least n; failures, timeouts and cancelled branches; writes refused; stops between the stored rows; refused calls; two workers without a lease. Each case on the in-memory store, SQLite and PostgreSQL (`ReadChildrenCases`, 24 cases, 72 runs) | `kait-strategies/src/test` | 24 |
| O | File stores: the part's JSON form with and without `run`; the nine rules of a file store (`FileStoreContract`, 13 cases) on the in-memory store, SQLite, PostgreSQL and the object storage example; the in-memory limit; rows of 1 MiB; a connection lost before each statement of a save and at its commit; a file deleted while it is read; `migrateSchema` makes the tables; `deleteFinishedRuns` with a stop between a run's rows and its file rows; the released version on a database with the file tables (`TwoVersionTest`) | `kait-api/src/test`, `kait-test/src/main`, `kait-core/src/test`, `kait-store-jdbc/src/test`, `examples/doc-snippets/src/test` | 38 |

Sections B, C and D share `kait-core/src/test` (1523 tests)
and are split by file name rather than by module; `kait-store-jdbc`
adds 164 tests, of which the PostgreSQL ones only run when
`KAIT_TEST_POSTGRES_URL` is set. The run lease contract,
`gradle/run-leases-contract` (16 tests), and the run record contract,
`gradle/run-records-contract` (43 tests: 12 on the store and 31 on
the agent's own events), run in both modules, and the
correctness report tool, `gradle/correctness-report`, has 26 tests of
its own, 8 of them on the documentation checks. The whole tree outside `proofs/` holds 3066 `@Test`
annotations. After each test of the modules that open a store,
`gradle/run-records-replay` reads back the record of every run the
test recorded and fails the test when one does not replay
(`RunRecordsReplayTest`). [Acceptance scenarios](acceptance-scenarios.md) have their own ledger;
this page is about behaviour coverage, not scenario closure.

## What is checked where

- A: `providerFailure` keeps the status, message, cause and the
  provider's wait, zero included, and refuses a negative one
  (`ProviderRetryHintTest`);
  every `readTool` and `writeTool` form carries its own `timeout`, and
  one outside 1 millisecond to 24 hours fails with KAIT-E216
  (`ToolTimeoutDeclarationTest`); `@Description` text reaches a
  property's schema, nullable and value-class ones too, and two types
  that differ only in it do not share a schema (`DescriptionTest`);
  the 17 exception classes `ErrorCodesTest` lists carry a stable
  code in their band, and their messages start with that code once;
  the other 8 `KaitException` subclasses
  (`ConversationVersionConflictException`, `ExecutionConflictException`,
  `DurableStepFailedException`, `RunEventGapException`,
  `RunStartConflictException`, `RunCancelledException`,
  `RunCapacityException`, `StoreConnectionException`) are not in that
  list; unknown content parts round-trip
  and malformed envelopes fail loudly; the canonical argument hash is
  key-order independent; an approval permits only its exact binding
  (run, step, tool, hash, principal, tenant, domain version) before
  expiry; `withBudget` and `TokenPricing` reject invalid limits;
  `Usage`, `TokenPricing` and `ToolSpec` compare by value; `Usage`
  sums and `totalTokens` saturate at `Int.MAX_VALUE`
  (`UsageSaturationTest`); a tool
  result's outcome follows `isError` unless set explicitly; the stable
  inline structured `invoke` compiles to no experimental declaration;
  stored history, tool calls and event envelopes keep their exact JSON,
  and messages, events (envelope aside), decisions, retry policies and
  execution-store records keep their equality and `toString`; each
  `with` function changes only its field, and an event's returns it
  unstamped; a second tool with a registered name fails with KAIT-E216
  on every registration path; an external write with no idempotency
  key choice fails with KAIT-E211 and one retried under
  `repeat = WriteRepeat.NewWrite` with KAIT-E209, and a write declared
  with `WriteRepeat.NewWrite` derives no key at admission.
- B: `createAgent(model) { }` builds what setting `model` in the block
  does, with and without a typed context (`CreateAgentWithModelTest`);
  the loop bounds steps, provider attempts, retries and timeouts,
  and only the bound that created a timeout reports it as KAIT-E103:
  a caller's `withTimeout` passes through unchanged
  (`DeadlineOwnershipTest`), and one inside a hook, a middleware or a
  `ChatModel` fails the run with an ordinary exception that has the
  timeout as its cause (`CallbackTimeoutTest`, `WhoCancelledTest`); its message names the model call or the
  tool it cut off, the first started of several, and no argument
  (`RunTimeoutInFlightTest`); each retry waits within the upper half of
  a window doubling to its cap, for any seed and without overflow
  (`RetryDelayTest`); a provider's `Retry-After` on a 429 or 5xx is
  waited exactly, 0 included, and never makes a 400, 401, quota 429 or
  vetoed failure retryable, while the provider's own `x-should-retry`
  answer overrides the status rule both ways within `maxRetries`
  (`ProviderRetryAfterTest`, `OpenAiRetryAfterTest`); 408 and 409 are
  retried, and a wait over `maxRetryAfter` or past the end of the run
  is not started: the call ends at once with the provider's error and
  the earlier attempts suppressed on it (`RetryEndTest`); a listener,
  write recorder or stream collector that never returns holds a
  cancelled call for at most 10 seconds (`StuckCollectorTest`);
  protocol, certificate and interrupted-I/O failures, nested or not,
  and a 503 after a streamed token make one attempt with no wait
  (`RetryVetoTest`);
  invalid retry settings fail with KAIT-E214 and invalid builder
  settings with KAIT-E216; stamping never mutates a shared event;
  hooks and `reask` cannot resurrect rejected text into history;
  structured repair never re-executes tools; a structured reply skips
  leading brace groups that do not decode, nested, fenced or with
  braces in strings, while a JSON object after the decoded one stays
  several objects (`StructuredOutputCheckTest`); cancelling a stream
  cancels the model call and running tools, delivers no `ToolFinished`
  for a read or write still running, and ends the run `Cancelled`
  (`StreamCollectorCancellationTest`); a write starts only after the
  collector's emit of its `ToolStarted` returned, in 200 cancelled
  streams with fast and slow collectors, never when the collector is
  cancelled first, and each parallel write after its own
  (`StreamWriteHandshakeTest`); a run cancelled, or past its timeout,
  while a handler, an `allow` check, an `onlyWhen` rule, a hook, a
  middleware or a model call blocks its thread starts no other handler,
  rule, read step, retry, hook or model request, saves no answer but
  counts its tokens, and keeps the outcome of a write that returned, which
  a resume counts once against a tool call limit, from `invoke`,
  `stream`, `start`, `resume`, a child agent, a
  call after approval and a run scope's ports, under no bound, a
  `toolCallTimeout` or the tool's own `timeout` (`BlockingCancelTest` and
  its two subclasses); a custom stream that ends without a
  finish reason completes as `Stop` (`StreamCorrectnessTest`). A run scope's streamed
  model port call goes through the same wrap chain, budget checks,
  deadline, `modelCallTimeout` and attempt cap, is not retried after
  its first token, keeps the text sent before a failure, makes a new
  model call at the next step on each collection, and is cancelled
  with its collector; a port that only completes streams its whole
  reply as one chunk. A run scope runs beforeAgent once before its
  block and afterAgent once after it with Completed, Failed, Cancelled
  or a timeout, as the loop does; each port model call runs between
  beforeModel and afterModel, whose reask asks again in the same call
  and step up to `maxReasks`; a child scope runs its own beforeAgent
  and afterAgent under its run id and shares usage, steps and the
  deadline. A run scope's event collector gets tool events for port
  tool calls and tokens for streamed port calls, child scopes
  included, one at a time under the root run id in one gapless
  sequence, and no terminal event; nested runs send it nothing.
- C: denials never execute; malformed tool arguments never execute;
  a call to an unknown tool names the tools of that request, in its
  order and capped, never one hidden from the model, in the loop, a
  run scope's port, an unmanaged port and a resumed turn
  (`UnknownToolTextTest`);
  arguments over the size or depth limit never execute, whichever
  model sent them, and are refused by a run scope's port, a managed
  tool and an approval too (`ToolCallArgumentLimitsTest`);
  under `toolCallTimeout` a read that runs over retries and answers
  inside one call, a late return or throw, even from a blocking
  handler, is dropped, a write without `Transient` runs once and ends
  KAIT-E123 with a KAIT-E113 cause and its step started, a write with
  it repeats with the same key, and the run timeout at the same
  instant, a cancelled caller, a lease ending at the same instant and
  a handler's own timeout all keep their own outcome, and a write that
  returned as its caller left is completed within the bound and unknown
  past it
  (`ToolCallTimeoutTest`; on SQLite and PostgreSQL
  `JdbcToolCallTimeoutTest`); a tool's own `timeout` replaces it for
  that tool, longer or shorter, with the same outcomes
  (`ToolOwnTimeoutTest`); a tool's `Transient` policy does not
  retry a protocol, certificate or interrupted-I/O failure
  (`RetryVetoTest`);
  a tool admission runs its handler once and a second execute fails
  with KAIT-E134, and a retry is admitted again and restricted again,
  so an allow check or a restriction that denies stops the retries,
  and a write whose earlier attempt may have landed then ends unknown
  (`SingleUseAdmissionTest`,
  `ToolAdmissionTest`); a retry refused because the approver rule
  stopped accepting the decider names them in the exception's cause,
  never in what the model reads (`ToolFailureTextTest`);
  writes run serially unless declared parallel; a started write whose
  outcome is unknown is reported as unknown, never as rolled back;
  `wrapToolCall` middleware may change a call's text but not the
  outcome of a write that ran, nor turn an unknown outcome into
  another, in events, durable steps and approval calls, and its
  result answers the call it wrapped (`WrapToolCallOutcomeTest`);
  a typed answer the content filter cut ends the run with KAIT-E117
  after one model call (`StructuredRepairTest`);
  `wrapModelCall` middleware cannot hide a truncation or a refusal,
  so a truncated tool call never runs (`WrapModelCallGuaranteeTest`);
  a tool call from a `Length` reply never runs, streamed, under
  `throwOnToolError`, or through a run scope's tool port, and a step
  limit counts only the calls that ran (`TruncatedToolCallTest`);
  builder settings are validated at build time, and a blank or repeated
  restriction name fails with KAIT-E216; a restriction that throws
  denies the call with a fixed reason the model sees and hands the
  exception to listeners as the cause. Every
  tool port keys a write by the caller's run id, step and index, and
  reports a write that crashed, timed out or was cancelled as unknown;
  a run scope's tool port refuses a tool the run did not offer, returns
  error results whatever `throwOnToolError` says, rejects an operation
  id reused for another call (KAIT-E215), with an execution store
  refuses a `WriteRepeat.NewWrite` write outside `durableStep` before it
  runs, in one process and from two JVMs (KAIT-E218), keys a call
  inside `durableStep` by the step's id and version, and is capped by
  `budgetMiddleware`. A keyed write retries with its key and ends
  unknown; every `writeTool` handler takes `(input, context, key)`,
  and a declared key reaches it unchanged on each transient retry; a write that throws an `Error` is unknown; argument decode
  errors are never retried; a call over the tool-call limit is
  rejected. A `CancellationException` a tool throws while its run is
  still active is a failed read or an unknown write, in the loop and
  in a run scope, and is not retried; cancelling the run still
  cancels it. Child scopes label calls with their own run id and key
  them by the root scope's operation ids.
- D: a stale conversation save fails with KAIT-E124 and the turn is
  not re-run, with both built-in checkpointers used directly, behind a
  `Checkpointer by` wrapper and behind a hand-written wrapper that
  forwards `versioning`, while a checkpointer that declares
  `LastWriterWins` keeps one whole turn and loses the other
  (`CheckpointerContractTest`); `InMemoryCheckpointer` never reuses a
  version after eviction or `clear`, so a stale save after its
  conversation was evicted and saved again fails instead of
  overwriting, and a run whose conversation is evicted mid-run fails
  with KAIT-E124 saying so (`InMemoryCheckpointerEvictionTest`);
  `InMemoryConversationStore` shares that version rule, so a stale
  writer conflicts after its conversation was evicted and created
  again, through the store and through both checkpointers
  (`ConversationStoreContract`, `CheckpointerContractTest`);
  `JdbcConversationStore` with `maxMessages` keeps the messages the
  in-memory store would and by default every one
  (`JdbcConversationStoreContract`), and a stored row this version
  cannot read fails with KAIT-E217, naming the row and not its content
  (`SqliteUnreadableRowTest`);
  `JdbcConversationStore` keeps each conversation id's last version in
  its high-water table, so a stale writer conflicts after the row was
  deleted with SQL and created again, two creators after a delete get
  one version, a cut before any statement or the commit leaves both
  tables as they were, `migrateSchema()` moves version 1 tables or
  leaves them whole, and tables it cannot trust are refused with
  KAIT-E217 or KAIT-E227, on SQLite and on PostgreSQL
  (`SqliteConversationVersionsTest`, `PostgresConversationVersionsTest`);
  two coroutines that call `ConversationStoreCheckpointer` directly
  after loading one version cannot both save
  (`ConversationStoreCheckpointerTest`); a durable step is bound to its
  `boundTo`, so a resumed call with other input, or a record without a
  binding, fails with KAIT-E133 before the block runs or a recorded
  result is returned, while the same input in another key order
  resumes (`DurableStepBindingTest`); a started durable step reads as
  unknown and is never started again, and a block's failure leaves it
  started unless the failure says nothing took effect
  (`DurableStepFailureTest`); under a retry policy the block runs again
  inside its one recorded start, never after a definite failure, an
  unknown write or a cancellation (`DurableStepRetryTest`), and never
  after its lease is lost (`DurableStepLeaseTest`);
  a `readStep` records only its end, runs its block again until one is
  stored and never after, tells its stored failures and an end the store
  did not take apart (`ReadStepTest`), after a crash at every store call
  too (`ReadStepCrashTest`), checks its lease before the block and at the
  save (`ReadStepLeaseTest`), refuses a managed write in the block by every
  path before its allow check (`ReadStepWriteTest`), and does the same
  over the JDBC store (`SqliteReadStepTest`, `PostgresReadStepTest`); the
  record of a read step, a durable step or a tool call is refused with
  KAIT-E133 by the readers of the other kinds, and records written by
  0.2.0-alpha.2 are read as before (`StepKindTest`);
  `reconcileCompleted` and `reconcileFailed` record a started step's
  outcome as the runtime does and refuse any other step
  (`ReconcileStepsTest`); `finishRun` ends a run, refuses one with a
  started step, and leaves a finished one as it is (`FinishRunTest`);
  `deleteFinishedRuns` leaves no row of a finished run in any table and
  touches no other run (`SqliteFinishedRunsTest`,
  `PostgresFinishedRunsTest`), and keeps a finished child of a run that
  can still be resumed (`JdbcChildAgentTest`); an unknown write outcome thrown in a step leaves
  it started, as does a write through the scope's tool port that
  returns `Unknown` when the block then returns: KAIT-E123 with the
  write's key, never Completed (`DurableStepUnknownWriteTest`), and so
  does one in a nested `invoke`, `stream`, structured call, run scope
  or durable step or a child coroutine of the block, also when the
  block catches the nested run's KAIT-E123, while a write in a
  coroutine that does not inherit the block's context is not seen
  (`DurableStepNestedWriteTest`), including a retried write whose
  last attempt threw `ToolException` after one that may have landed,
  which ends Unknown, never Failed (`UnknownWriteOutcomeTest`), while
  a nested `ToolException` write lets the step complete, a nested
  `WriteRepeat.NewWrite` write is keyed by the nested run's id, which the
  step record does not keep, and a Completed or Failed step makes no
  nested model call on resume (`DurableStepNestedWriteTest`); a recorded result durableStep cannot read fails with
  KAIT-E132 without running the step, while a hand-recorded failure
  of any shape is rethrown; a step reconciled by hand in the
  documented shapes resumes; a store failure while recording a
  failure keeps the block's failure; execution-store changes are compare-and-set on the
  run version. `callAfterApproval` never reads or changes the run's
  state: an approval works over a state of any JSON shape, and an
  application save while the approval is pending or after it was
  decided keeps it (`ApprovalRunStateTest`, `JdbcApprovalResumeTest`);
  an approval call starts its step where the handler is called, after
  every middleware, so a middleware answer or a throw before the
  handler records nothing and leaves the approval usable, and an
  approval that expired while middleware ran is not used
  (`ApprovalExecutingAtHandlerTest`); expiry is checked at the store's
  time when an approval is read and used, whatever the agent builder's
  deprecated clock says (`ApprovalStoreClockTest`), and a store's
  `now()` is its clock's instant on every instance
  (`ExecutionStoreContract`); a decider the application's approver
  rule refuses gets `ApproverRefused` and leaves the approval pending
  on every store (`ExecutionStoreContract`), and an approval decided
  by such a decider is not used while a denial stays final
  (`ApproverRuleTest`); a recorded approval step's result goes only
  to a call with its approval's binding, another tenant, domain
  version or principal gets `ApprovalBindingMismatch` and no result,
  also for a step left started (`ApprovalReplayBindingTest`,
  `Alpha1AuditApprovalReplayTest`); a second resumer while the
  first process holds an approval step's lease gets `StepRunning` and
  the tool runs once, after the lease ended it gets an unknown outcome
  and the first process does not run the tool, and a step started
  without a lease is unknown at once (`ApprovalLeaseTest`, and over
  two JDBC store instances `JdbcApprovalResumeTest`); a handler still
  running at its lease end, of an approval call, of a turn's approved
  write and of a turn's plain write under the default lease, is
  cancelled at that instant of the store's time, started once, never
  lands, leaves its step started and is reported unknown, to the
  owner and to a second resumer after the lease, while a handler that
  finishes inside its lease is recorded as before (`LeaseDeadlineTest`);
  a handler that catches its cancellation at the lease end and throws,
  or blocks its thread past the lease end and returns, ends unknown,
  starts once, leaves its step started and is reported unknown to a
  second resumer (`LeaseEndOutcomeTest`);
  and a `toolTimeoutMiddleware` shorter than the lease ends the call
  first with its own unknown outcome (`ToolTimeoutUnderLeaseTest`); a lease in a
  started step's intent reads back on another instance and is timed
  by the store's time (`ExecutionStoreContract`),
  and a step result the application recorded by hand is read
  whatever its shape, `completeStep` as a success and `failStep` as a
  failure;
  stores load a run's approvals in request order and `saveRun` never
  changes them (`ExecutionStoreContract`); a started step's
  `startedAt` is null or the store clock's instant at the start
  (`ExecutionStoreContract`); a JDBC store whose connection is lost at
  any statement of the transaction that records a step's outcome, or
  after its commit, records it once on a new connection without running
  the work again, and after three tries the caller gets KAIT-E143 and
  the step stays started (`SqliteConnectionLossTest`,
  `PostgresConnectionLossTest`, which also ends the server session);
  both built-in stores fill `startedAt`, the
  JDBC store to the millisecond and also from a row the database
  stamped (`InMemoryExecutionStoreContractTest`,
  `JdbcExecutionStoreContract`); a JDBC store without a clock reads
  its time from the database and one with a clock from the clock
  (`JdbcExecutionStoreContract`); a scope creates a missing
  run with the state `{}` and its durable steps never change the
  state (`DurableStepTest`). A turn of the experimental `start` pauses
  before a write that needs a person, with every pending approval of
  the step listed in call order, the step's reads run and none of its
  writes; `resume` starts each approved write once, in call order,
  gives a rejection's message to the model as the call's result, never uses an
  approval that expired or one decided by someone the approver rule
  refuses, asks a fresh approval for changed arguments under the same
  call id, lets one of two resumers start the write and gives the other
  `StepRunning`, and after a process stopped with the write's start
  recorded answers `StepRunning` while the lease is live and
  `StepOutcomeUnknown` after it, never running the write again; a fresh
  agent instance resumes it over the same in-memory store
  (`TurnApprovalTest`) and over a fresh JDBC store on the same database
  (`SqliteTurnResumeTest`, `PostgresTurnResumeTest`); `pendingApprovals`
  lists a paused turn's undecided, unexpired approvals with their
  arguments and writes nothing, `decide` records an approval without
  running anything, records a rejection's denial with its message so a
  fresh agent instance's `resume` gives it to the model, refuses a
  decider the rule refuses with nothing recorded, and both answer
  another owner's run and a missing one with `RunNotFound` and a
  finished one with `RunFinished` (`TurnDecisionTest`); an approver
  the rule accepts lists a pending approval with its arguments and
  decides it without being the owner, the owner's resume then runs the
  write once, a refused principal, a missing run and an unknown
  approval id are the same `RunNotFound` with nothing recorded, the
  same decision twice counts once and a contrary one is
  `ApprovalDecided` (`TurnApproverTest`); a second resumer whose run
  the first finished and the in-memory store evicted meanwhile gets
  `RunNotFound` and the write runs once, and a run id used again after
  eviction never gets a version the evicted run had
  (`EvictedRunResumeTest`, and through `removeFinishedRun`
  `ExecutionStoreContract`); `streamTurn`
  ends with the same turn, `invoke` and `stream` refuse such a step
  with KAIT-E135 before any of its tools runs, and `Tool.admit`,
  `ManagedTool.call` and `asUnmanagedPort` never run such a tool:
  only a runtime admits it, through a protected `Agent` member
  (`TurnApprovalTest`). Every approval of a step is settled before its
  first write, and a binding that changed refuses the step or the call
  (`TurnStepBindingsTest`); decisions are checked together, never write
  the run's state and leave a concurrent write's record intact
  (`TurnDecisionsTest`); a moved conversation or another checkpointer
  kind refuses the resume before any write (`TurnConversationTest`), and
  so does another tool setup (`TurnChangedAgentTest`); only the owner
  resumes, and another owner gets what an unknown run gets
  (`TurnOwnerTest`); an approver's changed arguments of a tool
  declared editable run in place of the model's, once, with the
  idempotency key and step intent of the changed call and a note to the
  model, the tool's `allow` check and the agent's restrictions decide
  the changed call, a tool not declared editable, another tool's input
  and arguments that do not decode are KAIT-E140 with nothing recorded,
  an edit after expiry is `ApprovalExpired`, arguments that move the
  call to another domain version are refused where the call runs, an
  edit recorded while a resume settles the step runs on its next pass,
  a later step reusing the call id asks a fresh approval, a started
  step whose intent names other arguments than the approval permits is
  never read back, and a resume after the changed call started runs
  neither call (`TurnApprovalEditTest`); `finishExpiredTurns` finishes
  a waiting turn whose approvals all expired past the grace, decided
  or not, once, after which resume, decide and decisions get
  `RunFinished`, and leaves a turn inside the grace, one with a live
  approval (which is then decided and used once), a running turn, one
  with a started call, a run that is not a turn and a turn a resume
  moved after the sweep read it (`ExpiredTurnSweepTest`), and finishes a
  turn that waits for a child agent's approval with the runs below it
  (`ChildAgentApprovalTest`), two
  processes sweeping at once finish each turn once
  (`SqliteTurnResumeTest`, `PostgresTurnResumeTest`), and the
  interface's default `listApprovals` lists what the in-memory store
  lists (`DefaultApprovalListingTest`), which every store lists by
  expiry, paged and filtered, an expired one read as expired, and
  every store that issues references gives each approval its own,
  revealing nothing and resolved on every instance
  (`ExecutionStoreContract`); every view of a pending approval carries
  the store's reference, the agent resolves it, and another store's or
  an evicted run's resolves to nothing (`TurnApprovalReferenceTest`); a pause reaches no `afterAgent`
  (`TurnHooksTest`); limits, usage and provider attempts count the
  whole turn (`TurnLimitsTest`), a write in flight at a stop included,
  while a rule that reads each call alone is told of no write in flight
  (`WriteInFlightLimitsTest`); damaged or older state, an unknown
  approval and a missing store are coded refusals (`TurnErrorsTest`);
  a turn that ends drops its history from the run's state
  (`TurnDataTest`); and only the runtime creates turn types, with
  `streamResume` and an expired approval reading `Rejected` on the
  stream and in history alike (`TurnNamesTest`). The JDBC stores pass their contracts on PostgreSQL under
  read committed, repeatable read and serializable, where a database
  abort for contention becomes the same version conflict, and on
  SQLite with a held lock; the JDBC store refuses to decide an
  approval of a finished run; `createSchema()` refuses tables of
  another shape or schema version with KAIT-E217; two JVMs racing one
  durable step get one effect per run, and a step killed mid-block
  stays Started and is not run again (`TwoProcessTest`, which also
  records that a plain run-scope call of a write with a key function
  runs again after a kill); a reconciler that fails a step while its
  owner, on another data source, is still in the block keeps its
  Failed record, the owner's effect happens and its record is refused
  with KAIT-E126 `StaleVersion`, and a retry under a new step version
  with the same key gets the first booking back from a system that
  deduplicates (`SqliteLiveOwnerReconcileTest`,
  `PostgresLiveOwnerReconcileTest`). Under a run lease one worker holds
  a run at a time and the next lease is numbered one higher; renewals
  change no version; a paused worker that lost its lease records
  nothing, not even an identical outcome, and its late release keeps
  the successor's lease; a refused renewal or a silent watchdog
  cancels the work; changes from outside the lease are refused while
  approval decisions are not; a run created outside any lease cannot
  be leased (`InMemoryRunLeasesTest`, `SqliteRunLeasesTest`,
  `PostgresRunLeasesTest`); a change that waited past the lease end on
  the database's time rolls back, `migrateSchema()` moves version 4
  tables to 5 keeping every run, and an enrolled run never enters a
  step started before (the JDBC classes); two JVMs leasing one run run
  its step once, and a process killed after acquiring, after the
  start, after the effect or after the outcome is followed by one that
  runs an absent step once and never a started one (`TwoProcessTest`);
  a later lease never enters a step an earlier one left started, a
  lost lease leaves the step started and calls no tool, and a scope
  kept past its lease does not borrow the next (`DurableStepLeaseTest`);
  a fatal error or a throw after an unknown write leaves the step
  started (`DurableStepSettlementTest`). Tenant context alone does not namespace history —
  namespaced conversation ids do (see
  [Production controls](production.md)).
  A child agent's delegation is stopped after each store write in turn:
  the child's write runs at most once, neither model is asked again for
  a recorded answer, usage is charged once (`ChildAgentTest`, and over
  SQLite and PostgreSQL `JdbcChildAgentTest`); a parent whose lease
  ended cannot settle its child; the child's approval is shown and
  decided once through the root, also from a grandchild
  (`ChildAgentApprovalTest`); the parent's attempt cap (64 for the tree by default), budget and the
  earlier of the two time limits hold over the child
  (`ChildAgentLimitsTest`); failures, cancellation, unknown writes and a
  deleted child leave no child settled twice (`ChildAgentFailureTest`);
  a decision for a child that ended, is gone or is held by another
  worker is answered from the parent's own stored state, a parent that
  finished is still `RunFinished`, and no write runs twice
  (`EndedDelegationTest`, over SQLite and PostgreSQL
  `JdbcChildAgentTest`, on the turn routes `ChildAgentRoutesTest`);
  streamed events carry the child's run id and one `Turn` ends the
  stream (`ChildAgentStreamTest`, `ChildAgentRoutesTest`). A turn
  refused with 401 or 403 sends the same messages on resume, its attempts
  add up over resumes, and a stop around the history save or among the
  `afterAgent` hooks repeats neither; a write with an unknown outcome is
  reconciled before a failed model call is resumed (`TurnRecoveryTest`);
  a turn whose finish was not stored is finished by a resume, in memory
  and over SQLite, unless an `afterAgent` hook may have run
  (`FailedFinishTest`), and a run that 0.2.0-alpha.2 left stuck there
  is told by its record and ended with `finishRun`
  (`EarlierVersionStuckRunTest`);
  format 5 of the turn state is pinned and formats 2, 3 and 4 still read
  (`TurnFormatThreeTest`, `ConditionalApprovalTest`,
  `ShortenedHistoryTest`); an `onlyWhen`
  condition is asked once per call, its kept answer holds in the next
  process after it flipped, a condition that throws needs a person, and
  a call `allow` denies is not asked about (`ConditionalApprovalTest`);
  a rule over the turn counts an amount split over one reply, over
  several and over a restart, an approver's changed amount, a running
  write and one with an unknown outcome, and a crash at any point of the
  turn refunds no more than the limit without a person
  (`CumulativeApprovalTest`, `CumulativeLimitCrashTest`); turns written
  by 0.2.0-alpha.2 resume under it (`EarlierVersionTurnTest`); each limit
  goes on over a pause and a crash (`LimitScopesTest`), and a failed
  model attempt is charged with what it is known to have used
  (`FailedAttemptBudgetTest`).
- E: a `perTool` timeout for a name that is no tool logs one WARN
  naming it, and names that are all tools log nothing
  (`ToolTimeoutMiddlewareNamesTest`); guardrails trip before any model
  call on input and never leak the checked text, and in a run scope check the latest user message
  of each model port call; a listener sees a run scope start and end;
  a strategy written only on a run scope's raw ports (streamed draft,
  critique with one tool round, streamed revise) is stopped by the
  input guardrail, a third-party beforeModel policy, budget (KAIT-E111),
  deadline (KAIT-E103), attempt cap (KAIT-E102) and cancellation, and
  its listener boundaries and ordered events arrive; listener failures do not change the run unless
  mandatory; listener records carry their run id and each tool call's
  outcome, the write's own also outside a middleware that rewrites it,
  and a delegation that pauses is told once, when it ends
  (`ListenerPausedDelegationTest`); the output limit keeps a completed write successful and
  never asks for it again; summarization keeps tool pairs together; middleware model
  calls are metered like loop calls, and a tool's `KaitRun.callModel`
  call is metered but skips `wrapModelCall` (`CallModelBypassTest`).
  Parallel model port calls all complete once they passed the budget
  check, so both budgets overshoot by the calls in flight and by one
  call when calls are sequential, while the model and tool call
  limits, the attempt cap and the deadline are not overshot
  (`ParallelCallBoundsTest`). `withBudget` and `budgetMiddleware` trip
  on token and cost limits past `Int.MAX_VALUE` tokens, and a run's
  usage saturates there (`BudgetPastIntRangeTest`).
- F: `Retry-After` is read as ASCII delay seconds, with decimals too,
  after `retry-after-ms`, or as one of the three HTTP date forms with a matching weekday and real day, to the
  millisecond, kept on a 5xx and a 429 rate limit and dropped on a
  client error, a quota 429 or a repeated header, and a redacted
  certificate failure keeps its type and is not retried
  (`OpenAiRetryAfterTest`); a reply, stream event or error body over
  its limit ends the call (`ProviderReplyLimitsTest`), and so does a
  connection silent for its limit, before the answer or inside a
  stream, while a stream that keeps sending outlives it
  (`SilentConnectionTimeoutTest`); each call logs the provider's
  request id and names Kait in `User-Agent`
  (`ProviderCallIdentityTest`); request shapes for both API modes; mid-stream failure throws a
  typed provider error; error bodies are redacted and bounded; an
  in-body string error code is not a status, a deterministic one is
  not retried, and an in-body rate limit is a rate-limit error; an
  exhausted quota (`insufficient_quota`), in an HTTP 429, a 200 body or
  a stream, is a provider error that is never retried, in both APIs;
  cancelling while an error body is read stays a cancellation, never a
  provider error; each `extraBody` field replaces Kait's default for it
  whole, and never the model, stream, messages, tools or format the
  request fills (`OpenAiRequestOptionsTest`). A streamed tool call
  keeps the first non-empty id and name in both API modes, a repeated
  or emptied one changes neither, whole arguments repeated in Chat
  Completions deltas concatenate and are rejected, never executed,
  and a Responses call without `call_id` takes its item id; a Chat
  Completions delta without `index` continues the current call unless
  it carries another id, alone, in one chunk with others, or mixed
  with indexed deltas, and a Responses event found only by output
  index or by neither key joins the call it belongs to
  (`OpenAiStreamToolCallDeltaTest`).
- G: a write that ran past `toolCallTimeout` answers 409
  `unknown_outcome`, never retryable, and a read 504 `tool_timeout`
  (`ToolCallTimeoutHttpTest`); a denied call goes back to the model
  and the JSON route answers 200, and it answers 403 `tool_denied` when
  the agent throws on tool errors (`ErrorStatusMappingTest`);
  the same client conversation id is isolated per authenticated
  principal, and the anonymous namespace cannot collide with a
  principal; a missing or blank conversation id is stateless; the
  documented error table matches the route mapping, and a provider
  error with status 429 is not retryable; once a write tool's handler
  ran in the request no failure is retryable on the JSON or SSE route,
  while one after only a read stays retryable (`KtorErrorTableTest`,
  `RetryableAfterWriteTest`, `Alpha1AuditRetryableAfterWriteTest`); the stream route answers 200
  and reports a run failure before any model call as its `error`
  event (`SseTerminalErrorExactJsonTest`); a full
  registry answers 503 `run_capacity` with a `Retry-After` of 1 to 5
  seconds (`ErrorCorrelationTest`), a registry closed when the server
  stops lets a started write finish, and a custom route can address
  an anonymous run; a run started by a request inside `withBudget` is
  stopped by that budget (`RunObservationTest`), as is a registry run
  started inside one after the block returned (`RunRegistryTest`); the JSON response carries the id of the run that
  answered; the token, tool, custom and completed SSE events and the
  chat request JSON are pinned byte for byte, and the error body is
  pinned as `KaitErrorResponse` JSON but not as an SSE `error` event.
  Unknown chat request fields are ignored, and no 400 body for a
  malformed, mistyped or incomplete request carries serializer wording
  (`ChatBodyErrorJsonTest`). The turn routes pause, list, decide and
  resume a turn over JSON and SSE with the write run once; another
  principal's turn and a missing one get the same 404 body on every
  route; a `by` in the decision body is ignored and a decider the rule
  refuses gets 403 with nothing recorded; a rejection's message reaches
  the model on a later resume request; a second resume of a finished
  turn is 409 `run_finished`, says to read the conversation before
  sending again, and runs nothing; a request without a
  principal is 401 with `allowAnonymous` set; and the documented
  turn conflict table matches the mapping, none retryable after a write
  (`TurnRoutesTest`, `KtorErrorTableTest`). A rate limit or run timeout
  on start keeps the turn, is not retryable and says to resume, and the
  resume goes on; a rate limit on resume before a write stays
  retryable and the repeated resume goes on; a rate limit after an
  approved write ran is not retryable on the route and its stream
  form, says a write ran, and the later resume answers from the record
  with the write run once; a tool timeout that finished the turn is not
  retryable and says to start a new turn (`TurnRoutesRetryableTest`).
  A manager the rule accepts
  lists and approves by `approvalRef` and the requester's resume pays
  once; the requester is refused on both routes and the approval stays
  pending; an outsider gets the same 404 body as a missing turn or an
  unknown reference on both approver routes, without arguments; and
  with `tenantOf` the same principal id in two tenants never reaches
  the other's turn, and an `approvalRef` that leaked to another tenant
  is the missing-reference 404 there on both approver routes, for a
  principal the rule would accept, with the approval left pending;
  the `approvalRef` is the store's reference, which reveals no run id,
  step, tool, principal, tenant, approval id or arguments, another
  store's is 404, and a decision through one approval's reference for
  another is 400; an accepted approver's items carry `requestedBy` and
  `domainVersion`, and no answer to the owner or an outsider does
  (`TurnApproverRoutesTest`).
  The structured output route answers the registered type with its
  run id and reported usage and no text, whatever schema the client
  sends; repairs an invalid reply inside one run with one history
  save; never calls the model for a rejected request, a missing
  identity or a failing context resolver; answers a reply that stays
  invalid 502 `KAIT-E105` without the model text; keeps a timeout or a
  failing serializer after a write not retryable without running
  anything twice; sends nothing after a disconnect at any await; and
  runs a repeated request again, so only a business key keeps one
  effect (`StructuredOutputRouteTest`). Two routes racing on one
  JDBC conversation save once and answer the other 409 `KAIT-E124`
  with one model call each (`SqliteStructuredOutputRaceTest`; the
  PostgreSQL form only with `KAIT_TEST_POSTGRES_URL`).
- H: a server's `readOnlyHint` never makes a tool read-only;
  undeclared imported tools are write-gated and deny by default;
  nested schemas survive import and export; a tool removed on the
  server fails closed; an imported write the server answers with an
  error is `Failed`, and one whose call throws is `Unknown`; an
  exported tool answers a failure other than a denial or
  `ToolException` without its message (`McpImportExportEdgeTest`); a pinned
  import compares the UTF-8 bytes of each description with its pin,
  lists the server's tools once, refuses the whole import on one
  missing or changed tool without quoting the server, and leaves a
  pinned write denied by default (`PinnedMcpToolsTest`); an imported
  write with an approval pauses the turn with the arguments the model
  sent and reaches the server once, after the approval
  (`McpApprovalTest`); a result's image, audio and resource blocks are
  named to the model, one line for each kind, without their content
  (`McpDroppedContentTest`); a call ends at `callTimeout`, or at the
  SDK's minute without one, and a write that runs over ends Unknown
  (`McpPeerTest`); an exported tool carries `readOnlyHint`, and one
  that needs a person's approval is refused at setup with nothing
  exported (`McpImportExportEdgeTest`).
- I: `FakeModel` consumes its script in order, records requests, and
  fails loudly when exhausted, naming the model call by its position;
  scripted steps compare by value; tool-call arguments written as JSON
  text make the same step as the object, text that is not a JSON object
  fails while the script is built, and `remainingSteps` counts the
  steps left (`FakeScriptTest`).
- J: README and production examples compile and run verbatim, and the
  Kotlin blocks of the llms files equal compiled sources; a
  third-party strategy and a toy runtime build against `kait-api`
  alone in preflight. The approval service example pauses a
  requester's turn in one process, refuses the requester as decider,
  and has the approver approve and the requester resume it in another
  over the same SQLite file with one booking, books nothing on a rejection whose
  message reaches the model, and answers a resume before the decision
  with the same pending approval (`ApprovalServiceTest`); the approval
  page's check holds a new message back until the waiting turn is
  decided and finished, and without it that turn's resume fails with
  KAIT-E124 and its approval stays pending (`TurnApprovalTest` of the
  doc snippets); the tools guide's result check replaces an implausible
  read before the model reads it (`CheckedResultTest`); the same
  restart scenario over PostgreSQL (`PostgresApprovalServiceTest`)
  runs only with `KAIT_TEST_POSTGRES_URL`. The README's first test
  (`HelloAgentTest`, 1 test) runs on `FakeModel`; `DocsPagesTest`
  (6 tests) checks that docs/errors.md has the codes and meanings of
  the DESIGN.md error table, that the KDoc of
  `KaitConfigurationException` names its codes, that every relative link and anchor in
  the README, docs, examples/README.md and llms files resolves, that
  compiled code has every import of the llms files' import table, and
  the README's first-screen rules.
- K: a run is one root span with one child per model call and per tool
  call that ran, retries counted on the model call's span and the run's
  token totals on its own; no message, argument, result, id or
  exception text placed in a run reaches a span, and the model's name
  only as the application gave it; a paused run ends its span at the pause and its resume opens
  no root; two runs with one id each end their own span once while the
  end races the job's completion (500 rounds); a cancelled run leaves
  no span open; a tracer that throws or an exporter that fails changes
  neither the result nor the number of model calls and writes
  (`OpenTelemetryListenerTest`). The spans are recorded in memory by
  the OpenTelemetry SDK; no test sends them to a collector.

## Known gaps

Behaviour the suite records as `current behaviour - ...` instead of
asserting as intended. Each one needs a maintainer decision before it
becomes a fix; the test flips when the behaviour changes.

- Invalid MCP tool names: a remote name with spaces or punctuation
  imports and is offered to the model, which providers may reject.
  Only blank and duplicate names fail at import. Recorded in
  `McpImportEdgeTest`.
- Canonical hash number spelling: `1` and `1.0` (and `12.5` /
  `12.50`) hash differently, so an approval bound to one spelling
  does not permit the other. This is documented on
  `canonicalArgumentsHash` today; whether semantically equal numbers
  should hash alike is a decision, because changing it changes every
  stored hash. Recorded in `ApprovalAndBudgetContractTest`.
- Tenant isolation is the application's: context, principal and
  approval bindings carry the tenant, but nothing namespaces history,
  run ids or idempotency keys automatically. See the tenant note in
  [Production controls](production.md).
- JDBC conversation versions after a delete are kept only while the
  high-water table is changed by the store alone: rows of it deleted or
  lowered by hand, or a conversation table restored without it, are not
  tested, and versions loaded from version 1 tables before
  `migrateSchema()` can match again (see
  [stores](stores.md#moving-version-1-tables)).
- Run leases: cancellation is tested at the caller, in the block and
  by the watchdog, not at every suspension point of acquire, start,
  heartbeat, encoding, finish and release; a scope opened outside any
  lease and used inside a later lease still sees that lease; checks use the database's time and the worker's watchdog,
  which assumes clocks that run at the same rate.
- Child agents: the check of the runs above a child and the child's
  write are two steps, so one write can land after its parent lost the
  lease; the tests expire a lease before the check and inside the
  write, not between the two. Real process kills are not used: a stop
  is a cancellation right after a store write, or a store that fails.
- Disabled acceptance tests: child runs with a chosen ownership, the only one left.
  See [Acceptance scenarios](acceptance-scenarios.md).
- Strategies written by hand in a run scope keep no position of their
  own. A plan whose steps are turns cannot pass a finished step on its
  second entry, charges twice when each entry takes a new run id, and
  runs a stored turn under another step's name when the plan is asked
  from a model again; the intended behaviour, a step that holds a turn,
  is a disabled test (`HandWrittenPlanTest`). A first two of three
  written with coroutines picks other winners on a second entry, and a
  loser that writes is cancelled in its write and writes again
  (`HandWrittenFanOutTest`).
- Repeated writes: the suite records that a write runs again under a
  transient retry policy (`UnknownWriteOutcomeTest`), on a second
  stream request (`RunObservationTest`), in two concurrent turns
  (`ConcurrentConversationTurns`) and for a plain call of a keyed
  write in a store-backed run scope after a restart (`TwoProcessTest`);
  that a `durableStep` rerun under a new version runs its write again
  under a new key, and that a key function's key reused for other
  arguments repeats after a restart, which Kait does not refuse
  (`ResumedOperationIdTest`). See
  [When a write can run twice](production.md#when-a-write-can-run-twice).
- No test in any gate talks to a real provider, a real MCP server or a
  real executor of another framework: they use `FakeModel`, Ktor's test host and mock
  engine, scripted transports and a scripted executor.
- PostgreSQL store contracts are assumption-skipped without
  `KAIT_TEST_POSTGRES_URL`, in `preflight` and in the Docker gates of
  RELEASING.md step 3, so a green local run says nothing about them;
  `preflight` ends with a line giving how many were skipped and that
  `requirePostgresSuite` is required before a release. The Central
  upload runs them first (`requirePostgresSuite`, step 7) and stops
  when any was skipped. The PostgreSQL test of
  `examples/approval-ktor-postgres` is excluded by its build, not
  skipped, without that variable, and `PostgresStructuredOutputRaceTest`
  in `kait-ktor` is assumption-skipped; `requirePostgresSuite` reads
  neither: only `kait-store-jdbc`'s PostgreSQL suite gates a release.
