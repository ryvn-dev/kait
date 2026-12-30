# Guarantees

> Kait 0.4.0-alpha.1. All pages: https://ryvn-dev.github.io/kait/llms.txt

Kait's own runtime keeps these; each entry below has the exact terms.

- A handler runs only after the tool's `allow` and every `restrictTools`
  rule let the call through.
- A tool with `requireApproval` never runs from `invoke` or `stream`.
  An approval lets one call start, at most once, with the approved
  arguments.
- With `because`, `onlyWhen` gets every earlier call of the tool in the
  turn that completed, runs or has an unknown outcome, also on a
  resume. If one cannot be told, a person is asked.
- Step, call and `budgetMiddleware` limits go on over a turn's resumes.
- No resume repeats a write recorded as ended by a turn,
  `callAfterApproval` or `durableStep`, or one that is `Unknown`: it may
  have taken effect (KAIT-E123).
- After a write ran in a request, `kaitAgent` and `kaitTurns` answer a
  failure with `retryable: false`.

Most rest on a store with a correct compare-and-set and clock, and on a
principal and tenant your application authenticated.

Kait does not:

- make an effect happen once. A new model call, client request or
  declared retry can write again: the system you write to must drop a
  repeated idempotency key.
- record the writes of `invoke` and `stream`, or the start of a
  `readStep`: its block may run again, so write tools are refused there
  (KAIT-E146).
- count over several turns or a day, except in a limit with a `key`.
- authenticate anyone, or stop what a tool started elsewhere.

What Kait promises about tool calls, approvals, stores and errors, where
each promise is enforced in the code, which tests exercise it, and what
it leaves out. Most of it is experimental API (`@ExperimentalKaitApi`):
approval in the loop, the execution stores and the turn routes may
change before 1.0, and this page changes with them.

A test shows that the cases it runs behave as stated; it does not
cover every interleaving, input or failure. When the code and this
page disagree, the code is what runs: please open an issue.

## How to read an entry

Every entry has the same five parts:

- **Guarantee.** The promise, in one sentence.
- **Enforcement boundary.** The module, file and functions that keep
  it. Code outside them is not trusted to keep it.
- **Verification boundary.** The test classes that exercise it. Tests
  whose name starts with `Postgres` run only when
  `KAIT_TEST_POSTGRES_URL` is set.
- **Evidence level.** One of three:
    - `Tested`: the tests named exercise the promise in this repository;
      `checkGuarantees`, below, confirms that those test classes ran and
      passed, not what they assert.
    - `Trusted`: it holds only if something outside Kait behaves as
      stated there.
    - `Unverified`: the code is written to keep it, and no test checks
      it yet.
- **Outside the guarantee.** What the promise does not cover.

A level can go on with `; rests on:` and one or more premises. The
tests ran with those premises true; Kait does not check them, and where
one is false the promise is not kept:

- **store compare-and-set**: the store accepts a change only from the
  version the writer read, and refuses every other one. The in-memory
  and JDBC stores are tested for it; a store of your own must keep it.
- **store clock**: the store's time moves forward, and every process
  using the store reads the same one. On SQLite, and for a store given
  a `clock`, it is each host's own.
- **authenticated principal**: the principal and tenant the application
  passes are the person's real ones.
- **cancellation stops the effect**: cancelling a handler also stops
  what it started outside the process.
- **idempotent downstream**: the system a write calls drops a repeated
  idempotency key.
- **MCP server honours the key**: an MCP server does the same with the
  key it is sent. No entry below rests on it, because no entry promises
  anything about an MCP server's effects.

`./gradlew checkGuarantees` reads the last test results and fails when a
test class named here did not run or skipped a test, or when an entry's
text rests on a premise its level does not name.

