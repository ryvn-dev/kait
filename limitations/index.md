# Limitations

> Kait 0.4.0-alpha.1. All pages: https://ryvn-dev.github.io/kait/llms.txt

The limits that most often change a design; details below.

- `invoke` and `stream` cannot pause for a person or go on after a
  restart. The experimental `start`, `resume` and `durableStep` can.
- Kait passes an idempotency key and drops no repeat itself: a write
  tool can run more than once.
- The result of `invoke`, or its exception, does not say whether a
  write ran. Ask a `WriteCallRecorder` before you repeat it.
- An `Unknown` write or a step left started stays so until your
  application asks the other system and records the answer.
- A `readStep` runs again after every crash before its end is stored,
  and the model may be billed each time. Kait refuses write tools in it,
  but does not see an effect of your own code.
- Only `limitTotal` and `budgetMiddleware` with a `key` count over
  several turns or a day; the second can be exceeded.
- Kait runs no background job: call `finishExpiredTurns` to end expired
  turns, `recoverTurns` to resume those whose process stopped.
- A turn started with `owner = null` can be resumed by anyone who can
  call `resume` with its run id.
- Paused turns, their arguments and step results are plain JSON in
  the JDBC stores without a codec.
- `RunRegistry` and `kaitRuns` know only the runs of their own process.
- Kait has no embeddings and no vector store. Agents work together
  only as child agents: one at a time, or several with the
  experimental `readChildren`, which only reads.