[Trusted boundaries](#trusted-boundaries) lists what Kait relies on
and does not check; the [threat model](https://ryvn-dev.github.io/kait/threat-model/index.md) puts the two
together. The last section lists the
[seven defects found in 0.1.0-alpha.1](#seven-defects-found-in-010-alpha1-and-what-changed)
and the test that pins each fix.

## Tool calls

### An unauthorised write never reaches its handler

**Guarantee.** A tool's handler runs only for a call that its own
`allow` check admitted and every `restrictTools` restriction allowed,
once per admission, from inside that call's `wrapToolCall` chain (a
retry is admitted again and passes every restriction again first); a
denied, hidden, truncated or malformed call never runs.

**Enforcement boundary.** `kait-core`,
[`ToolPipeline.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/ToolPipeline.kt):
`execute()` refuses a call the request did not offer or that came
from a truncated reply, and a handler called before the gate, twice or
after the call finished (KAIT-E120);
[`ToolGate.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/ToolGate.kt):
`enforcePolicyGate()` runs the tool's admission and then each
restriction through `restrictionDenial()`, and a restriction that
throws denies the call;
[`ToolAttempts.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/ToolAttempts.kt):
`executeWithRetry()` admits each retry again and asks every
restriction again before it. `kait-api`,
[`Tools.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-api/src/main/kotlin/dev/ryvn/kait/Tools.kt):
`admit()` answers `Denied`, `Admitted` or `NeedsApproval`, and
`execute()` of an admission runs the handler once (KAIT-E134).

**Verification boundary.** `ToolGateTest`, `PolicyGateTest`,
`SingleUseAdmissionTest`, `RevokedAuthorityTest`, `ToolAdmissionTest`.

**Evidence level.** Tested.

**Outside the guarantee.** Code in the same process that calls a
tool's handler itself, subclasses `Agent`, or reaches Kotlin
`internal` members from Java (see
[Trusted boundaries](#trusted-boundaries)). `Tool.admit` called
directly: it runs the tool's own check and skips `restrictTools`.
A reply counts as truncated only when its finish reason is `Length`,
so a call a strategy of your own builds from a cut-off reply runs.
What `allow` decides, and whether a tool that writes is declared as a
write, is the application's: Kait enforces the answer, not its
correctness.

### A tool that needs a person never runs from invoke or stream

**Guarantee.** `invoke`, `stream`, a run scope's tool port,
`ManagedTool.call` and `asUnmanagedPort` refuse a call to a tool
declared with `requireApproval` (KAIT-E135), whatever its `onlyWhen`
says, and `invoke` and `stream` refuse the whole model step before any
of its tools runs.

**Enforcement boundary.** `kait-core`,
[`ToolGate.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/ToolGate.kt):
`approvalNeededError()` and `admitWith()`, which admits a
`NeedsApproval` only with an approval the runtime loaded from its
execution store, or for a call of a turn that keeps it as one
`onlyWhen` needed no person for. `kait-api`,
[`Agent.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-api/src/main/kotlin/dev/ryvn/kait/Agent.kt): the
protected `admitApproved()` and `admitUnasked()` are the only ways to
turn a `NeedsApproval` into a runnable admission.

**Verification boundary.** `TurnApprovalTest`, `ToolAdmissionTest`,
`ConditionalApprovalTest`.

**Evidence level.** Tested.

**Outside the guarantee.** A tool declared without `requireApproval`:
it runs from every entry point under its `allow` check alone.

### Whether a call needs a person is asked once and kept

**Guarantee.** For a tool declared with `requireApproval(...,
onlyWhen = ...)`, a turn asks the condition at most once for each call,
after the tool's `allow` let the call through, and saves the answer in
the same save as the step's calls, before any tool of the step runs or
any approval is requested. Every resume, in any process, follows the
saved answer: a call saved as needing no person runs without an
approval, and every other call of the tool runs only under one. A
condition that throws, and a turn saved without an answer, need a
person. A condition with `because` is asked again on a resume, as the
next entry says, and only adds a person.

**Enforcement boundary.** `kait-core`,
[`TurnTools.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/TurnTools.kt):
`unasked()` asks the condition, and `execute()` reads only the kept
answers;
[`Turns.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/Turns.kt):
the tools checkpoint keeps them in the turn's saved state, which
`save()` writes with a compare-and-set on the run's version;
[`TurnChecks.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/TurnChecks.kt):
`requireSameTools()` refuses a call that needed no person under an
agent whose tool has no condition (KAIT-E221). `kait-api`,
[`Agent.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-api/src/main/kotlin/dev/ryvn/kait/Agent.kt):
`admitUnasked()` refuses a tool without a condition.

**Verification boundary.** `ConditionalApprovalTest`.

**Evidence level.** Tested; rests on: store compare-and-set.

**Outside the guarantee.** What the condition answers: Kait follows
it. A model step that stopped before its calls were saved is asked for
again, and its new calls are asked about anew. A call that needed no
person runs on a later resume even when the condition would ask by
then; `allow` runs again there and can refuse it.

### A limit over a turn's calls counts every call that may have taken effect

**Guarantee.** For a tool declared with `requireApproval(...,
because = ..., onlyWhen = ...)`, the condition gets the inputs of every
earlier call of that tool in the turn that completed, is running, has
no known outcome, or was let through or waits for a person before it in
the same reply, each with the arguments it runs with. So does every
resume, in any process. When one of these calls cannot be told, the
call needs a person. Until a write of the step was started, a resume
asks the condition again for the calls it let through; its answer can
add a person and never removes one.

**Enforcement boundary.** `kait-core`,
[`EarlierCalls.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/EarlierCalls.kt):
`before()` reads the calls from the turn's step records, approvals and
messages;
[`TurnTools.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/TurnTools.kt):
`unasked()` asks the condition in call order before any tool of the
step runs, and `stillUnasked()` asks it again on a resume. The save
that enters the step and the start of each write are a compare-and-set
on the run's version, so a process that counted from an older state
starts no write.

**Verification boundary.** `CumulativeApprovalTest`,
`CumulativeLimitCrashTest`, `VerifyWritesTest`,
`EarlierVersionTurnTest`.

**Evidence level.** Tested; rests on: store compare-and-set.

**Outside the guarantee.** What the condition adds up and compares: a
negative amount that `allow` lets through makes room for others. Calls
of another tool, a child agent, another turn, or a turn that runs at the
same time. A write its handler reported as failed though it took effect.
An approval given for a call stays valid when an approver raises an
earlier one afterwards.

### The limits of a turn go on after a pause or a restart

**Guarantee.** The step limit, `maxReasks`, `maxProviderAttempts`,
`modelCallLimitMiddleware`, `toolCallLimitMiddleware` over all tools or
one, and `budgetMiddleware` count a turn from its start to its end. A
resume, in any process, goes on from the turn's last save, and a write
whose start was recorded after that save counts too. The save that
enters a step holds each of its calls in the tool call limits that count
it, before the first of them runs.

**Enforcement boundary.** `kait-core`,
[`Turns.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/Turns.kt):
`save()` writes the counts with the turn's state, with a
compare-and-set on the run's version;
[`TurnLimits.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/TurnLimits.kt):
`counts()` gives each save what is used and what the calls without a
result hold, and `countReached()` adds the calls a crash left recorded;
[`ModelCaller.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/ModelCaller.kt):
`callModel()` counts an attempt before it is sent, and `chargeFailed()`
charges what a failed one is known to have used.

**Verification boundary.** `LimitScopesTest`, `TurnLimitsTest`,
`ChildAgentLimitsTest`, `FailedAttemptBudgetTest`.

**Evidence level.** Tested; rests on: store compare-and-set.

**Outside the guarantee.** `withBudget`, a run scope's budget and a
middleware's own counters, which are in memory. The tokens of an answer
that came while the process stopped. A read that ran before a crash and
runs again counts once. A budget is checked between model calls, so the
call that crosses it completes.

### A limit over every run counts a call before it runs

**Guarantee.** For a tool declared with `limits = listOf(limitTotal(max,
key, amount))`, what the calls of every run with one key use and hold
together never passes `max` by a call that no person let go over it, in
any number of processes on one execution store. The amount is held in
the change that records the start of the call's step, before the handler
runs. The change that records its end moves the amount to used or gives
it back, once, whoever records it. A call without a recorded end keeps
its amount held.

**Enforcement boundary.** `kait-store-jdbc`,
[`JdbcExecutionStore.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-store-jdbc/src/main/kotlin/dev/ryvn/kait/store/jdbc/JdbcExecutionStore.kt):
`hold()` adds the amount where it fits, in the transaction that inserts
the started step, and `settle()` ends it in the transaction of the
step's end; `kait-core`,
[`StoredLimits.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/StoredLimits.kt):
`asIntent()` writes what the call counts into the step's intent, and
[`InMemoryExecutionStore.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/InMemoryExecutionStore.kt)
holds and settles it under the store's lock.

**Verification boundary.** `StoredLimitTest`, `SqliteStoredLimitTest`,
`PostgresStoredLimitTest`, `TwoVersionTest`.

**Evidence level.** Tested; rests on: store compare-and-set.

**Outside the guarantee.** What `amount` returns and which `key` it
counts under. A call a person approved over the limit. A write its
handler reported as failed though it took effect. A process of
0.2.0-alpha.2 on the same store: its agents do not count, and a step it
ends stays held. Totals changed with SQL. Tokens: `budgetMiddleware` with
a `key` counts after the model answered and holds nothing.

### An approval authorises one operation once, for exact arguments

**Guarantee.** An approval lets one call run, at most once: the call
of the run, step, tool and canonical arguments it was given for, with
the same principal, tenant and domain version, before its expiry on
the execution store's time, and only when the approver rule accepts
the person who decided it. A tool declared with `requireApproval`
always has a rule; `callAfterApproval` without one accepts any decider
but the requesting principal.

**Enforcement boundary.** `kait-core`,
[`ApprovalCalls.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/ApprovalCalls.kt):
`decide()` reads the approval and asks for a new one when the binding
differs, `start()` checks the approval again at the store's time and
the approver rule through `accepts()`, then records the step's start
from the version it loaded, where the tool's handler is called, after
every `wrapToolCall` middleware. `kait-api`,
[`ExecutionStore.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-api/src/main/kotlin/dev/ryvn/kait/ExecutionStore.kt):
`permits()` compares the whole binding and the expiry, `decideApproval()`
asks the approver rule before it decides, and `startStep()` is a
compare-and-set on the run's version.

**Verification boundary.** `ApprovalCallTest`,
`ApprovalExecutingAtHandlerTest`, `ApprovalStoreClockTest`,
`ApproverRuleTest`, `SelfApprovalTest`, `TurnApprovalTest`,
`TurnApproverTest`, `ApprovalAndBudgetContractTest`, `ExecutionStoreContract`,
`SqliteApprovalResumeTest`, `PostgresApprovalResumeTest`.

**Evidence level.** Tested; rests on: store compare-and-set, store
clock, authenticated principal.

**Outside the guarantee.** Who the approver is: the decider's name
comes from the application, and so does the rule: one that accepts
everyone lets the requester approve. A decision recorded with the
store's `decideApproval` without a rule is checked only when the call
starts. An approval that expires in the moment between the last check of
its expiry and the start of the step: `start()` asks the approver rule,
reads the store's time and then starts the step in a second store call,
which does not look at the expiry, so the call still runs. A step the
model calls again with the same arguments under a new call is a new
operation and needs its own approval. A tool's own transient retries of the one approved call run
under that approval with the same key.

### An approval with changed arguments permits only those arguments

**Guarantee.** When an approver approves a call with changed
arguments, the approval permits the call with exactly those arguments,
never the model's, and only for a tool declared editable: the tool
must be declared with `requireApproval(..., editable = true)` and the
arguments must decode as its input before the decision is recorded;
the call runs with them, under its idempotency key computed from them,
only if they keep the principal, tenant and domain version the
approval was requested for; and a resume after the changed call
started runs neither it nor the model's call.

**Enforcement boundary.** `kait-core`,
[`TurnApprovals.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/TurnApprovals.kt):
`decide()` refuses a tool not declared editable and arguments that do
not decode (`requireEditable()`);
[`TurnTools.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/TurnTools.kt):
`approvalCall()` runs the changed call;
[`ApprovalCalls.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/ApprovalCalls.kt):
`decide()` refuses an edit for a tool no longer editable or one whose
derived binding differs. `kait-api`,
[`Agent.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-api/src/main/kotlin/dev/ryvn/kait/Agent.kt):
`Agent.inputError()` decodes the changed arguments;
[`ExecutionStore.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-api/src/main/kotlin/dev/ryvn/kait/ExecutionStore.kt):
`ApprovalRecord.permits()` compares `approvedBinding`, the requested
binding with the changed arguments' hash. The stores'
`approveWithArguments()` record the arguments with the decision in one
compare-and-set on the pending approval.

**Verification boundary.** `TurnApprovalEditTest`,
`ApprovalAndBudgetContractTest`, `ExecutionStoreContract` (in-memory,
SQLite and PostgreSQL), `TurnApproverRoutesTest`,
`ToolOperationTransitionTest`.

**Evidence level.** Tested; rests on: store compare-and-set,
authenticated principal.

**Outside the guarantee.** Whether the change is what the approver
meant: Kait checks the arguments' shape, not their sense, and the
tool's `allow` check runs on them where the call runs. A tool whose
principal, tenant or domain version does not depend on a field can
have that field changed freely. The model reads a note with the changed
arguments, which so reach the model provider; the note says that an
approver changed them, not who. `callAfterApproval` never runs changed
arguments.

### The expiry sweep finishes only turns that can run no write

**Guarantee.** `finishExpiredTurns(grace)` finishes a turn only when
it waits for a person, none of its calls has a start without an
outcome, and every approval of it expired more than `grace` before
the store's time; it finishes it at the version it read, so a turn a
resume moved meanwhile is left, and each turn is finished once
however many processes sweep. A finished turn never starts a write.

**Enforcement boundary.** `kait-core`,
[`ExpiredTurns.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/ExpiredTurns.kt):
`finishExpiredTurns()` and `finishIfExpired()`, which read candidates
from the store's approval listing and save the run finished at the
version they loaded. `kait-api`,
[`ExecutionStore.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-api/src/main/kotlin/dev/ryvn/kait/ExecutionStore.kt):
`listApprovals()` and `saveRun()`, a compare-and-set on the run's
version; the stores refuse every later step start, approval and
decision on a finished run (`RunFinished`).

**Verification boundary.** `ExpiredTurnSweepTest`,
`DefaultApprovalListingTest`, `ExecutionStoreContract` (listing, on
in-memory, SQLite and PostgreSQL), `SqliteTurnResumeTest`,
`PostgresTurnResumeTest` (two processes sweeping at once).

**Evidence level.** Tested; rests on: store compare-and-set, store
clock.

**Outside the guarantee.** Whether the application calls it: Kait
runs no thread or timer. A turn being resumed, one with an unknown
outcome and a run that is not a turn are never finished here, and a
turn finished here gives the person no answer: a later `resume` gets
`RunFinished`. The listing is ordered and paged by the store; a store
that does not override `listApprovals` reads every unfinished run.

### An approval reference names one approval and reveals nothing

**Guarantee.** The reference the in-memory and JDBC stores issue for
an approval is 32 random bytes from a secure source, base64url, that
the store maps to that one approval: it contains no run id, step, tool
name, principal, tenant, approval id or arguments. On the `kaitTurns`
approver routes a reference the store did not issue, another store's,
and one whose turn belongs to another tenant answer the same 404
before the approver rule is asked, and a decision posted with it
decides only the approval it names.

**Enforcement boundary.** `kait-core`,
[`InMemoryExecutionStore.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/InMemoryExecutionStore.kt):
`newReference()`, `approvalReference()`, `approvalByReference()`.
`kait-store-jdbc`,
[`JdbcExecutionStore.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-store-jdbc/src/main/kotlin/dev/ryvn/kait/store/jdbc/JdbcExecutionStore.kt):
`newReference()`, `requestApproval()` and `migrateSchema()`, which
write it under a unique index, and `approvalByReference()`.
`kait-ktor`,
[`KaitTurnRoutes.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-ktor/src/main/kotlin/dev/ryvn/kait/ktor/KaitTurnRoutes.kt):
`approvalOf()`, which resolves it and checks the tenant.

**Verification boundary.** `ExecutionStoreContract` (in-memory, SQLite
and PostgreSQL), `TurnApprovalReferenceTest`,
`TurnApproverRoutesTest`, `JdbcExecutionStoreContract` (references
filled by the migration).

**Evidence level.** Tested; rests on: authenticated principal.

**Outside the guarantee.** Who holds the reference: it is a handle,
not a permission, and the approver rule decides what its holder may
see and decide. A store that does not override `approvalReference`
issues none, and its turns cannot be decided on the approver routes.
The reference does not expire on its own; the approval it names does.

### No two operations share an operation id, child scopes excepted

**Guarantee.** Two different tool operations of one run scope (calls
of different steps or indexes, approval steps, or calls without an
operation id), and operations of runs with different run ids, never get
the same operation id, and so never share the idempotency key a
`WriteRepeat.NewWrite` write derives from it. Child scopes are the
exception: they use the ids of the scope that opened them.

**Enforcement boundary.** `kait-core`,
[`OperationId.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/OperationId.kt):
`OperationId` joins fields with `:` and `@`, and `part()` writes `%`,
`:` and `@` inside every run id, step id and call id as `%25`, `%3A`
and `%40`.
[`OperationId.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/OperationId.kt):
`operationIdFor()` is the one place a loop call gets its id.

**Verification boundary.** `OperationIdEncodingTest`,
`OperationIdentityTest`, `OperationIdCompatibilityTest`,
`ResumedOperationIdTest`, `Alpha1AuditOperationIdentityTest`.

**Evidence level.** Tested.

**Outside the guarantee.** Child scopes of one run scope share the
run's ids, so two child scopes that name the same step and index get
one key. So do two runs the application starts under one run id. A key
function's key is passed on unchanged, and its
uniqueness is the application's. A key built under 0.1.0-alpha.1 from
an id that contains `%`, `:` or `@` differs from the key built now.

### A write whose step was recorded as completed is not run again

**Guarantee.** Once the store records a write of a turn, of
`callAfterApproval` or of a `durableStep` as completed or failed, a
resumed run in any process on the same store reads that result back and
never runs the write again.

**Enforcement boundary.** `kait-core`,
[`ApprovalCalls.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/ApprovalCalls.kt):
`turnWrite()` and `settle()` read a step's record before anything
runs, and `replay()` returns it.
[`DurableRunState.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/DurableRunState.kt):
`durableStep()` does the same for a block, and `loadOrCreate()`
answers a run that disappeared after this scope read it (finished and
evicted, or deleted) with `RunNotFound` instead of creating it again
without its step records.
[`TurnSteps.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/TurnSteps.kt):
`TurnSteps.run()`, which `turnStep` calls, finds the run of its turn by
an id made of the scope's run id, the step's id and its version, so a
later entry goes on with that turn and its recorded writes. `kait-api`,
[`ExecutionStore.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-api/src/main/kotlin/dev/ryvn/kait/ExecutionStore.kt):
`startStep()` refuses a step that already has a record.

**Verification boundary.** `TurnApprovalTest`, `DurableStepTest`,
`ApprovalCallTest`, `EvictedRunResumeTest`, `SqliteTurnResumeTest`,
`PostgresTurnResumeTest`, `JdbcApprovalResumeTest`,
`SqliteTwoProcessTest`, `PostgresTwoProcessTest`,
`InMemoryTurnStepTest`, `SqliteTurnStepTest`, `PostgresTurnStepTest`,
`InMemoryPlanThatWritesTest`, `SqlitePlanThatWritesTest`,
`PostgresPlanThatWritesTest`, `ExecutionStoreContract`.

**Evidence level.** Tested; rests on: store compare-and-set. Two
processes were tested for `durableStep` and for one plan with
`turnStep`; other turns and `callAfterApproval`
were tested with fresh agents and stores in one process.

**Outside the guarantee.** The block of a `readStep` runs again until its
end is recorded; a write tool in it is refused with KAIT-E146
([read steps](https://ryvn-dev.github.io/kait/durable-steps/index.md#read-steps)). `invoke` and `stream` keep no step
records, and neither does a plain write tool called in a run scope: a
process that dies after such a write and runs again runs it again
(`SqliteTwoProcessTest` pins this as current behaviour). A run whose rows were deleted
with SQL while no scope held it is a new run to the next `start`, and
the JDBC store numbers it from 1 again (see
[Trusted boundaries](#trusted-boundaries)).

### An unknown outcome is never run again automatically

**Guarantee.** A write whose start was recorded and whose end was
not, or whose handler may have taken effect before it failed, ends
`Unknown` (`StepOutcomeUnknown`, KAIT-E123). So does a write whose
handler was still running when a `wrapToolCall` middleware returned or
threw, and one whose handler ran another write that ended `Unknown`, or
that landed before the handler failed. A write whose handler ended, but
whose end the store did not take, is `Unknown` as well: its
`ToolFinished` event and the listener say so, the message of a run
`timeout` that expired names it, and the call fails instead of
returning its result. The end of a write with a step of its own is kept
in that step: a store that takes the step and then refuses the run
record's copy of it stops the run, and the write keeps its known
outcome. A `durableStep` whose block
failed without saying that nothing took effect, or that ran an inner
durable step with no recorded end, stays started. Once the outcome is
`Unknown`, Kait never runs that operation again on its own: no resume,
retry or second process runs it. A store failure while the start is
recorded counts the same way: unless the store refused the start, the
write is `Unknown`, although its handler never ran. A turn of `start`,
`resume` or `streamTurn` also does not send a new call of a write tool
while an earlier request for it is open: one of an earlier model step
of the same run with the same arguments or the same key of the tool's
own key function, or one of another run that is not finished with the
same such key. The model reads that the earlier request is being
checked.

**Enforcement boundary.** `kait-core`,
[`Settlement.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/Settlement.kt):
`settle()` and `handlerThrewOutcome()` decide when a write's failure is
unknown.
[`ToolOperation.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/ToolOperation.kt):
`transition()` has no move out of `Unknown`.
[`ApprovalCalls.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/ApprovalCalls.kt):
`startedConflict()` answers a started step with no end.
[`UnsettledRequests.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/UnsettledRequests.kt):
`unsettledRequest()` looks for an open earlier request right before a
turn records the start of a write.
[`ToolAttempts.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/ToolAttempts.kt):
`executeWithRetry()` stops at an unknown outcome the handler reports,
and once a middleware left the handler running.
[`ToolPipeline.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/ToolPipeline.kt):
`leftRunning()` ends a call whose middleware left its handler running,
`store()` stores a call's end, in its step before the run's record, and
`finish()` tells everyone only after that.
[`EffectWatch.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/EffectWatch.kt):
`EffectWatch` sees the writes and durable steps that run inside a
handler or a block.
[`DurableRunState.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/DurableRunState.kt):
`blockFailed()` records a block's failure only when `definiteFailure()`
finds an exception that says nothing took effect, and `leftStarted()`
reads back an inner step whose start failed.
[`StoreRecording.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/StoreRecording.kt):
`recordOutcome()` repeats the record of an outcome, never the work,
when the store throws `StoreConnectionException`, and says so when no
try got through.
`kait-api`,
[`ExecutionStore.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-api/src/main/kotlin/dev/ryvn/kait/ExecutionStore.kt):
`startStep()` refuses a step that was already started.

**Verification boundary.** `UnknownWriteOutcomeTest`,
`UnknownToolOutcomeTest`, `DurableStepUnknownWriteTest`,
`DurableStepFailureTest`, `DurableStepRetryTest`, `DurableStepTest`,
`ApprovalCallTest`, `ApprovalLeaseTest`, `ToolOperationTransitionTest`,
`StoreChangeOnceTest`, `LeftBehindWriteTest`,
`WriteThatRunsAnAgentTest`, `InnerStepLeftStartedTest`,
`CancelledBeforeRecordTest`, `ListenerCutOffToolTest`,
`SqliteConnectionLossTest`, `PostgresConnectionLossTest`,
`InMemoryRecordedWritesTest`, `SqliteRecordedWritesTest`,
`PostgresRecordedWritesTest`, `RepeatAfterUnknownTest`,
`McpRepeatAfterUnknownTest`, `SqliteRepeatAfterUnknownTest`,
`PostgresRepeatAfterUnknownTest`.

**Evidence level.** Tested; rests on: store compare-and-set, idempotent
downstream.

**Outside the guarantee.** The attempts before the outcome is
`Unknown`: a tool's declared transient retry policy
retries a keyed write inside one call, with the same key, after an
attempt that may have landed, and the call then ends `Unknown`; the
key is what keeps that safe, if the system it calls drops a repeated
one. A `durableStep` given `ToolRetryPolicy.Transient` runs its block
again in the same way, inside one recorded start, and the block's own
key is what keeps that safe. The model calling the tool again is a
new operation, and it is sent beside an open one in `invoke` and
`stream`, when a person approved it, when two turns start the same
write at the same moment, when one reply holds the same call twice,
under `WriteRepeat.NewWrite` with other arguments or in another run, and
in another run when the store does not find runs by a key (KAIT-E245).
Reconciling an unknown outcome is the application's. A write of a run
scope outside any step whose lost end is reported
`Completed` ([limitations](https://ryvn-dev.github.io/kait/limitations/index.md#tools-and-concurrency)). A
call after approval whose start the store took before it refused the
run's status ends `Failed`, though its step stays started and is not run
again ([limitations](https://ryvn-dev.github.io/kait/limitations/index.md#unknown-outcomes-and-owners)).

### A turn does not end while a write of it has no known outcome

**Guarantee.** While a step of a turn's own run is recorded as started
without an end, `start` and `resume` do not return `Turn.Completed` and
do not finish the run: they throw KAIT-E126 (`StepOutcomeUnknown`) naming
the step, with the failure the turn would have ended with, if any, as
suppressed. The run stays open, so `reconcileCompleted` or
`reconcileFailed` can record what the write did. Until then a `resume`
over such a step of an earlier model step is refused before a model or
a tool is asked, and after it the model reads what was recorded in place
of the unknown result. A child agent's run
stays open the same way, and the turn that called it with it.
The process that made the call gets this at once, not at the end of the
call's lease: the call may still be in flight, so a "not found" from
where it was sent is not yet an answer
([durable steps](https://ryvn-dev.github.io/kait/durable-steps/index.md#when-the-other-system-has-no-record-of-it)).
The exception's `startedHere` is true then, and its `leaseUntil` is the
end of that lease.

**Enforcement boundary.** `kait-core`,
[`Turns.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/Turns.kt):
`settledEnd()` reads the run's started steps before its history is saved
or an `afterAgent` hook is told how it ended, and `finish()` is the only
save that finishes a turn: a compare-and-set from the version this
process last saw, refused once another process changed the run;
[`TurnChecks.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/TurnChecks.kt):
`requireEarlierStepsEnded()` reads the steps before a resume goes on,
and `withRecordedEnds()` gives the model the recorded end of a write;
[`FinishRun.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/FinishRun.kt):
`finishRun()` refuses a run with a started step.

**Verification boundary.** `UnsettledTurnTest`, `TurnStoreFailureTest`,
`ResumeOverOpenStepTest`, `ChildAgentFailureTest`, `FinishRunTest`,
`UnknownOutcomeSignalTest`.

**Evidence level.** Tested; rests on: store compare-and-set.

**Outside the guarantee.** The answer the model gave over the unknown
write: it is neither returned nor saved, and the resume after the write
is reconciled asks the model again. An unknown result, or a history,
that a hook changed, in the cases on
[limitations](https://ryvn-dev.github.io/kait/limitations/index.md#tools-and-concurrency). A run that
`finishRun(runId, evenWithStartedSteps = true)` ended anyway: a turn
that called such a child reads that its write's outcome is unknown, and
can complete. A `runScope`, which never finishes its run itself.

### At most one process starts a call

**Guarantee.** Of two processes or agents that resume one run and both
find a call ready to run, at most one records its start and runs it;
the other gets a conflict or the recorded result.

**Enforcement boundary.** `kait-api`,
[`ExecutionStore.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-api/src/main/kotlin/dev/ryvn/kait/ExecutionStore.kt):
`startStep()` succeeds only from the run's current version.
`kait-core`,
[`InMemoryExecutionStore.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/InMemoryExecutionStore.kt)
and `kait-store-jdbc`,
[`JdbcExecutionStore.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-store-jdbc/src/main/kotlin/dev/ryvn/kait/store/jdbc/JdbcExecutionStore.kt):
`startStep()` implements that compare-and-set, and the in-memory
`saveRun()` takes versions from one counter of the whole store, so a
run created again under an evicted run's id never matches a version
the evicted run had.
[`ApprovalCalls.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/ApprovalCalls.kt):
`start()` and `turnWrite()` record the start before the handler
runs.

**Verification boundary.** `ApprovalCallTest`, `TurnApprovalTest`,
`ApprovalLeaseTest`, `EvictedRunResumeTest`, `SqliteTwoProcessTest`,
`PostgresTwoProcessTest`, `ExecutionStoreContract`,
`InMemoryExecutionStoreContractTest`.

**Evidence level.** Tested; rests on: store compare-and-set. It was
tested on the built-in stores: `InMemoryExecutionStore`, and
`JdbcExecutionStore` on SQLite and PostgreSQL.

**Outside the guarantee.** An execution store of your own must keep
the compare-and-set; `ExecutionStoreContract` is the test kit for it.
Writes of `invoke` and `stream`, which are not recorded. The JDBC
execution store numbers a run whose rows were deleted with SQL from 1
again, so a writer still holding a version of the deleted run can
match the new one when that is not leased (`JdbcExecutionStoreContract`
pins this as current behaviour); a change of a leased run, as every new
turn on this store is, also needs its live lease. Delete runs only when
no process holds them.

### A leased run's started step is never entered again

**Guarantee.** Under a run lease one worker at a time holds the run,
and no worker enters the block of a durable step that an earlier
lease left started.

**Enforcement boundary.** `kait-core`,
[`InMemoryExecutionStore.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/InMemoryExecutionStore.kt),
and `kait-store-jdbc`,
[`JdbcExecutionStore.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-store-jdbc/src/main/kotlin/dev/ryvn/kait/store/jdbc/JdbcExecutionStore.kt):
`withRunLease()` grants a lease only while no other is live and
numbers it one higher, every change to a leased run checks the lease
before anything else, a step records the number of the lease it was
started under, and `startStep()` refuses a step that is already there.
[`DurableRunState.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/DurableRunState.kt):
`durableStep()` checks the lease after it records the start and before
it enters the block or returns a recorded result, and `runStarted()`
records no failure once the lease is lost.

**Verification boundary.** `InMemoryRunLeasesTest`,
`SqliteRunLeasesTest`, `PostgresRunLeasesTest`, `DurableStepLeaseTest`,
`SqliteTwoProcessTest`, `PostgresTwoProcessTest`.

**Evidence level.** Tested; rests on: store compare-and-set, store
clock. The design is also checked with TLC within
stated bounds ([Verification](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/verification/README.md)).

**Outside the guarantee.** Runs created outside any lease, which keep
the behaviour above. An effect a block sent before its lease ended may
still land after another worker took over; the later lease reports the
step unknown instead of running it. An effect no store write guards,
unless the block calls `checkRunLease()` first. The worker's watchdog
assumes clocks that run at the same rate as the database's.

### The owner holds a lease while it runs a call

**Guarantee.** A started call names its owner and a lease end on the
store's time; while the lease is live another process that resumes
the run and reads the started call gets `StepRunning` and does not run
the call, and only after the lease ended does it get
`StepOutcomeUnknown`. A resumer that read the run before the start
was recorded, and so raced it, gets `StaleVersion` instead, and does
not run the call either. The process that made the call does not wait
for the lease: its own turn throws `StepOutcomeUnknown` at once when it
would end over the call
([above](#a-turn-does-not-end-while-a-write-of-it-has-no-known-outcome)).

**Enforcement boundary.** `kait-core`,
[`ApprovalCalls.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/ApprovalCalls.kt):
`start()` and `turnWrite()` write `owner` and `leaseUntil` into
the step's intent, `leaseFrom()` refuses to call the handler when the
lease is already over, and `startedConflict()` tells `StepRunning`
from `StepOutcomeUnknown`.

**Verification boundary.** `ApprovalLeaseTest`, `TurnApprovalTest`,
`ApprovalCallTest`, `SqliteLiveOwnerReconcileTest`,
`PostgresLiveOwnerReconcileTest`.

**Evidence level.** Tested; rests on: store compare-and-set, store
clock.

**Outside the guarantee.** The lease bounds the owner, not the call it
sent, which may still be in flight when `StepOutcomeUnknown` is
thrown. The runtime enforces the lease. The store checks one thing, and
only in a leased run: it refuses to record the call as failed from a
later lease before this one ended. In any other run a reconciler that
writes a step record by hand can end a step its live owner is still
running. A step started by 0.1.0-alpha.1 has
no lease and is unknown at once.

### The lease is the handler's deadline

**Guarantee.** The owner runs a recorded call's handler, retries
included, under its lease: a handler that suspends is cancelled when
the lease ends, and a handler still running at the lease end ends the
call `Unknown` whatever it then returns or throws, never `Completed`,
never `Failed` and never retried.

**Enforcement boundary.** `kait-core`,
[`ToolAttempts.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/ToolAttempts.kt):
`withinLease()` bounds the handler by the lease read when the call
started and, after the handler returned or threw, answers unknown when
the lease end has passed on this process's monotonic time or the
lease's deadline cut the handler off;
[`ApprovalCalls.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/ApprovalCalls.kt):
`leaseFrom()` marks that end before it reads the store's time; and
[`ApprovalCalls.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/ApprovalCalls.kt):
`approvalLease()` gives the default lease (the run timeout plus 30
seconds, 10 minutes and 30 seconds without one).

**Verification boundary.** `LeaseDeadlineTest`, `LeaseEndOutcomeTest`,
`ToolTimeoutUnderLeaseTest`.

**Evidence level.** Tested; rests on: store clock, cancellation stops
the effect. The record holds without the second: it is the effect after
the lease end that rests on it.

**Outside the guarantee.** Kait cannot stop a thread that blocks
without suspending, or what the tool's remote side does after
cancellation: such a handler runs on past the lease end, and its
effect may land after another process reported the call unknown (see
[Trusted boundaries](#trusted-boundaries)). A `toolTimeoutMiddleware`
shorter than the lease ends the call first, with its own outcome.

### Nothing new starts once a run is cancelled

**Guarantee.** Once a run is cancelled, by its caller or by its
`timeout`, it starts no other tool handler, handler retry, `onlyWhen`
rule of an approval, block of a read step or repeat of one, model request
or `before` or `after` model hook, also when the code that was running
blocked its thread and returned only after the cancellation; a write that
returned that way keeps its outcome, `Completed`, in the run's record and
its step.

**Enforcement boundary.** `kait-core`,
[`ToolPipeline.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/ToolPipeline.kt):
`execute()` checks for a cancellation before a call and again before
its handler;
[`ToolAttempts.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/ToolAttempts.kt):
`executeWithRetry()` before a retry;
[`ModelCaller.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/ModelCaller.kt):
`callModel()` before each provider attempt;
[`TurnTools.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/TurnTools.kt):
`unasked()` and `stillUnasked()` before each rule, and `explained()`
before each `because`;
[`RunLoop.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/RunLoop.kt):
`runLoop()` before each step, each hook and the save of the answer;
[`RunScopes.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/RunScopes.kt):
`scopeRun()` and `scopeModelCall()` before each hook and the scope's
block;
[`ReadSteps.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/ReadSteps.kt):
`requireOpen()` before the block of a read step and each repeat.
`kait-api`,
[`Ports.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-api/src/main/kotlin/dev/ryvn/kait/Ports.kt): the
ports of `asUnmanagedPort` before a handler or a model request.

**Verification boundary.** `BlockingCancelTest`,
`AgentLoopConformanceTest`, `PlanExecuteConformanceTest`,
`ReflectionConformanceTest`, `RawPortStrategyConformanceTest`.

**Evidence level.** Tested; rests on: cancellation stops the effect.
Only what was already running rests on it; nothing new starts either
way.

**Outside the guarantee.** What was running when the cancellation came,
calls that ran beside it included: a handler that blocks its thread
runs to its end, and a second effect inside that same handler is its
own to guard ([how to make it stoppable](https://ryvn-dev.github.io/kait/production/index.md#tool-timeouts-output-limits-and-write-checks)).
`afterAgent` hooks, listeners and the store calls that record how the
run ended still run. A write whose handler the cancellation stopped, or
that returned only after its `toolCallTimeout`, its own `timeout` or its
lease had ended, is recorded `Unknown`, not `Completed`.

### A recorded result is replayed only under its own binding

**Guarantee.** `callAfterApproval` hands a step's recorded result back
only to a call with the same binding as the approval that started it
(principal, tenant, domain version, tool and arguments). A turn hands
one back only to the call it was recorded for, with the same tool and
arguments. Any other call gets `ApprovalBindingMismatch`, no result,
and the tool does not run.

**Enforcement boundary.** `kait-core`,
[`ApprovalCalls.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/ApprovalCalls.kt):
`requireBinding()` runs before `replay()`, `recorded()` compares a
turn's call with the binding kept at the pause, and `turnWrite()`
compares the tool and arguments hash of a turn's plain write.

**Verification boundary.** `ApprovalReplayBindingTest`,
`DurableStepBindingTest`, `TurnStepBindingsTest`,
`TurnRecordedWriteTest`, `TurnResumeOrderTest`,
`Alpha1AuditApprovalReplayTest`.

**Evidence level.** Tested; rests on: authenticated principal.

**Outside the guarantee.** A record without an approval id, such as a
denial or one written by hand, is read by every call of the step. In a
turn, the principal, tenant and domain version the context gives now
are not compared with a recorded call's: the write already happened,
and it may itself have moved the domain version. Who may resume the
turn is its owner's check, so a turn started without an owner lets
anyone who has its run id have a recorded result read to the model.

### A paused turn resumes only with the same owner, tool shape and call binding

**Guarantee.** A paused turn cannot be resumed by another owner, under
a tool declaration that changed since the pause in its name, parameter
schema, whether it writes or whether it needs a person (or that no
longer has the `onlyWhen` that needed none for a call), under another
kind of checkpointer, over a conversation that moved on, or with a
call binding that changed while it waited; each is refused before any
decision is recorded or any tool runs. The declaration and the binding
are checked for the calls that have not started: a call with a result
or a step record is read back as recorded.

**Enforcement boundary.** `kait-core`,
[`TurnApprovals.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/TurnApprovals.kt):
`ownedRun()` answers another owner as a missing run (`RunNotFound`);
[`TurnChecks.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/TurnChecks.kt):
`requireSameTools()` and `requireSameHistory()` refuse a changed setup
(KAIT-E221) or a moved conversation (KAIT-E124), and
`requireSettledBindings()` refuses a changed binding
(`ApprovalBindingMismatch`);
[`TurnCalls.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/TurnCalls.kt):
`resumeTurn()` runs all of them first.

**Verification boundary.** `TurnOwnerTest`, `TurnChangedAgentTest`,
`TurnConversationTest`, `TurnStepBindingsTest`, `TurnDecisionsTest`,
`TurnResumeOrderTest`, `TurnNumberSpellingTest`.

**Evidence level.** Tested; rests on: store compare-and-set,
authenticated principal.

**Outside the guarantee.** The owner value itself comes from the
application, and a turn started without one has no owner check. A turn
whose calls are all recorded goes on under the setup of the agent that
resumes it: its next model call offers that agent's tools. A turn an
earlier build paused after it had rewritten a number of a call, `19.90`
as `19.9`, stays refused with `ApprovalBindingMismatch`, since the
approval names the first spelling; end it with `finishRun`. A
conversation kept by a checkpointer without
compare-and-set cannot be checked for having moved on. A turn that
stopped while it saved its conversation does resume when the
conversation holds exactly the turn's messages: that is read as its own
save, which had landed (`TurnRecoveryTest`, `FailedFinishTest`). Other changes
to a tool's declaration are not detected: its description, approver
rule, lease, `allow` check, `onlyWhen` condition, expiry or handler can
change between pause and resume, and the resumed turn uses the new
ones, except that a call already asked about keeps its answer.

### A resumed turn finds its child run and never repeats the child's write

**Guarantee.** A call of a [child agent](https://ryvn-dev.github.io/kait/guide/delegation/index.md) has one
child run. A resume after a stop between any two store writes finds that
run by the link the parent recorded before it started: it goes on in it,
or reads the answer it returned, and never runs again a write the child
recorded as started. It asks the parent's `allow` and `restrictTools`
rules again while the child has work it has not started. When they
refuse, the child's run and the runs below it are finished, and an
approval they waited for can no longer be decided. Once the end of the
refused call is recorded, no later resume runs the child, although the
rules would allow it by then. A process whose
lease on any run above the child ended cannot settle the child, and an
approval of the child is decided once, through the root run.

**Enforcement boundary.** `kait-core`,
[`ChildRuns.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/ChildRuns.kt):
`childRunId()` derives the child's id from the parent's run, step and
call, and `hasUnstartedWork()` says whether the gate is asked again;
[`ChildCalls.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/ChildCalls.kt):
`ChildAncestry` checks the lease of every run above before the child
saves its state, sends a model request or starts a tool's handler, and
`giveUp()` and `finishBelow()` finish the runs a refused call leaves;
[`Turns.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/Turns.kt):
the parent's state keeps the link, and the child's finished state keeps
its answer. Both states are saved with the store's compare-and-set,
and a lease is live or ended by the store's time.

**Verification boundary.** `ChildAgentTest`, `ChildAgentFailureTest`,
`ChildAgentApprovalTest`, `ChildAgentLimitsTest`,
`RevokedDelegationTest`, `EndedDelegationTest`,
`ChildUnsettledWritesTest`, and over SQLite and
PostgreSQL `JdbcChildAgentTest`. The design has a TLA+ model
([ChildRun.tla](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/verification/tla/ChildRun.tla)) checked within
stated bounds; the model is not tied to this code.

**Evidence level.** Tested; rests on: store compare-and-set, store
clock.

**Outside the guarantee.** The check of the runs above is not one step
with the child's write: a parent that loses its lease right after it can
still see that one write land, once, in the child's run. A child that
had started a write and stopped at a later model call goes on without
the parent's `allow` being asked again, and can start further writes. A
refused child stays open, and its turn with it, in the cases on
[limitations](https://ryvn-dev.github.io/kait/limitations/index.md#tools-and-concurrency). A child whose
run was deleted is not started again, and the turn cannot be resumed.
What a child's tool does outside Kait is as for any write.

## Errors and HTTP

### The JSON and SSE routes never say retryable after a write ran

**Guarantee.** A failure of a `kaitAgent` JSON or SSE request after
a write tool's handler ran in that request, and the failure a
`kaitRuns` observer gets of a run that called a write's handler, keeps
its status, type and code, says a write already ran, and has
`retryable: false`.

**Enforcement boundary.** `kait-api`,
[`Ports.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-api/src/main/kotlin/dev/ryvn/kait/Ports.kt):
`WriteCallRecorder` is told each time a write's handler is about to
run;
[`RunRegistry.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-api/src/main/kotlin/dev/ryvn/kait/RunRegistry.kt):
each registered run records its writes and tells them to the
`WriteCallRecorder` of an observer before that observer gets the
run's failure. `kait-ktor`,
[`KaitRoutes.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-ktor/src/main/kotlin/dev/ryvn/kait/ktor/KaitRoutes.kt):
`WritesInRequest` installs one per request and `kaitHttpError()` with
`afterWrite` clears `retryable` and adds the note.

**Verification boundary.** `RetryableAfterWriteTest`,
`Alpha1AuditRetryableAfterWriteTest`, `KtorErrorTableTest`,
`RunObservationTest`.

**Evidence level.** Tested.

**Outside the guarantee.** Routes of your own: call
`kaitHttpError(error, afterWrite)` under a `WriteCallRecorder`. A
failure before any write, or after only read tools, stays retryable
when its error is. A run a `RunRegistry` forgot is not observable at
all.

### The turn routes never say retryable after a write ran

**Guarantee.** A failure of a `kaitTurns` start or resume request
after a write's handler ran in that request has `retryable: false`,
and says a write ran. So does every failure of a start request, whose
run then exists, and every failure that finished the turn; a failure
that kept the turn says to resume it.

**Enforcement boundary.** `kait-ktor`,
[`KaitTurnRoutes.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-ktor/src/main/kotlin/dev/ryvn/kait/ktor/KaitTurnRoutes.kt):
`turnHttpError()` with the `afterWrite` that a `WritesInRequest` of
the request reports, and the start route's `onStart`. `kait-api`,
[`FailureRules.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-api/src/main/kotlin/dev/ryvn/kait/FailureRules.kt):
`keepsTurn()`, the one rule that the runtime and the routes both ask.

**Verification boundary.** `TurnRoutesRetryableTest`, `TurnRoutesTest`,
`FailurePolicyParityTest`.

**Evidence level.** Tested.

**Outside the guarantee.** The same as for the JSON and SSE routes.
An agent of your own that keeps a turn for other failures than
`keepsTurn()` says is outside it.

### A timeout is reported by the bound that owns it

**Guarantee.** KAIT-E103 is reported only by the timeout that
expired: the run's own `timeout`, a run scope's deadline, or a
`withDeadline` block. A caller's own `withTimeout` passes through
unchanged, a tool's own is that tool's failure, and one inside a hook,
a middleware, an `allow` check or a store call fails the run with an
ordinary exception whose cause is the timeout; none is reported as the
run's timeout. When the run's own `timeout` has expired as well by the
time such a block ends, the caller gets KAIT-E103, whichever limit ended
first.

**Enforcement boundary.** `kait-core`,
[`RunDeadline.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/RunDeadline.kt):
`RunTimeout` with `bound()` and `expired()`, and `RunDeadline` with
`timedOut()` and `nestedRun()`. `kait-api`,
[`RunScope.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-api/src/main/kotlin/dev/ryvn/kait/RunScope.kt):
`withDeadline()` turns only its own expiry into KAIT-E103.

**Verification boundary.** `DeadlineOwnershipTest`, `RunDeadlineTest`,
`CallbackTimeoutTest`, `WhoCancelledTest`, `ListenerTimeoutTest`,
`Alpha1AuditDeadlineOwnershipTest`.

**Evidence level.** Tested.

**Outside the guarantee.** A strategy or hook that catches a
`TimeoutCancellationException` and throws something else.

## Stores and history

### In-memory conversation store versions are never reused

**Guarantee.** `InMemoryConversationStore` and `InMemoryCheckpointer`
never hand out a version twice, so a writer holding a version of a
conversation that was evicted or cleared and then created again gets
KAIT-E124 instead of overwriting it.

**Enforcement boundary.** `kait-core`,
[`InMemoryHistory.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/InMemoryHistory.kt):
one counter per store in `put()`, used by `compareAndSet()`.

**Verification boundary.** `InMemoryConversationStoreTest`,
`InMemoryCheckpointerEvictionTest`,
`InMemoryConversationStoreContractTest`,
`Alpha1AuditConversationStoreTest`.

**Evidence level.** Tested.

**Outside the guarantee.** The JDBC conversation store has its own
entry below; the JDBC execution store does not keep run versions after
a SQL delete (see [Trusted boundaries](#trusted-boundaries)). `InMemoryExecutionStore`
also takes run versions from one counter of the whole store, so a run
created again after its finished run was evicted gets none of the
evicted run's versions (`EvictedRunResumeTest`).

### JDBC conversation versions survive SQL deletion

**Guarantee.** `JdbcConversationStore` never hands out a version twice
for one conversation id, also after the conversation's row is deleted,
by `deleteConversation` or with SQL: a conversation created again continues from its last version,
so a writer holding a version from before the delete gets KAIT-E124
instead of overwriting the new conversation, and a save that fails or
is cut before its commit leaves no version behind.

**Enforcement boundary.** `kait-store-jdbc`,
[`JdbcConversationStore.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-store-jdbc/src/main/kotlin/dev/ryvn/kait/store/jdbc/JdbcConversationStore.kt):
`allocate()` takes the conversation's row in the high-water table
(`FOR UPDATE` on PostgreSQL, the write lock on SQLite), compares the
stored version and raises the row in the transaction of `save()`;
`createSchema()` and `migrateSchema()` refuse tables without it.

**Verification boundary.** `SqliteConversationVersionsTest` and
`PostgresConversationVersionsTest`: a delete and a new creation, two
creators after a delete, a delete committed inside a save and after
it, a cut before every statement and the commit, the move from
version 1 tables with a cut before each write, refused tables,
cancellation and contention. `PostgresConversationStoreContractTest`,
`PostgresRepeatableReadConversationStoreContractTest` and
`PostgresSerializableConversationStoreContractTest` run the store
contract on the same save at three isolation levels.

**Evidence level.** Tested; rests on: store compare-and-set.

**Outside the guarantee.** Changes to the high-water table outside the
store (rows deleted or lowered, the conversation table restored without
it), conversation rows inserted with SQL, and versions loaded from
version 1 tables before `migrateSchema()` (see
[Moving version 1 tables](https://ryvn-dev.github.io/kait/stores/index.md#moving-version-1-tables)).

### Direct checkpointer writers cannot overwrite each other

**Guarantee.** Two coroutines that loaded the same version of a
conversation through `ConversationStoreCheckpointer`, outside a run,
cannot both save: the second gets KAIT-E124, and a save from a
coroutine that did not load expects no stored conversation.

**Enforcement boundary.** `kait-core`,
[`ConversationStoreCheckpointer.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/ConversationStoreCheckpointer.kt):
`load()` and `save()` remember the version per writer through
`writerKey()` and `remember()`, and the store's compare-and-set refuses
the second save.

**Verification boundary.** `ConversationStoreCheckpointerTest`,
`CheckpointerContractTest`, `Alpha1AuditCheckpointerWritersTest`.

**Evidence level.** Tested; rests on: store compare-and-set.

**Outside the guarantee.** A load and save in different coroutines on
purpose: pass the version through the `store` yourself.

### Reask keeps history order

**Guarantee.** A rejected answer and its `reask` feedback stay where
they were given in what the model is sent, before every message that
came after them, even when a `beforeModel` hook returns copies of the
messages.

**Enforcement boundary.** `kait-core`,
[`AfterModelTurn.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/AfterModelTurn.kt):
`positionBefore()` and `visibleAfter()` find where the rejected turn
goes back in the list the hook returned.

**Verification boundary.** `ReaskHistoryTest`, `ReaskTest`,
`Alpha1AuditReaskOrderTest`.

**Evidence level.** Tested.

**Outside the guarantee.** A hook that removes or reorders the
messages it got: the rejected turn goes back relative to what is
left.

## Trusted boundaries

Kait relies on these and does not check them.

- **Kait authenticates nobody.** The turn's owner
  (`TurnOwner(principal, tenant)`), a decision's `by`, the decider of
  `decideAsApprover`, and the tenant of the turn routes all come from
  the application: from its authenticated session, the Ktor plugin's
  `principalId` and `tenantOf`. Whoever can set those values can act as
  that person.
- **Same-process code can bypass the gate.** A class that subclasses
  `Agent` can call the protected `admitApproved` and `admitUnasked`,
  and Java code can call Kotlin `internal` members, such as the runtime's admission of a
  `NeedsApproval`, by their compiled names. Kait does not defend against
  code that runs in its own process.
- **A tool's remote side may outlive cancellation.** Kait cancels a
  handler at its lease end and reports the outcome unknown, but cannot
  stop what the tool started outside the process, or a handler that
  blocks its thread without suspending. For such a tool, unknown means
  "may still land": make cancellation stop the effect, or reconcile by
  the idempotency key.
- **SQLite store time is the host clock.** `JdbcExecutionStore` without
  a `clock` reads PostgreSQL's `CURRENT_TIMESTAMP`, so processes over
  one server agree on expiry and leases; on SQLite it reads the clock
  of the host running the process, so approval expiry and leases there
  are only as right as that clock.
- **The JDBC conversation store trusts its high-water table.**
  `JdbcConversationStore` keeps conversation versions after a SQL
  delete through `<tableName>_hwm`. Deleting or lowering its rows,
  restoring the conversation table without it, or inserting
  conversation rows with SQL can bring an old version back; a row that
  no longer matches its conversation is refused with KAIT-E227, but
  one lowered together with its conversation is not noticed.
- **The JDBC execution store reuses run versions after a SQL delete.**
  `JdbcExecutionStore` numbers a run from 1 again when its rows were
  deleted, with SQL or by `deleteFinishedRuns`, and the run is saved
  again. A scope that already read the run gets `RunNotFound` instead of
  creating it again, but a writer that never reads it again can match a
  version of the new run
  (`JdbcExecutionStoreContract` pins this as current behaviour); not
  reusing them would need a schema change. Delete runs only when no
  process holds them.
- **Cross-tenant approval is refused, not supported.** On the
  `kaitTurns` routes a decider whose tenant differs from the turn's
  gets the same 404 as for a missing turn, before the approver rule is
  asked (`TurnApproverRoutesTest`). Through `decideAsApprover` called
  directly, the approver rule is the only check, so a rule of your own
  must refuse other tenants.
- **An `approvalRef` is a handle, not a permission.** It is the
  store's random reference for one approval and reveals nothing about
  the turn, but whoever holds it can ask for that approval: the
  approver rule and the tenant check are what refuse them, so hand it
  only to people who should decide, over a channel the application
  trusts (`TurnApproverRoutesTest`, `TurnApprovalReferenceTest`,
  `ExecutionStoreContract`).

## Seven defects found in 0.1.0-alpha.1 and what changed

Found in 0.1.0-alpha.1; 0.2.0-alpha.2 is the first version on Maven
Central with the fixes. The first test named under each one reproduced
the failing case before the fix and passes after it; the second pins
the fixed behaviour.

### Two operations shared one operation id

**Failing case.** Run `a:b` with approval step `c` and run `a` with
step `b:c` both got `a:b:c@1`; a write in durable step `z` of run
`x:y` and one in step `y:z` of run `x` got the same key, so a system
that deduplicates on Kait's key could answer the second write with the
first one's result.

**Violated contract.** No two operations share an operation id, child
scopes excepted.

**What changed.** `OperationId` in `kait-core` percent-encodes `%`,
`:` and `@` in every part.

**Pinned by.** `Alpha1AuditOperationIdentityTest`,
`OperationIdEncodingTest`.

### An approval's result reached a caller with another binding

**Failing case.** After alice's approved booking ran, a caller for
another tenant with other arguments, resuming the same run and step,
was handed alice's recorded result.

**Violated contract.** A recorded result is replayed only under its
own binding.

**What changed.** `callAfterApproval` checks the record's approval
binding before it returns a result, and answers any other binding with
`ApprovalBindingMismatch`.

**Pinned by.** `Alpha1AuditApprovalReplayTest`,
`ApprovalReplayBindingTest`.

### A stale writer overwrote a recreated conversation

**Failing case.** `InMemoryConversationStore(maxConversations = 1)`
evicted a conversation; when it was created again, a writer still
holding its old version saved over the new one.

**Violated contract.** In-memory conversation store versions are never
reused.

**What changed.** The store shares `InMemoryCheckpointer`'s version
rule: one counter per store, never reused.

**Pinned by.** `Alpha1AuditConversationStoreTest`,
`InMemoryConversationStoreContractTest`.

### HTTP said retryable after a write ran

**Failing case.** A `WriteRepeat.NewWrite` write ran, then the model call
hit a rate limit; the route answered `retryable: true`, so a client
that repeats only retryable requests published the post twice.

**Violated contract.** The JSON and SSE routes never say retryable
after a write ran.

**What changed.** The runtime tells a `WriteCallRecorder` when a
write's handler is about to run, and the routes clear `retryable`
after one did (`kaitHttpError(error, afterWrite)`).

**Pinned by.** `Alpha1AuditRetryableAfterWriteTest`,
`RetryableAfterWriteTest`.

### Reask moved a rejected answer after newer tool evidence

**Failing case.** With a `beforeModel` hook that returned copies of
the messages, the rejected answer and its feedback were appended at
the end, after the tool result that came later.

**Violated contract.** Reask keeps history order.

**What changed.** The runtime puts the rejected turn back before
every message that came after it, in the list the hook returned.

**Pinned by.** `Alpha1AuditReaskOrderTest`, `ReaskHistoryTest`.

### An inner timeout was reported as the outer deadline

**Failing case.** `withDeadline(30.seconds) { withTimeout(5.milliseconds) { ... } }`
threw KAIT-E103 naming the 30-second deadline when the inner
5-millisecond timeout expired.

**Violated contract.** A timeout is reported by the bound that owns
it.

**What changed.** `withDeadline` reports only its own expiry, and the
run's timeout tracking in `RunDeadline` does the same for `invoke`,
`stream` and run scopes.

**Pinned by.** `Alpha1AuditDeadlineOwnershipTest`,
`DeadlineOwnershipTest`.

### Two direct checkpointer writers both saved

**Failing case.** Two coroutines loaded the same version through one
`ConversationStoreCheckpointer` outside a run, and both saves
succeeded, so the second erased the first.

**Violated contract.** Direct checkpointer writers cannot overwrite
each other.

**What changed.** The checkpointer remembers the loaded version per
calling coroutine.

**Pinned by.** `Alpha1AuditCheckpointerWritersTest`,
`ConversationStoreCheckpointerTest`.