What Kait does not do in this release. Each item comes from a disabled
acceptance test (see [Acceptance scenarios](https://ryvn-dev.github.io/kait/acceptance-scenarios/index.md)
and the "Known gaps" part of `./gradlew reliabilityTable`), from the
known limitations in `CHANGELOG.md`, or from [Conversation and execution stores](https://ryvn-dev.github.io/kait/stores/index.md).

## Scope

- Retrieval is the experimental `kait-rag`: read tools
  with a scope for each caller, over an index of your own or a small
  in-memory one that finds the passages with any word of the query
  ([guide](https://ryvn-dev.github.io/kait/guide/retrieval/index.md)). The
  exact search takes literal text, not regular expressions. An index
  that ranks approximately can miss a passage without an error: a
  ranked search over a page marked `mayBeIncomplete` then says so when it
  finds nothing, but a read by id or by place has no such mark and says
  that nothing is there, and Kait cannot tell when an index of your own
  should have set it. Kait
  has no embeddings and no vector store of its own, and the tokens of an
  embedding model your index calls are not counted in usage or
  `withBudget`. The modules around it are experimental:
  [`kait-rag-langchain4j`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-rag-langchain4j/README.md) searches a
  LangChain4j embedding store that you bring,
  [`kait-rag-pdf`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-rag-pdf/README.md) reads the text of a PDF
  page by page, without text recognition for scans, and
  [`kait-tools-sheets`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-tools-sheets/README.md) reads workbooks
  and CSV files.
- There is no multi-agent coordination beyond a model calling one
  [child agent](https://ryvn-dev.github.io/kait/guide/delegation/index.md) at a time and the experimental
  `readChildren` of `kait-strategies`, whose branches only
  read ([Ask several, keep n](https://ryvn-dev.github.io/kait/guide/ask-several/index.md)). A plan of several
  turns is a loop you write in a run scope, with the experimental
  `turnStep` for each turn ([Run a plan](https://ryvn-dev.github.io/kait/guide/run-a-plan/index.md)): there is
  no planner and no plan type, its steps run one after another, and its
  turns' events reach no stream. A plan written with `start` and
  `resume` instead does not keep its position (`HandWrittenPlanTest`).
- In `invoke` and `stream`, tool approval is a synchronous decision
  inside the run: they cannot pause for a human, and refuse a step
  that calls a tool declared with `requireApproval` (KAIT-E135). The
  experimental `start` and `resume` pause such a turn, keep it in the
  execution store and resume it later ([approval in the
  loop](https://ryvn-dev.github.io/kait/approval-in-the-loop/index.md)); a run scope you write can with the
  experimental `callAfterApproval` (see "Runs and durability").
- The structured-output HTTP endpoint, `kaitStructuredOutput`, is new
  in 0.2.0-alpha.2 and experimental: it does not stream,
  pause for approval or drop a repeated request
  ([Ktor guide](https://ryvn-dev.github.io/kait/guide/ktor/index.md)). Anything else is a route of your own
  with `agent.invoke<T>()`
  ([example](https://ryvn-dev.github.io/kait/guide/ktor/index.md#writing-your-own-route)).
- The published artifacts ship two checkpointers: the stable
  `InMemoryCheckpointer`, and the experimental
  `ConversationStoreCheckpointer` with its `InMemoryConversationStore`
  in `kait-core`. The JDBC conversation store in `kait-store-jdbc` is
  experimental and on Maven Central from 0.2.0-alpha.2.
- `InMemoryCheckpointer` evicts the least recently used conversation
  past `maxConversations` (default 1000), with its history. A run that
  loaded a conversation that is then evicted or cleared fails its save
  with KAIT-E124 (the message says it is no longer stored) and its turn
  is lost; versions never repeat, so it cannot overwrite a turn saved
  since (`InMemoryCheckpointerEvictionTest`). Size `maxConversations`
  above the conversations active at once. `InMemoryConversationStore`
  evicts and numbers versions the same way, so a writer holding a
  version of an evicted conversation conflicts when it is created
  again (`InMemoryConversationStoreContractTest`,
  `CheckpointerContractTest`).
- `JdbcConversationStore` keeps each conversation id's last version in
  its high-water table, also after `deleteConversation` or SQL deleted
  the conversation's row, with no expiry, so conversation ids stay in the database;
  use opaque ids when they say something about a person. Tables of
  schema version 1 move with `migrateSchema()` only with every writer
  stopped, and versions loaded from them before the move can match
  again unless their callers load again
  ([stores](https://ryvn-dev.github.io/kait/stores/index.md#moving-version-1-tables)).
- `ConversationStoreCheckpointer` called directly, outside a run,
  treats the calling coroutine as the writer: two coroutines that
  loaded the same version cannot both save, and a save from a
  coroutine other than the one that loaded (`withContext`,
  `coroutineScope` and `withTimeout` start a new one) expects no
  stored conversation, so it conflicts instead of overwriting. Load
  and save across coroutines through its `store` with the version
  you hold.
- Every `Checkpointer` declares its `versioning`. Those two report
  the experimental `CompareAndSet`, so their saves are version-checked, also behind a
  wrapper that forwards `versioning` (`Checkpointer by inner` does).
  A checkpointer that declares `LastWriterWins` cannot compare-and-set:
  its saves are last-writer-wins and a concurrent turn is lost without
  `ConversationVersionConflictException`. Under `CompareAndSet` the
  agent loads and saves through the store it names, not the
  checkpointer's `load` and `save`, so a wrapper that only overrides
  those two does not see the agent's saves.

- `Usage` counts are `Int`: a sum of usages, a run's usage and
  `totalTokens` saturate at `Int.MAX_VALUE` (2,147,483,647) instead of
  wrapping, so a count of `Int.MAX_VALUE` means at least that many.
  `withBudget` and, in the built-in runtime, `budgetMiddleware` keep
  their own counts in `Long` and the cost in `Double`, so their limits
  still trip past it; the `usage` of a `BudgetExceededException`
  saturates, its `cost` does not. Under another runtime
  `budgetMiddleware` sees only the saturated `AgentState.usage`
  (`BudgetPastIntRangeTest`, `UsageSaturationTest`).
- Files with a message (experimental, [guide](https://ryvn-dev.github.io/kait/guide/files/index.md)): a
  message takes files, not addresses, so there is no part for a URL;
  fetch the file and pass its bytes. The files of a message do not go
  to a child agent, to `readChildren` or to the plans of
  `kait-strategies`, which take text. The Ktor helpers have no route
  that takes an upload: read it in your own route and pass
  `InputFile.of(...)`. `openAi(...)` holds the files of a request in
  memory as base64, those of earlier messages included. The files are
  read and saved before the run starts, so the agent's `timeout` does
  not cover that part (read in the code, no test). Text inside a
  picture, a PDF or a recording is not checked by
  `inputGuardrailMiddleware`. Whether a model reads a file well was not
  measured, and no test sends one to a real model.

## Runs and durability

- Durable runs are experimental and limited to a run scope you write:
  `durableStep` and `callAfterApproval` on `runScope(executionStore,
  runId, context)`, `recordedWrite` and `runScope` on a store without an
  agent, and the turns of the experimental `start` and `resume`.
  `invoke` and `stream` do not pause for approval or resume after a
  restart.
- A durable step is bound to the `boundTo` its caller passes; a
  record bound to other input, or to none, is refused with KAIT-E133.
  Step records that 0.1.0-alpha.1 wrote carry no binding and are
  refused, with no migration, and JDBC execution tables
  of schema version 1 or 2 are refused at `createSchema()` with
  KAIT-E217. Tables of version 3 to 6 are refused there too until
  `migrateSchema()` moves them
  ([Upgrading JDBC tables](https://ryvn-dev.github.io/kait/compatibility/index.md#upgrading-jdbc-tables)).
- A run scope has no conversation history and no checkpointer. Its
  `beforeAgent` and `afterAgent` hooks see no messages and a state
  they return is not used; the `Completed` result they see has empty
  text; `afterModel` edits other than the last assistant message are
  dropped from what a port call returns. A reask on a streamed port
  call is KAIT-E122 unless `streamOnlyAcceptedText` is set.
- A run scope's event collector gets tool events and the tokens of
  `model.stream` calls only: `model.complete` sends no tokens, there
  is no terminal event, and nested runs, `callAfterApproval` and
  `KaitRun.callModel` send nothing to it.
- A run only goes forward. No call takes a run back to an earlier
  step, branches it there or runs it again from there. To try again
  from an earlier point, start a new run, on a copy of the
  conversation's messages under a new conversation id.

### Unknown outcomes and owners

- `recordedWrite` stays `Unknown` when its `find` knows nothing, because
  the request can still be on its way; a later `find` or a person
  settles it. A run holds one such write. After a `ToolException` the
  next call writes under a new idempotency key.
- What a `find` of `recordedWrite` answered, that it knows nothing or
  that it failed, is in the outcome of that call and in its WARN line,
  and no store keeps it. `openWrites()` says `NoCheck` of such a write,
  and after a restart only the log still has the answer; the next call
  with a `find` asks again.
- `transactionStep` and `transactionStepIn` are functions of
  `JdbcExecutionStore` alone, and the application's rows and the store's
  tables have to be in one database. A call to another system in the
  block is not seen, and a rollback does not take it back. In the block
  of a `readStep` they are not refused, as other writes are (KAIT-E146).
  A connection to another database that has tables of the same names is
  recognized only by a store object whose `createSchema()` ran, and never
  for a SQLite database in memory.
- `verifyEffects` (experimental) reads no record of the service: it
  compares what callers are told and counts the calls that the test
  wrapped in `actBlocking` or `act`. A write that is not wrapped is not
  seen. It plays no call that never arrives or takes effect late, and no
  caller who has an answer and asks again. After a stop alone, another
  true answer than the first one is a finding until `sameAnswer` of the
  scenario accepts it, and what that accepts is not checked further.
- `stopping` of `verifyEffects` and `verifyWrites` (experimental) stops
  a service at its commits, one caller after the other, and breaks the
  connection at each. It plays no commit that the database refuses, no
  statement before a commit that fails, no database that stays away, no
  two callers at once, and no stop within a batch in auto-commit mode,
  and it does not end the JVM: static fields outlive the stop, and
  `finally` and `catch` blocks still run, without the database. An answer
  that truly says "I do not know" after a commit that failed is a finding
  until `sameAnswer` accepts it. It sees JDBC alone, through the data source
  that the test wrapped or `StoppingDriver`. What a commit did is read
  from the text of its statements: a `SELECT` that calls a function which
  writes is shown as one that only reads.
- `verifyEffects` and `verifyWrites` (experimental) compare what the
  commits did in two runs without a fault: verb, table and number of
  rows. A service that only adds rows does the same in both, also when it
  met the rows of the run before: then only the two answers in the pass
  show it. The rows that a history with a stop left behind are not
  checked. An honest service is refused when only the time decides how
  many rows a change touches, or when two commits at the same moment swap
  their order.
- `StoppingDriver` (experimental) opens no XA connections, and two
  searches at the same time in one JVM are refused with it.
- When a process of `verifyEffects` stops on another thread than the one
  of the call, the search interrupts the call after a second. A client
  that no interrupt reaches, such as one that reads from a plain socket,
  waits until its own time limit; the report says how long.
- `verifyEffects` looks behind the proxies of ArC, Weld and Spring to see
  whether a process got a new object. Of another proxy it cannot tell, and
  the first line of a pass says so.
- From Java, `RecordedWrites` and `TransactionSteps` block their thread
  and offer no `CompletableFuture`. The answers of `RecordedWrites` are
  strings, and it offers no retry of a step. Of the suspending functions
  of the JDBC stores `createSchema()`, `migrateSchema()`,
  `deleteFinishedRuns` and `deleteConversation` have a blocking form,
  such as `createSchemaBlocking()`. The others have none. `StoredRuns`
  lists and settles unknown writes and reads runs, and it records an
  answer as a string: settling a durable step of Kotlin code that returns
  another type takes a few lines of Kotlin. An error of the database is
  not declared by its calls, so Java catches it as `Exception`.
- A `TransactionSteps.step` or `transactionStepIn` under the run id of a
  scope that is open around it is `NotDone`. Called on a thread your own
  code started inside the scope, or on another store object over the
  same database, it is `Unknown` with `StillRunning` until the scope
  ends. Nothing ran in either case.
- Inside a durable step or approval call, a tool that ran but whose
  outcome was not recorded before a crash is an unknown outcome on
  resume; Kait throws KAIT-E126 instead of guessing, and the
  application asks the other system with the idempotency key.
  Of anything else in a run scope only the end of a `readStep` is
  recorded: after a restart a plain
  `tools.call(...)` of a write with a key function runs again with
  that key, model calls run and are billed again, and the budget
  starts from zero (`TwoProcessTest`, [Durable steps](https://ryvn-dev.github.io/kait/durable-steps/index.md)).
- Outside a run lease (experimental `RunLeases`,
  see [Run leases](https://ryvn-dev.github.io/kait/durable-steps/index.md#run-leases)) a durable step has
  no owner, lease or heartbeat (an approval step has a lease; see the
  next item). A Started step may belong
  to a process that is still running its block, and
  `listResumableRuns` and `outcomeUnknown` cannot tell it from one
  whose process crashed. A reconciler that records a result for it
  wins the record; the owner's effect can still happen afterwards,
  and the owner's own record fails with KAIT-E126, so the store can
  say Failed for an effect that happened. Reconcile only runs whose
  owner you know is gone, or steps whose `startedAt` is older than a
  bound longer than your longest step, and keep the idempotency key
  on any retry ([Reconciling a started step](https://ryvn-dev.github.io/kait/durable-steps/index.md#reconciling-a-started-step),
  `SqliteLiveOwnerReconcileTest`, `PostgresLiveOwnerReconcileTest`).
- Inside a run lease the store refuses every change of a writer that
  does not hold it. It also refuses one change of a later lease: to
  record a write as failed before that write's own lease ended.
  A coroutine of the same lease can reconcile a step whose block or
  handler still runs. Its record stands, and the step's own end is then
  refused with KAIT-E126, so the step can say `Failed` for an effect that
  happened. Reconcile a step of your own lease only after the call that
  started it has ended.
- A `durableStep` cannot be declared free of outside effects. One whose
  block only reads or asks a model stays started after a crash like any
  other, and a `ToolRetryPolicy.Transient` repeats it within one call
  only. Record it with `reconcileFailed` and raise its version
  ([a step without an outside effect](https://ryvn-dev.github.io/kait/durable-steps/index.md#a-step-without-an-outside-effect)).
  The exception is a step written as a `readStep`, which records only its
  end and runs again when it has none.
- The block of a `readStep` runs again after every crash before its end is
  stored: the model may be billed again at every crash, without a bound
  across process deaths. Without a run lease two processes may also both
  run it; the end stored first stays. Kait refuses managed writes in the
  block (KAIT-E146), but does not see an effect of your own code there, nor
  a tool called from a coroutine without the block's context, such as one
  of `GlobalScope` ([read steps](https://ryvn-dev.github.io/kait/durable-steps/index.md#read-steps)).
- A `StepRecord.Failed` means the step's block said nothing took effect
  (`ToolException`, or a refusal by Kait) or someone recorded a
  failure; Kait takes that word and cannot check it. Any other failure
  of a block leaves the step started, so an operator has to reconcile
  it ([When the block throws](https://ryvn-dev.github.io/kait/durable-steps/index.md#when-the-block-throws)).
- A read after approval (`callAfterApproval`) that fails, or whose
  `wrapToolCall` middleware throws after it ran, has its step recorded
  as failed: a read has no effect to look for. Every later call of that
  step reads the failure, the read does not run again under it, and what
  it had returned is not kept (`ApprovalCallTest`). A read that is still
  running when its run is cancelled or the run's time limit ends has no
  end recorded: its step stays started, and later calls of that step
  fail with KAIT-E126 until it is reconciled.
- When a read after approval returned and the store does not take its
  end, the call fails and is `Unknown` for everyone. The step stays
  started, and later calls of that step fail with KAIT-E126 until it is
  reconciled.
- A call after approval saves the run's status, when it changed, and
  then the start of its step. If the store refuses the status (KAIT-E126,
  such as `StaleVersion`), the call does not start: no step is recorded,
  its handler does not run and nobody is told of an end
  (`SettlementProductTest`).
- A call with a step of its own, a write of a turn or any call after
  approval, has its end stored in that step first and copied to the
  run's record after it. When the store takes the step and fails to take
  the event, the call keeps the end its step holds, `Completed` for a
  write that returned, and the turn or the call still fails with what
  the store threw. A `resume` or a later call reads the step and goes
  on; the run's record has no event of that end
  (`CancelledBeforeRecordTest`).
- An approval step started by `callAfterApproval`, and every write of
  a turn of `start` and `resume`, carries an owner and a lease end
  (`owner`, `leaseUntil`) in its intent. Four things follow. First,
  the lease is enforced by Kait's runtime through the store's time
  (`ExecutionStore.now()`). A store with run leases reads it for one
  thing: in a leased run it refuses `failStep` from a later lease until
  `leaseUntil`. For any other run a custom runtime or your own code that
  records a failure directly must wait for `leaseUntil` itself. Second, the owner
  runs the handler under a deadline at the lease end, read on the
  store's time when the call starts: a handler still running then,
  retries included, is cancelled, and the call's outcome is unknown
  whatever the handler then returns or throws, never retried
  automatically, never `Completed` and never `Failed`; the step stays
  started, which every later reader reports as `StepOutcomeUnknown`.
  The default lease is the agent's run timeout plus 30 seconds, or 10
  minutes and 30 seconds for an agent without a run timeout; pass
  `lease` to `callAfterApproval` or `requireApproval` for a tool that
  can run longer. A shorter `toolTimeoutMiddleware` still ends the
  call first, with its own outcome (`LeaseDeadlineTest`,
  `LeaseEndOutcomeTest`, `ToolTimeoutUnderLeaseTest`). Third, Kait cannot stop what happens
  outside the process: cancellation stops the handler at its next
  suspension point, and a tool whose remote side keeps acting after
  that (a request already sent, a job already queued) can still take
  effect after the outcome was reported unknown. For such a tool,
  unknown means "may still land": make cancellation stop the effect
  (cancel the remote request), or reconcile by the idempotency key
  before acting on the unknown outcome, where a first "not found"
  [is not yet an answer](https://ryvn-dev.github.io/kait/durable-steps/index.md#when-the-other-system-has-no-record-of-it).
  A handler that blocks its
  thread instead of suspending cannot be cancelled at all: the call
  waits for it and then ends unknown, whatever it returned, and its
  effect can land after the lease ended in the same way. Fourth, steps started by
  0.1.0-alpha.1 carry no lease, so such a step left started is an
  unknown outcome at once, as before (`ApprovalLeaseTest`,
  `SqliteApprovalResumeTest`, `PostgresApprovalResumeTest`).

### Turns whose process stopped

`recoverTurns` (experimental) resumes them on a store with run leases,
when you call it
([Recovering turns](https://ryvn-dev.github.io/kait/durable-steps/index.md#recovering-turns)).

- A turn that Kait 0.3 or earlier started has no run lease, unless its
  agent had child agents, so nothing tells whether it still runs, and
  `recoverTurns` refuses it (KAIT-E221).
  Continue it with `resume` once the process that ran it is gone.
- `recoverTurns` tells agents apart by the configuration that
  `manifest()` returns, which does not hold the instructions. Two agents
  that differ only in their instructions are one to it, so give each a
  store of its own.
- A turn that cannot renew its run lease for 29 seconds is cancelled and
  its caller gets KAIT-E126 `StaleVersion`, also when the turn only
  waited for a connection of a pool that is too small. Size the pool for
  one renewal every 10 seconds for each turn at work
  ([Run leases](https://ryvn-dev.github.io/kait/stores/index.md#run-leases)).
- A process that stalls for more than 30 seconds and then goes on has
  lost its turns. When another one resumed such a turn meanwhile, the
  model can have been asked twice and a read can have run twice; the
  first caller's answer is dropped
  ([When the instance was not gone](https://ryvn-dev.github.io/kait/recipes/finish-stopped-runs/index.md#when-the-instance-was-not-gone)).
- A store of yours written as `ExecutionStore by inner` has no run
  leases, whatever `inner` can do. Building an agent on it does not
  fail; it logs a WARN when the agent has a write tool.
  New turns then run without a lease: a second `resume` of a turn at work
  is not refused before it asks the model, and `recoverTurns` fails with
  KAIT-E220. Forward `RunLeases` too
  ([Wrapping a store](https://ryvn-dev.github.io/kait/stores/index.md#wrapping-a-store)).

### Paused turns and approvals

- The experimental `Tool.admit` route runs a tool's own allow check
  and key only, not `restrictTools` or middleware. A tool declared
  with `requireApproval` is never admitted there: `admit` returns
  `ToolAdmission.NeedsApproval`, which has no public way to run the
  tool; only an agent runtime admits it, through the protected
  `Agent.admitApproved`, under an approval from its execution store, or
  through `Agent.admitUnasked`, for a call its `onlyWhen` needed no
  person for. A write
  tool declared without `requireApproval` is still admitted at once,
  so code holding such a `Tool` can run a write that
  `callAfterApproval` would have held (`TurnApprovalTest`).
- `idempotencyKeys` of `kaitTurns` (experimental) never starts a second
  turn for a request sent again with its key, but the first answer can be
  missing: when the process stops, or the store fails, between the end of
  the turn and the save of its answer, and when `agent.resume` or
  `recoverTurns` finished the turn outside the routes. The same request
  then gets 409 `run_finished`. After a process stopped at the turn, an
  equal request gets 409 `turn_running` first, for up to 30 seconds,
  until the lease of that process ends; a turn that had not ended then
  goes on. A key is new again once the finished runs
  are deleted. Its records are finished runs, so `listRuns` returns them
  too. `kaitAgent` and `kaitStructuredOutput` do not read the header.
- A turn that pauses for a person (experimental `start`, `resume`,
  `streamTurn`; see [approval in the loop](https://ryvn-dev.github.io/kait/approval-in-the-loop/index.md))
  runs a step's tool calls sequentially, never in parallel, and when
  the step calls a tool that needs a person, every read of the step
  runs before any of its writes; there is no structured-output form of
  `start`. A rejection's result, which the model reads, carries the
  rejection's message, at most 1000 characters on one line, and never
  names who denied the call. Cross-tenant approval is not supported: on
  the experimental `kaitTurns` routes a decider whose `tenantOf`
  tenant differs from the turn's gets 404 before the approver rule is
  asked, and nothing opens it (`TurnApproverRoutesTest`). Not yet: an
  agent your own tool calls with `invoke` pausing the turn that called it
  (a child agent does, below). An approval
  authorises one start of its one call (the attempts of that start
  follow the tool's retry policy): there is no "always allow" decision,
  and the approver can change the arguments only of a tool declared
  `editable`, and only within the call's principal, tenant and domain
  version. Expired turns, which wait for a person and whose approvals
  all expired, stay in the execution store until the application calls
  `finishExpiredTurns`: Kait runs no background job, and the sweep
  leaves a turn being resumed and one with an unknown outcome. It leaves
  a turn whose process stopped at work too: `recoverTurns` resumes that
  one, and `finishRun` ends it ([below](#turns-whose-process-stopped)).
  A turn is marked
  finished in the execution store after its conversation is saved and
  its `afterAgent` hooks returned. When that last write fails, the call
  throws. Without a conversation, a later `resume` asks the model for
  the answer again and runs the hooks again. With one it asks nothing.
  It finishes the turn when the conversation holds exactly the turn's
  messages. With an `afterAgent` hook, a `listenerMiddleware` or a
  middleware class of your own that does not override `runsAfterAgent`
  with `false`, every `resume` throws KAIT-E106 with the answer in
  `exception.result`, so end the run with `finishRun`. So it does when a
  checkpointer that does not check versions holds other messages. `beforeAgent` runs when the turn starts and
  `afterAgent` when it completes or fails, possibly in another
  process: middleware state kept in memory between them is lost
  across a pause (`TurnHooksTest`). A turn that stopped can run both
  hooks again on its resume ([hooks](https://ryvn-dev.github.io/kait/approval-in-the-loop/index.md#hooks)). A
  turn keeps its step count,
  usage, provider attempts and the counts of the built-in model and
  tool call limits across a pause; other `KaitRun.counter(name)`
  counters start from zero on a resume (`TurnLimitsTest`).
- A rule that counts the turn's earlier calls
  (`requireApproval(..., because, onlyWhen)`, experimental) sees one tool
  in one turn: not another tool, a child agent's run, another turn of the
  conversation or a turn that runs at the same time. For a total over
  those, declare
  [a limit over every run](https://ryvn-dev.github.io/kait/production/index.md#a-limit-over-every-run). An approval already given for a later call stays
  valid when an approver raises an earlier amount, so its approver may
  have read a smaller total (`CumulativeApprovalTest`).
- When a turn stops after the model answered and before that answer is
  recorded, its `resume` asks the model again. Both requests count as
  provider attempts, but the tokens of the lost answer are missing from
  the turn's `usage` and from what `budgetMiddleware` counts, though the
  provider may bill them. What a failed attempt used is counted only as
  far as it is known: the usage the provider reported, or, for a budget,
  an estimate for an attempt that had begun to answer or was cut off. A provider that
  bills an attempt it answered with an error is not counted
  (`FailedAttemptBudgetTest`).
- A limit over every run (`limitTotal`, experimental) counts what the
  tool's outcome says. A write its handler reported as failed gives its
  amount back, though it may have taken effect; one that returned an
  error as text is used. A call whose step was ended, or whose run was
  deleted, by a process of 0.2.0-alpha.2 stays held until you
  [correct the total](https://ryvn-dev.github.io/kait/stores/index.md#totals-of-limits). In
  `InMemoryExecutionStore` the totals live as long as the store
  (`StoredLimitTest`, `TwoVersionTest`).
- What a model tells the user after a refusal is the model's own. Told
  that a call went over a limit, it may name a period that the limit
  does not have, since Kait's text has none: say the period in the
  `because` of `limitTotal`. Told that a child agent's task has no known
  outcome, it may say that the task was done; with
  `throwOnToolError = true` the turn throws KAIT-E123 and your
  application words the answer.
- A token limit over every run (`budgetMiddleware(maxTokens, key)`,
  experimental) holds nothing: requests at the same time can pass
  together, and the tokens of a request during which the process stopped
  are missing from the total (`StoredBudgetTest`).
- A turn that a budget or a limit stops (KAIT-E111, KAIT-E101,
  KAIT-E102) has failed for good: its run is finished, and a `resume`
  with a larger limit gets KAIT-E126 `RunFinished`. It stays open only
  while a write of it has no known outcome or its child agent's run is
  open. The writes it made stand, and its conversation does not hold the
  turn, so look at the run's steps with `loadRun` before you give the
  task to a new turn.
- A `resume` of a turn that stopped while it saved its conversation
  compares the whole stored conversation with the turn's messages. A
  store that trims what it saves, as `maxMessages` does, no longer holds
  them all, so the `resume` throws KAIT-E124 though the save had landed.
  Another turn that saved identical messages with identical tool call
  ids over the same version cannot be told apart from this one.
- A turn started without an owner (`owner = null`) has no owner check:
  anyone who can call `resume` with its run id continues it and has the
  results it recorded read to the model. `start` asks for an owner only of an agent
  with a tool declared with `requireApproval` or a child agent
  (KAIT-E222); pass one for every turn whose run id a user can name.
- `resume` compares the principal, tenant and domain version of the
  context only for a call that has not started. A write that is already
  recorded is read back whatever they are now
  (`TurnRecordedWriteTest`).
- A paused turn's run state holds its history, the step's calls and
  their arguments in plain JSON, and its step records hold result and
  denial texts; Kait encrypts none of it unless you give the JDBC
  stores a codec, and ids and idempotency keys stay readable then too
  ([Encrypt stored text](https://ryvn-dev.github.io/kait/guide/encrypt-stored-text/index.md)). With a codec or
  without, a note, a cut output or a file that 0.3 stored and that itself
  looks encoded, as `kait-codec:x:eA==` does, is refused with KAIT-E259,
  and a run with such a note cannot be loaded until
  [you mark the row as plain](https://ryvn-dev.github.io/kait/guide/encrypt-stored-text/index.md#content-that-looks-encoded)
  (`StoredContentTest`). The state is dropped when
  the turn completes or fails for good, but a turn that is never
  resumed keeps it until the application deletes it, and the approval
  and step records always stay (`TurnDataTest`, `TurnApprovalTest`,
  `UnsettledTurnTest`). Content parts of your own types come back as
  `UnknownContentPart` after a pause.
- A recorded approval result is returned only under its own binding,
  but a recorded denial is returned to every call of the step,
  whatever its principal, tenant or arguments: the denial's text names
  the approval, not who denied it (`ApprovalCallTest`,
  `ApprovalReplayBindingTest`).
- Without an approver rule, `decideApproval` records the decision of
  anyone who can call it, the principal that requested the call
  included; `callAfterApproval` without a rule then uses an approval
  from anyone but that principal, and requests a new one in place of
  the requester's own (`SelfApprovalTest`). Pass the same rule to
  `decideApproval(..., approvers)` and `callAfterApproval(...,
  approvers)` to refuse deciders outside the tenant or without the
  role (`ApproverRuleTest`).
- Approval expiry and approval leases are checked at the store's
  time, `ExecutionStore.now()`. A `JdbcExecutionStore` without a
  `clock` reads it from the database, so on PostgreSQL every process
  reads the server's time; on SQLite, and for a store given a
  `clock`, each process reads its own host's clock, and processes on
  different hosts disagree by their clock skew: an approval expires,
  and a lease ends, that much earlier or later in one of them. One
  exception: the lease of a started approval step is written at the
  store's time, and a `JdbcExecutionStore` compares it with the
  database's time when another worker asks whether it is still live.
  The two differ only for a store given a `clock`, by the difference
  between that clock and the database's.
- An approval's expiry is last checked immediately before its call's
  step is started, after the approver rule was asked, and the start is a
  second store call that does not check it again. An approval that
  expires while the store takes the start still lets its call run. Where
  the instant matters, have the system the write calls check it too.
- The arguments of an approval and the `boundTo` of a durable step are
  compared by a hash of their UTF-8 text. Half of a surrogate pair, which
  is not valid Unicode, becomes `?` there, so two values that differ only
  in such a character count as the same. Where that matters, refuse such
  text first, for a tool in its `allow`.

### Writes that can run twice

- A store-backed run scope refuses a `WriteRepeat.NewWrite` write
  through its tool port outside `durableStep` (KAIT-E218), because a
  resumed run could give a different write the old write's
  `runId:step:index` key. A key function's key is passed on
  unchanged, so one not derived from the write's arguments can name
  two writes (`ResumedOperationIdTest`).
- A `WriteRepeat.NewWrite` write in a nested run inside `durableStep`
  (an `agent.invoke`, say) is keyed `<nested run id>:<step>:<index>`
  with a random run id that no record keeps; when it ends Unknown,
  only the step's KAIT-E123 names the key, so a crash before you
  store it loses it. Give such writes a key function
  (`DurableStepNestedWriteTest`).
- A write tool can run more than once: in `invoke` and `stream` when
  the model calls it again after an unknown outcome, in the same turn or
  in a later one when the user asks again, under a transient retry
  policy, when a client retries a failed turn, in two concurrent turns,
  and in the run-scope cases above. The key is the same only from a key
  function; under `WriteRepeat.NewWrite`, and for an imported MCP write
  without `idempotencyKeys`, it is new.
  Kait passes an idempotency key and does not drop repeats itself. See
  [When a write can run twice](https://ryvn-dev.github.io/kait/production/index.md#when-a-write-can-run-twice).
- A turn of `start`, `resume` or `streamTurn` does not send a write
  again while an earlier request for it is unsettled. It finds that
  request by the same tool and arguments at an earlier model step of the
  same run, or by the same tool and the same key of the tool's own key
  function, at an earlier model step or in another run that is not
  finished. It does not find: a write without such a key when it comes
  with other arguments or in another run, two calls for the same thing
  in one reply, two turns that start the write at the same moment, a run
  finished with `evenWithStartedSteps`, and a write of another run when
  its key has a NUL character or the store does not find runs by a key
  (KAIT-E245) (`RepeatAfterUnknownTest`).
- Two users whose writes have the same key hold each other up while one
  of them is unsettled. Put the tenant in the key.
- After `reconcileCompleted` a later call for the same thing is sent
  again. A resumed turn reads the recorded answer, and a new call does
  not. `recordedWrite` in the handler gives the recorded answer to every
  later call (`RepeatAfterUnknownTest`).
- A person who is asked to approve a write is not told that an earlier
  request for it is unsettled, and an approved write is sent.
- A write tool with a `Transient` retry policy whose handler runs
  another agent, and then fails, is tried again although a write in there
  completed, when that write's key came from its own key function. The
  next attempt can run the inner write again, and only that key lets the
  other system drop the repeat (`WriteThatRunsAnAgentTest`).

### Watched runs and history

- Starting a run once and watching it by id is experimental and
  in-process only (`RunRegistry`, `kaitRuns`). Another process, or
  this one after a restart, does not know the run, so a start there
  runs the turn again and calls its write tools again. Only a system
  that drops a repeated idempotency key makes the effect happen once.
  Events are not persisted
  (`RunObservationTest`, `RunRegistryTest`).
- An `eventId` is unique within one stream only. A resumed turn, its
  child runs and a run scope opened again under the same run id count
  from 0 again, so a client keeps its list of seen ids for each stream
  ([events](https://ryvn-dev.github.io/kait/events/index.md#de-duplicating-and-resuming)).
- `decodeAgentEvent` reads an `outcome` name it does not know as
  `Unknown`, so a reader older than the writer cannot tell which outcome
  added later it was. Kait 0.3 and earlier read such a name as `Failed`
  when the event's `isError` is true and as `Completed` otherwise. None
  has been added since 0.1.0-alpha.1. Upgrade readers before writers, or
  read the envelope's `outcome` yourself.
- A registry keeps the last `maxEventsPerRun` events per run (default
  1024), counted in events, not bytes. An observer that needs an
  evicted event gets a gap error (KAIT-E128) instead of a resumed
  stream. A finished run is forgotten after `retention` (default 5
  minutes), or earlier when `maxRuns` (default 1000) is reached; then
  observing it answers 404 and starting its id runs the turn again.
- A second start with the same run id is compared on message and
  conversation id only; its context is not compared and is not used.
- A durable step sees the writes Kait runs in its block's coroutines,
  nested runs, scopes and steps included. A write in a coroutine that
  does not inherit the block's context (another `CoroutineScope`,
  `GlobalScope`) is not seen, so the step is recorded Completed even
  when that write ended Unknown (`DurableStepNestedWriteTest`). A write
  whose handler a middleware calls from another scope is seen: the
  handler keeps its run (`OffloadedHandlerTest`).
- A registry run takes only the caller's `withBudget` scopes from
  the coroutine that starts it. It is its own run: the caller's run
  id, deadline, provider attempt count, durable step and
  `InterruptedWriteRecorder` do not reach it, so a run started inside
  a durable step is not recorded by that step (`RunRegistryTest`).
- A runtime that implements only the plain `stream` gets its events
  renamed to the run id, but its tools and listeners still see the
  runtime's own run id.
- The chat routes (`kaitAgent`) are unchanged: every stream request
  starts a new execution, and a disconnect cancels it.
- History is committed before the run-end hooks run, so they see
  `RunEnd.Completed` only after the commit succeeded and
  `RunEnd.Failed` when it failed; the SSE and JSON routes do not
  report completion before the commit either
  (`CompletionAfterCommitTest`). The commit itself can still fail
  after the tools ran.

## Tools and concurrency

- Tool argument parsing is lenient about scalar types: a JSON number
  or boolean sent for a string field reaches the handler as its text
  form, and a numeric string sent for a number field is parsed, so
  validate values that matter in the write tool's `allow` check
  (`FakeModelFailureTextTest`).
- Write tools requested in the same model step run one after another.
  A write declared `parallel = true` may overlap with other writes
  declared the same way (`ParallelToolEffectsTest`).
- `allow` and `restrictTools` are asked before a call's `wrapToolCall`
  middleware runs, and again only before a retry. When a middleware waits
  before it calls its handler, in a queue for example, access withdrawn
  meanwhile does not stop that write. Ask again in the middleware after
  the wait, or in the tool.
- A tool, hook or middleware that calls its own agent with the
  `conversationId` of the run it is in is refused with KAIT-E149. Kait
  knows such a call by its coroutine. One made outside the run's
  coroutines, as with `runBlocking` inside a handler, still waits for
  that run to end, while the run waits for it. Nothing reports this at
  once: a time limit ends it, such as the agent's `timeout` with
  KAIT-E103, and without any limit it never ends. Use another
  conversation id, or none.
- A started write that is cancelled is reported as an unknown outcome,
  never as `Cancelled` (`ParallelToolEffectsTest`). Only a write with a
  step of its own, in a turn or through `callAfterApproval`, keeps its
  known outcome when its handler had already ended and that end was
  recorded (`CancelledBeforeRecordTest`). Through a tool port
  the caller sees it only with an `InterruptedWriteRecorder` in its
  coroutine context; without one the port just rethrows the
  cancellation (`PortCancellationTest`).
- A write through the tool port of an experimental run scope, outside
  `durableStep`, has no step of its own: only the run's record keeps how
  it ended. When the store does not take the event of its end, the write
  is `Unknown` for everyone, also when a `wrapToolCall` middleware threw
  after it (`ListenerCutOffToolTest`).
- A listener is told of a tool call after every `wrapToolCall`
  middleware has ended, those outside `listenerMiddleware` too. A
  middleware whose handler just returned cannot rely on `onToolCall`
  having been called. When a middleware outside answers while the rest
  of the call still runs, the record's `duration` runs until the
  listener is told (`ListenerCutOffToolTest`).
- The metrics of `kait-otel` have gaps. A run that pauses for approval
  records none of the `gen_ai.invoke_agent` metrics, and neither does
  its resumed part; the model and tool calls of both are recorded. A
  model call that a middleware makes with `KaitRun.callModel` is not
  recorded, nor its tokens, and neither is one that the cancellation of
  its run cut off (`OpenTelemetryMetricsTest`).
  Under `GenAiMetricNames.V1_41` nothing is recorded of a run, and a
  tool call has neither its tool's name nor its outcome.
- When recording the start of a write, or of any call after approval,
  fails in a way that may have stored it, the call ends `Unknown` though
  its handler did not run, and a listener is told `Unknown` too, for a
  read as well (`ListenerCutOffToolTest`). Look at the step with
  `loadRun`: one that is started has to be reconciled.
- When a `wrapToolCall` middleware ends while the start of a write's
  first attempt is being recorded, the handler never runs, but the step
  was already recorded as started: the write ends `Unknown` and has to be
  reconciled, although nothing ran (`LeftBehindWriteTest`).
- A resumed turn reads a write you reconciled as you recorded it, except
  in two cases, where what a hook made of the unknown result stays. The
  hook turned it into a result that is no error. Or its text no longer
  says that the outcome is unknown, and something other than a step's end
  was recorded in the run since the write was reconciled, such as the
  start of another write by a resume that then stopped. With
  `InMemoryExecutionStore`, a change of another run between two
  reconciles of this run counts as such a record for the first of them.
- That resume finds the step of a result by counting the model's answers
  back from the last one. After a hook removed or added an answer in the
  middle of the history, an earlier result can keep its old text. It can
  also read the end of the same call made in a neighbouring step.
- When two calls of one reply share an id, as from a server that sends
  none, that resume tells their results apart by their order. After a
  hook removed or added one of them, a write you reconciled can stay as
  the model was told.
- An imported MCP write that the server answers with `isError` is
  reported `Failed`, on the server's word, so the model may call it
  again under a new key, unless `unknownOnError` of `mcpTools` names the
  tool. With `idempotencyKeys` of `mcpTools` it goes out under the same
  key. It is `Unknown` when the call throws (a lost
  connection, say; `McpImportEdgeTest`), or when the result's `_meta`
  has `dev.ryvn.kait/outcome` = `unknown`, which a tool exported with
  `Server.kaitTools` sends for a write that may have taken effect. That
  mark is a convention of Kait. MCP does not define `isError` as
  "nothing happened", and a server that uses the MCP Kotlin SDK directly
  sends it for nearly every exception of its tool, one after the effect
  included. So name the writes of such a server in `unknownOnError`, or
  ask the other system before you repeat a write that it answered with
  `isError`.
- The result of `invoke` does not say whether a write ran, and neither
  does the exception it throws. Before you repeat a failed `invoke`, ask
  a `WriteCallRecorder` in the coroutine context
  ([before you repeat a failed run](https://ryvn-dev.github.io/kait/guide/tools/index.md#before-you-repeat-a-failed-run)).
- Over HTTP, a client built without `kaitMcpTimeouts` can end an MCP
  call before `callTimeout` (CIO: 15 s). Tested on CIO only; stdio limits
  are untested.
- An imported MCP tool gives the model text only. An image, audio or
  resource block of a result is left out, and the text says so with one
  line for each kind, such as `[image/png content not shown]`; the
  content itself reaches neither the model nor your code
  (`McpDroppedContentTest`).
- Only `finishReason = Length` marks a reply as truncated: tool calls
  of a reply that ended with `ContentFilter` or `Unknown` run when
  their arguments parse, and arguments that are not valid JSON never
  run. A run that expects a typed answer stops at a `ContentFilter`
  reply, so its tool calls do not run. An experimental run scope's tool port knows a truncated call by its id at
  that model step; a call a strategy builds from a truncated reply's
  arguments, or passes to the experimental `callAfterApproval`, runs
  (`TruncatedToolCallTest`, `MalformedAndTruncatedOutputTest`,
  `StructuredRepairTest`).
- A model call that a tool or middleware makes with the experimental
  `KaitRun.callModel` skips every `wrapModelCall` middleware, so the
  guardrails, listeners and `budgetMiddleware`'s pre-call check never
  see it (`CallModelBypassTest`).
- A [child agent](https://ryvn-dev.github.io/kait/guide/delegation/index.md) (experimental) is called alone in
  its model step, at most 8 deep, and only in a turn: no parallel
  children, no child that outlives its parent's turn, and no hand-over
  of the conversation. Its answer stays in its run until that run is
  removed. That every run above still holds its lease is checked before
  a child's write starts, not in one step with it: when the parent loses
  its lease in between, that one write can still land, recorded once in
  the child's run (`ChildAgentTest`, `JdbcChildAgentTest`). A `resume`
  does not ask the parent's `allow` again for a child that had started a
  write and stopped at a later model call, so such a child can go on to
  further writes under its own tools' checks
  ([delegation](https://ryvn-dev.github.io/kait/guide/delegation/index.md)). A `resume` that refuses the
  delegation finishes the child's run, except while a write of the child
  has no known outcome or another process holds the child's lease: it
  then fails with KAIT-E126 and the turn stays open for a later resume.
  Both runs also stay open, with KAIT-E123, when `throwOnToolError` is
  set and a write of the child took effect (`RevokedDelegationTest`). A
  parent's `modelCallLimitMiddleware` and `toolCallLimitMiddleware` do
  not count the child's calls.
- Once the end of a refused delegation is recorded, lifting the refusal
  does not bring that call back: a later `resume` of the turn keeps the
  end, and the task needs a new call (`RevokedDelegationTest`,
  `JdbcChildAgentTest`). When the call ended with an exception, that end
  is in the parent's run record alone until the turn is finished. If it
  is missing there, because the process stopped after it finished the
  child's run, the record was full or the store keeps no run records,
  the next `resume` reads the finished child as `Failed`, also when
  `allow` refuses again, unless a middleware ends the call itself. A
  child run that had not been created yet can then be started if the
  call is now allowed.
- A `resume` that reads the end of a call back from its step tells the
  model only. When the process stopped after the store took that end and
  before the stream and a listener were told, they never hear of it; the
  step and the run's record have it ([streamed events](https://ryvn-dev.github.io/kait/events/index.md)).
- `MaxStepsExceededException.completedToolCalls` names a read that a
  `wrapToolCall` middleware answered without calling it when
  0.2.0-alpha.2 paused the turn for a person in that step and this
  version resumed it: that version kept the read's result, not where it
  came from (`RunToolCallsTest`).
- When a call to a child agent ended with an exception and its turn was
  not finished, because the process stopped or the store did not take
  the save, the next `resume` streams that call's `ToolStarted` and
  `ToolFinished` again, with the recorded outcome. A listener is not
  told of it again.
- An `InMemoryExecutionStore` that holds `maxRuns` runs (default 1000)
  evicts finished ones, also the run of a child agent whose answer the
  parent has not used yet. Such a parent cannot be resumed: every
  `resume` fails with KAIT-E126 `RunNotFound`, or with KAIT-E139 when it
  passes a decision for the child's approval, and the store no longer
  says what the child wrote. End it with `finishRun`. A larger `maxRuns`
  makes this rarer, and `JdbcExecutionStore` keeps a child's run until
  the run above it is finished.
- Child work your own code starts is cancelled with its parent
  (`ChildRunCancellationTest`); there are no detached child runs.
- A child run scope (experimental) keys tool calls by the root scope's operation ids
  (`runId:step:index`, `runId:<step id>@<version>:step:index` inside
  `durableStep`), not by its own run id, so two child scopes
  that name the same step and index repeat one call under one
  idempotency key (`RunScopeTest`).
- `OpenAiChatModel` retries without the native response format only in
  `complete`; `stream` surfaces the provider's 400 as a
  `ProviderException`.
- `timeout` bounds each `invoke`. One deadline spans a strategy only
  when it runs inside an experimental run scope: the scope's `timeout` bounds every
  run in it (`StrategyConformanceCases`, `RunDeadlineTest`). A
  `withDeadline` inside the scope cancels nested runs from outside, so
  a stream there loses the `ToolFinished` event of a write in flight.
  A timeout is reported as KAIT-E103 only by the bound that created
  it. A `withTimeout` inside `withDeadline` that expires first throws
  its own `TimeoutCancellationException`. Inside a run it is the
  failure of the code that set it: that tool's failure in a handler,
  and in a hook, a middleware or a `ChatModel` an ordinary exception
  that fails the run, with the timeout as its cause. When the run's own
  `timeout` has expired as well by then, the caller gets KAIT-E103. A
  caller's `withTimeout` around `invoke` or `stream` ends the run `Cancelled`
  for afterAgent (`DeadlineOwnershipTest`, `CallbackTimeoutTest`,
  `WhoCancelledTest`).
- The summary `summarizationMiddleware` writes is a `Message.User`, and
  nothing in it says which part came from the user. Text of a tool result
  that the summary repeats reaches the model with the user's role, in that
  run and in every later one that loads the saved history. The summary
  model reads the older messages as one text with `User:` and `Tool
  result:` at the start of each, so a tool result can also hold a line that
  looks like the user's. When your tools return text that others write, put
  the rules in each write tool's `allow` or `requireApproval`, not in the
  conversation, or say in `summaryPrompt` how to report such text
  (`SummarizationMiddlewareTest`).
- Tool search (`toolSearchMiddleware`, experimental) is tested with a
  scripted model only. Whether a real model searches when it should, and
  from how many tools on a search helps, is not measured. The default
  matcher compares words and knows no synonyms
  ([Many tools](https://ryvn-dev.github.io/kait/guide/tool-search/index.md)).
- `kait-tools-files` has no tool that deletes, moves or renames a file.
- One `file_edit` call makes one change in one file; there is no edit of several places or files that takes effect as a whole.
- `file_edit` and `file_write` take no hash or version of the file as the model read it: a file changed since then is edited
  when the old text is still there once.
- `fileTools` has no list of names that are never written, such as `.git`, `.env` or key files; your `allowWrite` decides.
- `fileTools` keeps no log of its changes beside the run record.
- The files that `codeTools` hands to a program and gets back are not joined to the folder of `fileTools`.
- `fileTools` takes no approval: `allowWrite` may ask a person itself, but a turn does not pause for a file write.
- `file_read` shows a line up to `maxLineCharacters`, and no tool returns the whole of a longer one. The answer says so, and
  that `file_search` shows the part of the line around the first match of its pattern.
- `fileTools` checks the links on a path before it opens the file. Another program that puts a link there in between can
  lead the call out of the folder.
- Two processes that write one file at the same moment through `fileTools`, or `fileTools` and another program, can lose
  one of the changes. Within one process the calls wait for each other.
- An edit asked again is recognised by the text in the file. When something else changed those lines in between, it may be
  made again.
- A list, a read and a search end at their timeout. A write waits for a disk that does not answer.
- A regular expression that reads no text, such as a deep repeat of an empty group, ends the call at the timeout but can use
  a processor for longer.
- A file that `fileTools` replaced keeps its permissions, not its owner, its hard links or its extended attributes.
- A write is not known to survive a loss of power.

## OpenAI-compatible endpoints

- `openAi(...)` is tested against recorded OpenAI response shapes, not
  against other servers. The opt-in `examples/live-test` has been
  run against OpenAI (Responses API) and Ollama (Chat Completions);
  vLLM, OpenRouter and every other OpenAI-compatible server are
  untested.
- Tolerated beyond the OpenAI shapes, and nothing else: message content
  as a list of parts, in a reply or a streamed delta (the `text` parts
  joined in order, other part types skipped), and a Responses message
  content given as a string; token counts in another integral notation
  (`12.0`, `"12"`, `1.2e1`); a streamed Chat Completions tool-call delta
  without `index` (it continues the current call unless it carries
  another id); a tool-call id and name repeated in every delta (the
  first non-empty one wins); tool calls with `finish_reason: "stop"`;
  `[DONE]` without a finish reason (`Stop`, or `ToolCalls` when calls
  were streamed); and a Responses `response.completed` or
  `response.incomplete` with its output absent or empty after text or
  calls were streamed (completed from what was streamed, with the
  terminal event's usage and status).
- Usage with a count missing, negative or not an integer, or with only
  `total_tokens`, is unknown (`null`): budgets estimate the call, and a
  run that recorded no tokens sends `"usage": null` from the Ktor
  routes. A provider that reports 0 output tokens for a reply with text
  or tool calls has that output estimated by budgets.
- Content of any other shape, a choice without a message, a tool call
  or output item that is not an object, a refusal without string text,
  and a Responses terminal event with no output when nothing was
  streamed are a `ProviderException` (KAIT-E301), never an empty answer.
- Passed through as sent: a missing tool-call id or name stays empty
  (an empty name reaches the loop as an unknown tool and never runs);
  tool arguments that are missing or not a JSON object string never run
  the tool and the model is told; a missing or unrecognised finish
  reason is `Unknown`; the message `role` is not checked; only the
  first Chat Completions choice is read.
- Kait does not continue a conversation that the provider keeps. Every
  request carries the whole history, a Responses request is sent with
  `store = false`, and no id of an earlier response is sent.

## Storage

`kait-store-jdbc` is experimental and on Maven Central from
0.2.0-alpha.2. It stores
conversation history (`JdbcConversationStore`) and execution state:
runs, durable steps and approvals (`JdbcExecutionStore`). It does not
manage your domain state or connection pools, and it changes tables of
an earlier schema version or deletes anything only when you call it:
`createSchema()` refuses tables of another shape, and
`migrateSchema()` moves the versions it knows, with every process that
uses the tables stopped
([stores](https://ryvn-dev.github.io/kait/stores/index.md#what-kait-does-not-do)).

- Finished runs stay until a job of yours calls `deleteFinishedRuns`
  ([stores](https://ryvn-dev.github.io/kait/stores/index.md#deleting-finished-runs)), which deletes every row
  of a run, and it never touches a run that is not finished. Deleting a
  run's rows with SQL instead leaves its lease row and its run record.
  The record's private alias table holds the run id, step ids and
  approval ids, so delete the run's rows in the three
  `<prefix>run_record_*` tables too when an id says something about a
  person.
- Delete a conversation with `JdbcConversationStore.deleteConversation`.
  Its messages go; its id stays in the high-water table with the number
  of its last version. The messages a turn keeps in the execution store
  stay until `deleteFinishedRuns` deletes its run
  ([Deleting a conversation](https://ryvn-dev.github.io/kait/guide/memory/index.md#deleting-a-conversation)).
- `JdbcExecutionStore` numbers a run created again under a deleted
  run's id from 1 again, so a writer still holding a version of the
  deleted run can match the new one when that is not leased
  (`JdbcExecutionStoreContract`). A change of a leased run, as every new
  turn on this store is, also needs its live lease, and a leased run
  whose row was deleted with SQL while its lease row stayed is never
  created again (`SqliteRunLeasesTest`, `PostgresRunLeasesTest`). Delete
  runs only when no process holds them.
- `InMemoryExecutionStore` keeps the id of every leased run, so of every
  new turn, for as long as the store lives, also after the finished run
  was evicted. That id is never used again: a new turn under it gets
  KAIT-E126 `RunFinished` (`RecoverTurnsTest`).
- A run record is full at 100,000 events. A change that would record one
  more is refused, except the end of a started step, a reconcile and the
  finish, so end what is started, finish the run and go on under a new
  run id ([stores](https://ryvn-dev.github.io/kait/stores/index.md#run-records)).
- `runRecord` of a `JdbcExecutionStore` refuses a record with a missing
  event with KAIT-E228, also when the last rows of a run are gone from
  `<prefix>run_record_events`, deleted with SQL or lost in a partial
  restore. The turn of that run still goes on, and its record stays
  refused (`NewestReleaseOperationsTest`).
- `offered` in a run record has the tools of the first request of a model
  call that got to the provider. When a `wrapModelCall` middleware asks
  again with other tools, the record does not show those.
- A turn's write or a call after approval that a full run record kept
  from running looks as if it may have run. When the record has no room
  for the start of its step, which takes two events after an approval,
  the call is reported `Unknown`, though no step was started and there is
  nothing to reconcile. When the start took the last event, the handler
  is not called and the step stays started: the record shows no
  `HandlerCalled` for the call, so reconcile the step as failed. Only the
  step of a read after approval is ended as failed by itself, when the
  event of its handler call is the first one that finds no room.
- A full run record also goes without the end event of a delegation that
  a `resume` refused, so that the child's run can still be finished
  (`RevokedDelegationTest`).
- On a full run record, a model call in the block of a `durableStep`
  fails and leaves that step started, the end of a `readStep` is refused
  after its block ran (KAIT-E147), and a write that a `runScope` calls
  outside any step ends `Unknown` (KAIT-E123), since nothing else records
  its end.
