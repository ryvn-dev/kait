# Changelog

All notable changes to Kait are recorded here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/). Kait is
pre-release: the API may change in any 0.x version.

## [Unreleased]

### Added

- `StoppingDriver.replaceDrivers()` in `kait-test`, experimental, for a
  service that opens its connections with `DriverManager`: it puts one
  `StoppingDriver` in the place of all registered drivers, and closing
  what it returns puts them back in their order.

### Changed

- `verifyWrites` and `verifyEffects` play every history that `keep(dir)`
  kept and every one of `replay` and `KAIT_VERIFY_REPLAY`, unless one
  shows that the test cannot search before any had something to report.
  The report names each that breaks a rule, with its file or its `replay`
  and the command that runs it alone, and each that can no longer begin.
  The run ended at the first of them, and the others were neither played
  nor named. When only one has something to report, the report is that of
  this one alone. A history that is named twice is played and counted once.
- The search fails when a driver of the same database is registered with
  `DriverManager` after `StoppingDriver`, and names it. That driver gave
  a connection to a process that had stopped, and the search did not see
  what was done there. A driver in front of `StoppingDriver` still gives
  "there is nothing to stop at".
- The message "there is nothing to stop at" also says what to do when the
  service calls `DriverManager` itself.

### Documentation

- The guides have a test, in Kotlin and in Java, for a service that opens
  its connections with `DriverManager`.
- The LangChain4j guide says what a run reports when more than one history
  is kept, and that a key of the booking and the amount also refuses an
  intended second refund of the same amount.

## [0.4.0-alpha.2] - 2026-12-31

This version fixes two defects of 0.4.0-alpha.1 in the run lease of
`JdbcExecutionStore`. It changes no API.

### Fixed

- `JdbcExecutionStore`: when a run lease is lost because the database
  refused its renewal, the KAIT-E126 of `withRunLease` has that refusal
  as its suppressed exception also when an earlier renewal had failed,
  as one does that waits too long for a lock. It had the earlier failure
  instead; that is now under the refusal.
- `JdbcExecutionStore`: a lease renewal that failed and then succeeded no
  longer turns the block's own ending into KAIT-E126. When the block of
  `withRunLease` then ended on its own time limit (`withTimeout`), the
  caller got KAIT-E126 `StaleVersion`; it now gets the exception of that
  time limit.

## [0.4.0-alpha.1] - 2026-12-30

`kait-tools-files`, experimental tools over the text files of one folder,
is on Maven Central for the first time with this version. Over
0.3.0-alpha.1 it also adds `verifyEffects` in `kait-test` for a service
with or without an agent, files that a message carries, writes of your
own code kept on record, `recoverTurns` for turns whose process stopped,
metrics in `kait-otel` and a codec for stored content. `verifyEffects`
works with a service on LangChain4j, Quarkus or Spring Boot. Its report
shows the ways in which a rule of your test breaks, such as a refund
that is missing and a refund that is made twice. The quickstart begins
with a test of a service, for Gradle and for Maven.

Every new turn on a store with run leases now runs under a lease, which
changes what a second `start` or `resume` gets: read "Behaviour that
changed" below. Tables of 0.3.0-alpha.1 need no migration.

### Upgrading

Code written against 0.3.0-alpha.1 needs the changes below. Recompile
when you upgrade: binary compatibility between 0.x releases is not
promised. The entries under Added, Changed and Fixed say more about
each. From an older version, read the Upgrading parts of the versions
in between first.

#### Order of an upgrade with JDBC tables

An application that keeps no runs or conversations in `kait-store-jdbc`
can skip this part. For tables of an older version, see
[Upgrading JDBC tables](docs/compatibility.md#upgrading-jdbc-tables).

1. Back up all tables of the stores, taken together.
2. Tables that 0.3.0-alpha.1 uses need no `migrateSchema()` for this
   version. Call `createSchema()` at start-up as before. Only if you
   came from 0.2.0-alpha.2 and have not yet made the second
   `migrateSchema()` call of that upgrade, make it once the last process
   of 0.2.0-alpha.2 has ended.
3. Replace the processes one at a time if you like. A process of
   0.3.0-alpha.1 still starts on the tables beside this version. A turn
   that one version paused for an approval goes on in the other, and so
   does a turn whose process was killed. A turn that this version
   started is refused to 0.3.0-alpha.1 with KAIT-E126 `StepRunning`
   until the lease of the killed process has ended. This is tested on
   SQLite and PostgreSQL in both directions, also with child agents,
   `stopRun`, `limitTotal`, files that tools hand over, read steps and
   `finishExpiredTurns`. Go on in this version with a turn of this
   version when its model read that the outcome of a write is unknown,
   you reconciled the write, and your code then took a step of its own
   in the run of the turn. In 0.3.0-alpha.1 the model reads "unknown"
   again and not what you recorded. The write is not sent again. A turn
   that this version started with files in its message and that has not
   asked its model yet is refused by 0.3.0-alpha.1 with KAIT-E138: go on
   with it in this version. This last case is tested on SQLite.
4. While both versions run, call `reconcileCompleted`,
   `reconcileFailed` and `finishRun` from a process of this version. In
   0.3.0-alpha.1 they do not take the run's lease themselves, and a turn
   that this version started has one, so there they are refused with
   KAIT-E126 `StaleVersion` outside `withRunLease`, and nothing changes.
   Inside it, 0.3.0-alpha.1 refuses both reconciles with `StepRunning`
   until the lease of the write itself has ended. This version records
   `reconcileCompleted` at once.
5. Use these two only when the last process of 0.3.0-alpha.1 has ended:
   - `codec`: 0.3.0-alpha.1 refuses an encrypted run with KAIT-E217.
   - `idempotencyKeys` of `kaitTurns`: 0.3.0-alpha.1 ignores the
     `Idempotency-Key` header.

A turn that 0.3.0-alpha.1 started without a lease keeps none to its end.
`recoverTurns` refuses it with KAIT-E221: continue it with `resume` once
the process that ran it is gone, as before.

What is stored, and in which format:

| Stored | 0.3.0-alpha.1 | This version | Moved by |
|---|---|---|---|
| Execution tables of `kait-store-jdbc` | version 7 | version 7 | nothing to move |
| Conversation tables of `kait-store-jdbc` | version 2 | version 2 | nothing to move |
| Conversations in those tables | formats 1 and 2 | formats 1 and 2 | nothing to move |
| Turns of `start` and `resume` | format 6 | format 6 | nothing to move |
| Run records | format 2 | format 2 | nothing to move |

A note, a cut output or a file of 0.3.0-alpha.1 that itself looks like
encoded content (`kait-codec:`, a name, `:` and more) is refused with
KAIT-E259, also without a codec. The entry on the codec under Added says
what to do.

#### Calls to change

All of these calls are experimental.

- `start`, `streamTurn` and `openFile` need the `owner`:

  ```kotlin
  // 0.3.0-alpha.1
  agent.start("Pay order 7", context, runId)
  // this version: the owner, or null for none, as before
  agent.start("Pay order 7", context, runId, owner = null)
  ```

- A `when` over an `ApprovalCall` needs a branch for `Unknown`:

  ```kotlin
  is ApprovalCall.Unknown -> "It is being checked."
  ```

  Do not make the call again there. Look also at each `when` with an
  `else`, and at each check of `Done` for `ToolCallOutcome.Unknown`:
  they still compile, but such a write is no longer a `Done`.
- `baseline(file)` in `verifyWrites` is deprecated, which stops a build
  that treats warnings as errors. Add `keep(dir)` beside it, run the
  test once, commit the folder, then take `baseline` and its file out.
- An `allow` passed by position to `mcpTools` or `pinnedMcpTools`, and
  not as the last lambda, needs its name.
- Code that calls one of these compiles as before, and has to be
  compiled again: `reconcileCompleted`, `reconcileFailed`, `kaitTurns`,
  `mcpTools`, `pinnedMcpTools` and `searchMoves`. So does a library of
  yours that calls them.

#### Behaviour that changed

None of these stops the compiler. Changed and Fixed have the rest.

In production, with a store that has run leases, as
`JdbcExecutionStore` and `InMemoryExecutionStore` do:

- Every new turn runs under the lease of its run. Only the turns of an
  agent with child agents did. A second `resume` of a turn at work gets
  KAIT-E126 `StepRunning`.
- A second `start` or `streamTurn` with the run id of a turn at work gets
  `StepRunning` too. For an agent without child agents it was
  `StaleVersion`. A turn that waits for a person still gives
  `StaleVersion`, and a finished one `RunFinished`. Code that reads
  `StaleVersion` as "started before, so resume it" has to expect
  `StepRunning` as well, and to resume only after `leaseUntil`.
- After a crash, `resume` of such a turn gets `StepRunning` too, for up
  to 30 seconds, until the lease of the dead process has ended. Code
  that resumes turns at start-up has to try again after `leaseUntil` of
  the exception, or call `recoverTurns` from a scheduler. A second
  `start` gets `StepRunning` for as long, and `StaleVersion` after that.
- Your own code that changes the run of a turn from outside it, with
  `runScope` and a step in it, or with `saveRun`, `startStep`,
  `completeStep`, `failStep` or `requestApproval`, gets KAIT-E126
  `StaleVersion`. Wrap it:

  ```kotlin
  store.withRunLease(runId) {
      store.completeStep(runId, step, result, version)
  }
  ```

  Reads and decisions on approvals need no lease.
- With `JdbcExecutionStore`, a turn at work renews its lease every 10
  seconds, in one short transaction on a connection of the data source.
  A turn that cannot renew for 29 seconds ends with KAIT-E126
  `StaleVersion`, and a later `resume` goes on. Leave room for this in
  the connection pool.
- `reconcileCompleted`, `reconcileFailed` and `finishRun` get
  `StepRunning` while another worker holds the lease of the run. After
  that `reconcileCompleted` is accepted at once. `reconcileFailed` gets
  `StepRunning` until the write's own lease has ended too, and
  `leaseUntil` says when.

In production, with any store:

- A tool or a hook that calls its own agent for the conversation its run
  holds gets KAIT-E149. Pass another `conversationId`, or none.
- A client of the turn routes that compares the error type has to know
  `turn_running`. It is the type of the 409 for a turn at work in another
  request. For a second start of such a turn it was `execution_conflict`,
  and with child agents `step_running`, for a start and for a resume.
  `step_running` now says only that a write is in the way.
- The built-in Ktor routes answer 500 `internal_error` when a
  `principalId`, `tenantOf` or `context` resolver runs into a
  `withTimeout` of its own. It was a 504. A client or an alert that looks
  for the 504 has to change, or the resolver has to catch its own limit.
- `afterAgent` and `onRunEnd` hear another end when a run stops while its
  conversation is saved: `RunEnd.Cancelled` for a cancelled run, and
  `RunEnd.Failed` with a `KaitTimeoutException` when its `timeout` ended.
  Both were `RunEnd.Failed` with the exception of the coroutine. A hook
  that takes each `RunEnd.Failed` there for a failed save has to change.
- A tool with a `Transient` policy, or a model call, that failed because
  its thread was interrupted (`InterruptedException`,
  `ClosedByInterruptException`, also as a cause) is not tried again. Code
  that counts on another attempt has to make it itself.
- A WAV or MP3 file that a tool hands over without a media type is
  `audio/wav` or `audio/mpeg`; it was `application/octet-stream`. An agent
  whose `fileMediaTypes` allows that type and not the two new ones now
  refuses the file: add them.
- Three smaller answers changed. `runRecord` of `JdbcExecutionStore`
  throws KAIT-E228 for a record whose last events are missing; it
  returned a shorter one. `decodeAgentEvent` reads an `outcome` name it
  does not know as `Unknown`; it was `Completed` or `Failed`. The tool of
  a `childAgent`, called through the tool port of a run scope with a
  store, is refused with KAIT-E135; it was KAIT-E218.
- The model reads other words for a write whose outcome is unknown, for
  a call over `limitTotal`, for a cut output, for a read that timed out
  and for a tool search without a match. Code that looks for the
  idempotency key or `KAIT-E123` in a tool's output no longer finds them
  for an unknown write: read `unknown` or `openWrites()`.
- A turn of `start`, `resume` or `streamTurn` does not send a write
  while an earlier request for it is unsettled, unless a person approved
  this call. The call ends `Rejected`, `onToolRejected` hears it, and
  with `throwOnToolError = true` it throws KAIT-E114. Settle the open step
  with `reconcileCompleted` or `reconcileFailed`, and the write can go
  out again. `invoke` and `stream` are as before, and a process of
  0.3.0-alpha.1 does not look for such a request.
- When the handler of a tool with an `idempotencyKey` function uses
  `recordedWrite`, a lost answer leaves two open steps, the turn's and
  the record's. Settling the record was enough. Now settle both: only
  then does a new run read the recorded answer or make the write again.
- Two tenants whose writes have the same key hold each other up while
  one of the writes is open. Put the tenant in the key.
- The error body of the `kait-ktor` routes can have two more fields,
  `why` and `since`, for the types `unknown_outcome` and `step_running`.
  A client that refuses JSON fields it does not know, as
  kotlinx.serialization does unless told otherwise, has to allow them.
- The error body of the `kait-ktor` routes has another `message` for
  KAIT-E102. It now also says what to do when a total over several runs
  is used up. Status, type and code are as before. A client that compares
  the text has to change.
- An approval that expires while its `approvers` rule is asked is no
  longer used, so the call does not run. When your rule takes long, let
  approvals live longer than that.
- An agent with a write tool logs a WARN when it is built on a store
  without run leases, such as a wrapper written as
  `ExecutionStore by inner`. Forward `RunLeases` in the wrapper too
  ([Wrapping a store](docs/stores.md#wrapping-a-store)).

In tests:

- A `FakeModel` whose script is too short throws an `AssertionError`. It
  threw an `IllegalStateException`.
- `verifyWrites` also lets the model ask twice for a write. When it asks
  for `keyLifetime`, pass how long the outside system drops a repeated
  key. When it reports a double write, make the `idempotencyKey` from
  the business id. `FakeModel.requests` holds the second ask.
- A test that calls `reconcileFailed` right after a write was left open
  has to move the store's clock past the write's lease first.
- A test that leaves a write open and then asks for it again under the
  same key in the same store has to settle the first write, or use a
  store of its own for each case.
- A test that compares one of the changed texts has to change. A rule of
  your test that breaks with different messages has a finding for each,
  and what to do under it can begin with other advice.
- Only for an `AgentCalls` of your own: it has new members that take a
  `UserInput`. An implementation compiles as before and refuses them
  with KAIT-E219 until it overrides them.

#### What needs no change

- Kait brings the same versions of coroutines, serialization, Ktor and
  the MCP Kotlin SDK as 0.3.0-alpha.1. The oldest Kotlin that is tested
  against it and the Java 17 bytecode are the same too.
- An `ExecutionStore`, a `ChatModel` or a middleware of your own has no
  new member to implement.
- Code that already calls `reconcileCompleted`, `reconcileFailed` or
  `finishRun` inside `withRunLease` can stay as it is.

### Added

- A message can carry files (experimental): pass
  `UserInput("What did I pay?", listOf(InputFile.of(path)))` to `invoke`,
  `stream`, `start` or `streamTurn`, and the model gets the picture, PDF
  or recording with the text. `openAi(...)` sends PNG, JPEG, GIF and
  WebP images, PDF, WAV and MP3 inline on Chat Completions and on the
  Responses API, and refuses any other type with KAIT-E212 before
  anything is sent. It takes these types under the names `image/jpg`,
  `audio/x-wav`, `audio/wave` and `audio/mp3` too. The bytes are kept
  once in the agent's file store; the message, the stored turn and the
  conversation hold only a reference. A later turn sends the file again.
  When it is no longer kept, the model reads a line that says so and the
  run goes on. A file over one of the agent's file limits is refused with
  the new KAIT-E150 before the run starts. See
  [Files](docs/guide/files.md#sending-files-with-a-message).
- For a provider module of your own: `messageFile(part)` gives the bytes
  of a file part inside a model call (experimental).
- For a runtime of your own: `withoutWrites(refusal) { ... }` runs a block
  in which no write tool runs (experimental). `Tool.admit` and
  `Admitted.execute` refuse each one there with what `refusal` makes of
  its name, before its `allow` check is asked. An application needs
  `readStep` instead, which refuses writes itself.
- `kait-tools-files`, a new optional module (experimental):
  `fileTools { context -> folder }` gives the model tools over the text
  files of one folder that your application picks on every call. It can
  list, read and search them, page by page, with a limit on lines,
  characters and time. A path with `..` in it, an absolute one and a link
  that leads out of the folder are refused. A list and a search go
  through no link that they meet and say what they left out. Pass
  `allowWrite`, and it can also write a file and replace one place in a
  file: your check sees the path and the text before every write, a file
  has its old text or its new one wherever the process stops, and an edit
  asked again is not made twice.
  `fileWriteLanded` settles a write whose outcome is unknown by what the
  file shows, and `fileToolsContract()` says what the module guarantees
  and what it does not ([file tools](docs/guide/file-tools.md)).
- `examples/meeting-notes`: an agent that keeps the meeting notes of a
  team in a folder, with a check that lets it write Markdown files only.
- `store.openWrites()` (experimental) lists every write that was started
  and has no recorded end, over all runs, the oldest first: its run,
  step, tool, owner and idempotency key, why its outcome is not known
  and since when.
- `unknown` (experimental) of `ExecutionConflictException` and of a call
  in `toolCalls` and `toolWrites()` is the `WriteOutcome.Unknown` of a
  write that may have taken effect, the type `recordedWrite` returns.
- `reconcileCompleted` and `reconcileFailed` take `by` and `note`: who
  settled a write, and what they saw. Both stay in the step's end with
  the time, and `StepRecord.settledBy` (experimental) reads them back. A
  0.3 process reads such a step and ignores them. Code compiled against
  either function has to be compiled again.
- `mcpTools` and `pinnedMcpTools` take `unknownOnError` (experimental):
  the write tools whose `isError` answer leaves the outcome unknown. The
  default names none, so such an answer is `Failed`, as before. Compiled
  code that calls either has to be compiled again.
- A turn of `start`, `resume` or `streamTurn` (experimental) does not
  send a write again while an earlier request for it is unsettled, and
  the model reads that the earlier request is being checked. Kait knows
  the request by the tool and its arguments at an earlier model step of
  the run, or by the tool and the key of its own `idempotencyKey`
  function, at an earlier model step or in another run, whatever the
  other arguments are. A key that Kait made is never used for this. A
  call that a person approved is sent all the same. See
  [When a write can run twice](docs/production.md#when-a-write-can-run-twice).
- `mcpTools` and `pinnedMcpTools` take `idempotencyKeys`: a key function
  for an imported write, by tool name. The server then gets the same key
  each time the same thing is asked for, and a turn finds an unsettled
  request under it. A name that is no imported write is refused
  (KAIT-E211). Without it an imported write is a `WriteRepeat.NewWrite`,
  as before. Both functions are experimental, and compiled code that
  calls either has to be compiled again.
- The error body of the `kait-ktor` routes has `why` and `since` for a
  write whose outcome is unknown.
- `store.recordedWrite(runId, id, boundTo, find) { key -> ... }`
  (experimental) makes one write of your own code, such as a refund, and
  keeps it on record in an execution store, without an agent or a model.
  It returns a `WriteOutcome`: `Done`, `NotDone`, or `Unknown` with why
  the outcome is not known and since when. A repeated call returns the
  stored answer; ids used before for other content are refused.
  `store.runScope(runId) { }` opens a run with `durableStep`, `readStep`
  and `withDeadline` alone, and `RecordedWrites` has both for Java and
  other code that blocks. See `docs/guide/record-a-write.md`.
- `transactionStep(runId, id, boundTo) { connection -> ... }` of
  `JdbcExecutionStore` (experimental) makes a change in the application's
  own database and records it in the same transaction, so both are stored
  or neither is. `transactionStepIn(connection, ...)` does it in a
  transaction you opened, such as that of a Spring `@Transactional`
  method, and never commits it. A connection it cannot use is KAIT-E257.
  `TransactionSteps` has both for Java: a change may throw
  `SQLException`, and its answer is a string or of a class you pass. See
  `docs/guide/record-a-write.md`.
- From Java, `new JdbcExecutionStore(dataSource, dialect)`, the same of
  `JdbcConversationStore` and `JdbcFileStore`, each with a codec behind
  it, and `new ToolException(toolName, message)` compile without the
  arguments that have defaults in Kotlin. For code that blocks the stores
  have `createSchemaBlocking()`, `migrateSchemaBlocking()`,
  `deleteFinishedRunsBlocking(before, limit)` and
  `deleteConversationBlocking(id)`.
- `WriteOutcome.fold(done, notDone, unknown)` (experimental) reads an
  outcome from Java in one statement, on JDK 17 too.
- `StoredRuns` (experimental) is for an operator's code in Java: it lists
  the writes whose outcome is not known, settles one as done or not done
  with who and a note, reads back who settled it, and reads runs and
  their records. See `docs/guide/record-a-write.md`.
- `CountingSystem.database(source, rows)` in `kait-test` (experimental):
  `verifyWrites` counts a row of the application's own database when its
  transaction commits, and stops, fails or loses the answer there.
- `verifyEffects` in `kait-test` (experimental) searches a service by
  what its callers are told, on any framework. It reads no record and
  needs no store. With `stopping(source)`, `kept { }` and `restart { }`
  it stops the service before and after each commit of its database, and
  after each answered call. It fails when a caller is then told something
  else than without a stop. `VerifyEffects` is the same for a test in
  Java, and its reports say in Java what to add to the test. `stopping`
  works in `verifyWrites` too. When another answer is as true as the
  first one, `sameAnswer(call) { first, repeat -> ... }` accepts it, and
  the report prints that line. See `docs/guide/verify.md`.
- The reports of `verifyEffects` and `verifyWrites` say why. A commit of
  `stopping(...)` has what it did beside its number, by verb and table,
  such as `commit#3 (INSERT INTO bookings)`, and
  `stopping(source, rows, name)` names one of several databases. What to
  do depends on whether the work was done when the process stopped. A
  search that cannot go on shows the two answers that differ, or the
  exception with its message, its place in your code and its cause, which
  the `AssertionError` has as its cause too. The command that runs one
  history again is that of your build, Gradle or Maven, with the name of
  the test.
- When a call was cut at a commit of `stopping(...)` and made again, the
  report has a line on what that changed, after `Told at last`:
  `What the repeat of "cancel" changed: no row, as far as the statements
  show: commit#2 (DELETE FROM bookings: 0 rows).` It names what the call
  had committed before the repeat too. When the call was cut between two
  of its own commits, what to do begins with one transaction for both, and
  the report says that they belong to one call.
- When the file of a kept history is not there, a test with `keep(...)`
  says that first, and that restoring the file settles it.
- What to do about a repeat that writes a second row no longer names an
  id that the call may not take: it names the values that each repeat
  sends, and a unique constraint on them.
- What a framework defines on each new connection of `stopping(...)`,
  such as with `CREATE EXTENSION IF NOT EXISTS vector`, is no commit of a
  call once a connection has begun with it; "Not searched" names it.
- When a lost answer to a commit ends as the stop after it did, the
  report asks for one repair and not for two.
- A pass says that a kept history breaks no rule of this search any more,
  and that the search does not know whether the answer it quotes is right.
- A database of `stopping(...)` whose process stopped throws an
  `SQLException`, as after a lost connection, so that a pool and a
  transaction manager clean up before the next process starts. A client
  that waits for a process which stopped on another thread, such as that
  of a server, is interrupted after a second.
- `verifyEffects` and `verifyWrites` break the connection at each commit
  of `stopping(...)` while the process goes on: `lost@commit#1` after the
  database has carried the commit out, `unsent@commit#1` before it
  arrives. Both throw the same `SQLException`, with the state 08006, and
  only a new connection works, as with the driver of PostgreSQL. This
  finds a service that takes a failed commit for one that was not made,
  and tells a caller so, or takes something back, although the change is
  stored. Read your own row again on a new connection before you answer.
  See [a commit that fails](docs/guide/verify.md#a-commit-that-fails).
- A pass of `verifyEffects` begins with
  `verifyEffects: this pass may say little` when no call changed a row.
  When the answers of two runs without a fault differ, the pass shows
  both, and it names the changes for which the driver gave no number of
  rows.
- `StoppingDriver` in `kait-test` (experimental) is a JDBC driver class
  that a framework names in its configuration, so that a test needs no
  class of its own to stop at the commits of the framework's connections.
  What `kept { }` commits is no commit to stop at, and has no number.
- `docs/guide/langchain4j.md` searches a booking desk in Java that runs on
  LangChain4j, repairs what it finds in two ways and keeps the history.
  Its second case is a refund that is paid twice after a stop: a rule over
  the rows finds it, the report has the steps, and a key repairs it.
- `docs/guide/quarkus-spring-boot.md` tests a service whose framework
  opens its connections: the settings for Quarkus and Spring Boot, what a
  new process is on each, and what to do when the search cannot go on.
- The README, the quickstart, the home page of the site and `llms.txt`
  begin with a test for a service you already have. The first agent comes
  second. The quickstart says what that test needs with Maven too.
  `docs/guide/coding-agents.md` has one prompt to paste.
- `CountingSystem.actBlocking(key) { ... }` and `act(key) { ... }`
  (experimental) wrap one call that your test makes, such as a payment,
  and return what it returns. `verifyEffects` and `verifyWrites` stop the
  process before and after it, and lose its answer.
- `keep(dir)` in `verifyWrites` and `searchMoves`, and `checkPromises`
  (experimental), keep found histories and the agent's promises as files;
  `KAIT_VERIFY_ACCEPT` accepts a change. See `docs/guide/verify.md`.
- `kaitMcpTimeouts` (experimental) sets the time limits of the HTTP client
  of an MCP connection, so that `callTimeout` is what ends a call.
- A codec for stored content, to encrypt it (experimental):
  `JdbcExecutionStore`, `JdbcConversationStore` and `JdbcFileStore` take
  `codec`, a `StoredContentCodec` of yours, and pass the messages,
  arguments, results, notes, stop requests and files they store through
  it. Kait has no cipher; `docs/guide/encrypt-stored-text.md` has a
  tested one of the JDK (AES-GCM), and lists the columns that stay
  readable, idempotency keys among them. Content that cannot be decoded
  is KAIT-E259. A 0.3 process cannot read encrypted rows (KAIT-E217).
  Rows from before are read as they are, and without a codec rows are
  written as before, but for content that itself looks encoded: a note or
  a cut output that is all of `kait-codec:`, a name, `:` and Base64, or a
  file with a 1 MiB part that starts with `kait-codec:`, a name and `:`.
  It is stored with `kait-codec::` before it and read back exactly; a 0.3
  process sees the prefix. Such a row that 0.3 wrote is refused with
  KAIT-E259, also if you never use a codec, and a run with such a note
  cannot be loaded until you put the prefix before it.
- `agent.recoverTurns { owner -> context }` (experimental) resumes the
  turns whose process is gone and returns each as a `RecoveredTurn`. It
  sends no open write again and settles none: it returns them for you to
  reconcile. `StoredRun.turnOwner()` reads the owner a turn was started
  for.
- `leaseUntil` of KAIT-E126 `StepRunning` says when a run lease that
  another worker holds ends, unless that worker renews it; it was null.
- `oldToolResultsMiddleware(keepExchanges) { ... }` (experimental) sends
  one line in place of the results of the tools in its block that are
  older than the last `keepExchanges` exchanges. Stored conversations
  keep the results. A write tool in the block is refused (KAIT-E216).
- `kaitTurns(agent, context, idempotencyKeys = store)` (experimental): a
  client that lost the answer to a start sends the same request again
  with the same `Idempotency-Key` header and gets the answer the turn
  ended with, marked `Idempotent-Replayed: true`, and starts no second
  turn. That answer can be missing after a crash (see the limitations). A
  turn still at work is 409 `turn_running`, and a key sent with another
  request is 422 `idempotency_key_reused` (KAIT-E290). Without the
  parameter the header is ignored, as before.
- The turn routes of `kait-ktor` answer a turn that is at work in another
  request with the error type `turn_running`. For a second start it was
  `execution_conflict`, and with child agents `step_running`, for a start
  and for a resume. `step_running` now says only that a write is in the
  way. A client that compares the type has to know both.
- The turn routes of `kait-ktor` say when to come back to a turn that is
  at work in another request: the retryable 409 `turn_running` or
  `step_running` has a `Retry-After` header with the seconds left of the
  lease in the way, at least 1 and at most 60. For a turn at work that is
  the lease of its run, at most 30 seconds; for a write whose process
  stopped, the lease stored with that write. It had no header.
- `searchMoves` has a parameter `withoutTools`: the names of tools the
  played model never calls, such as reads that no rule looks at, so
  that the budget goes to the other calls. The report names them, and
  says which of them write. A name no agent offers is refused, and so
  is leaving out every tool. The default leaves out none.
- `JdbcConversationStore.deleteConversation(id)` (experimental) deletes
  the messages of one conversation. The id and the number of its last
  version stay, so a run that loaded the conversation before cannot bring
  it back: its save throws KAIT-E124.
- A WARN when an agent with a write tool is built on an execution store
  without run leases, such as a wrapper written as
  `ExecutionStore by inner`, once for each agent built.
- The report of `searchMoves` names what the application threw: after
  "in N the application threw" come the classes of the exceptions, each
  with the number of sequences it was thrown in, most frequent first and
  at most five. A sequence that the search itself stopped, because the
  model was asked too often, no longer counts as one of the N.
- A counterexample of `verifyWrites`, `verifyEffects` or `searchMoves`
  (experimental) is also a file in the build folder:
  `build/kait/counterexamples/<test class>.<test>.txt` with Gradle and
  `target/kait/counterexamples/` with Maven. Its first line is the broken
  rule. The next run of the test deletes it. Where `CI` is set none is
  written.
- A pass of `verifyWrites` or `verifyEffects` (experimental) with
  `stopping(...)` names what the first eight commits did, such as
  `commit#1 (UPDATE bookings), commit#2 (only reads)`, and how many more
  there were. A pass with `keep(dir)` names each kept file that was
  played and breaks no rule any more, also for `searchMoves`.
- `openTelemetryMetrics` (experimental, in `kait-otel`) records metrics
  beside the spans, by one listener: how long model calls, tool calls
  and runs take and how many fail, the tokens the provider reports, and
  the model calls and tool calls of each run. The names follow release
  v0.1.0 of the OpenTelemetry semantic conventions for generative AI,
  which are in development and may change. No prompt, reply, argument,
  result, error message or id is recorded ([metrics](docs/guide/tracing.md#metrics)).
- `openTelemetryMetrics` also records the tokens of each model call as
  two histograms, `gen_ai.client.inference.operation.input_tokens` and
  `gen_ai.client.inference.operation.output_tokens`, when the provider
  reports usage.
- `openTelemetryMetrics(names = GenAiMetricNames.V1_41)` (experimental)
  records under the older names, `gen_ai.client.operation.duration` and
  `gen_ai.client.token.usage`, for a dashboard built for them, instead
  of the current ones ([mapping](docs/guide/tracing.md#a-dashboard-built-for-the-older-names)).
- `AgentListener.onToolRefused` and `AgentMiddleware.onToolRefused`
  (experimental) are called once for each tool call that an `allow`
  check or a `restrictTools` rule, a person or a limit refused before it
  ran, and say which of them it was. `openTelemetryMetrics` counts these
  calls as `kait.tool.refusals`. `onToolRejected` and `onToolCall` are
  called as before.

### Changed

- The POMs name the developer's e-mail, organization and its address.
- A file a tool hands over without a media type is recognised as
  `audio/wav` or `audio/mpeg` when its first bytes say so; before, both
  were `application/octet-stream`. With `fileMediaTypes` set, add the
  two if your tools make sound.
- `TokenEstimator.Approximate` counts an image, a PDF or a recording of
  a user message by its type and size.
- `summarizationMiddleware` names the files of the messages it replaces
  in its request.
- `ApprovalCall` (experimental) has a third case, `Unknown`, for a write
  that may have taken effect; it was `Done` with the outcome `Unknown`.
  An exhaustive `when` over it no longer compiles. Add
  `is ApprovalCall.Unknown -> "It is being checked."`, and do not make
  the call again.
- The model reads one text for a write whose outcome is unknown: that it
  may have taken effect or may not, not to do it again, to tell the user
  that it is not known whether it was done and has to be checked, and not
  to say that it was processed or started. It used to read the KAIT code,
  the idempotency key and what a developer does next; these are in the
  log, in `onToolError` and in `unknown`. A write tool exported over MCP
  says the same. A test that compares the old text has to change.
- `callAfterApproval` and a resumed turn ask the approver rule first and
  read the store's time after it, so an approval that expires while the
  rule is asked is no longer used.
- `start`, `streamTurn` and `openFile` (experimental) have no default for
  `owner`: a call without one no longer compiles. Pass the owner, or
  `owner = null` for none, which is what leaving it out meant. Compiled
  code that calls `openFile` without an owner has to be compiled again.
- A counterexample of `verifyWrites` names every rule that its history
  breaks, and prints the shortest history of each other broken rule in
  full. It named the first rule, and the others by their replay alone.
- A counterexample of `verifyWrites` or `verifyEffects` (experimental)
  shows each way in which a rule of your test, an `invariant`, breaks. It
  tells the ways apart by the message of the failed check: a rule that
  wants exactly one refund has a finding for the history without a refund
  and one for the history with two, each with its steps and its replay.
  It shows three ways of a rule at most, and a line names the histories
  of the others. It showed the shortest history of the rule alone, so
  the refund made twice came up only after the rule was corrected. Only
  the history that a report begins with is kept, as before.
- When the repeat of a call made a change again that the call had
  committed before, what to do under a rule of your test begins with
  looking for the row before writing again, and names a unique constraint
  for a row that was inserted. It said only to read the history.
- `verifyWrites` has a new fault, `asked-again`, which is always on: a
  `FakeModel` asks once more for a write whose result it just got, as a
  model may. A write that gets another key the second time is now found
  as a double write, so a test that passed can fail. When the key is the
  same both times and the write is sent again, the search needs
  `keyLifetime`, and without it fails with a text that names the
  parameter. The clock does not pass that lifetime before the write of
  the second ask starts.
- `verifyEffects` and `verifyWrites` with `stopping(...)` (experimental)
  cannot search when a commit did something else in the second of two runs
  without a fault: another verb or table, or another number of rows.
  Most often one database serves every history then, and the second run
  met the rows as the first one left them. The report shows the two
  commits side by side. Put every row back to its start inside `kept { }`,
  or give each history a database of its own. A seed with
  `ON CONFLICT DO NOTHING` does not put a changed row back.
- `FakeModel` throws an `AssertionError` for a request its script has no
  reply for; it threw an `IllegalStateException`. A test that expects an
  `IllegalStateException` of the application no longer passes because its
  script is too short, and code under test that catches `Exception` no
  longer hides that. The message is the same. A test that expects the
  exhausted script itself has to expect an `AssertionError`.
  `verifyWrites` reports such a request as a scenario it cannot search,
  not as a broken rule.
- Every new turn on a store with run leases runs under the lease of its
  run; only the turns of an agent with child agents did. A second
  `resume` of a turn at work gets KAIT-E126 `StepRunning` before the
  model is asked.
- `reconcileCompleted`, `reconcileFailed` and `finishRun` take the lease
  of a leased run themselves when the caller holds none, and get
  `StepRunning` while another worker holds it. For an open write whose
  process stopped, `reconcileCompleted` is then accepted at once, as in
  0.3; `reconcileFailed` gets `StepRunning` until the write's own lease
  ends, and the message says when.
- `FakeModel.requests` also holds the second ask of `verifyWrites` and
  its result; the script and a handler do not see them.
- The first line of a pass of `verifyWrites` and of `searchMoves` says
  what was played, and which question the other of the two answers.
- Run leases are renewed on threads apart from the work they guard, so a
  call that blocks its caller's thread keeps its turn.
- A call that a tool, a hook or other code of a run makes to its own
  agent for the conversation that run holds throws KAIT-E149 and does
  nothing; it waited for its own caller until a time limit ended it, or
  for ever without one. A call made outside the run's coroutines, as with
  `runBlocking` in a handler, still waits.
- The refusal a model reads for a call over a limit over every run
  (`limitTotal`) says first that the call did not run and nothing was
  done, then the amount and the limit, and then to tell the user and
  not to call again with a smaller amount; it used to begin with the
  amount and say that the call did not run at the end of the sentence.
- `read_tool_output` answers an output name that this turn does not
  have with "Nothing was read" first and then the call to make with
  one of the names it has; it used to say only that there is no such
  output and which names to pass.
- The note after an output that the agent cut and the model can read on
  in begins with "This output is not whole", says that its end is
  missing, and tells the model to call `read_tool_output` before it
  answers; it used to begin with "Cut" and say how to read on in this
  turn. A test that compares the old text has to change.
- `toolOutputLimitMiddleware` words its two notes for a read tool anew.
  A truncated output ends with "This output is not whole", that its end
  is missing, and to call the tool, by name, again with arguments that
  return less before answering; it used to end with "Output truncated"
  and "Narrow the request to see the rest". An output replaced by an
  error says to call again with arguments that make it return less,
  such as a smaller range, since the same request returns too much
  again; it used to say "Call it again with a narrower request". The
  notes for a write tool and for a truncated error keep their text.
- The error a model reads when a read tool timed out ends with "Call it
  again with arguments that make it do less, such as a smaller range:
  the same request is likely to time out again."; it ended with "Retry
  with a narrower request."
- `toolSearchMiddleware`: a search that matched no tool answers "No tool
  matched these words. Before you tell the user that you cannot do it,
  call search_tools once more yourself with other words for the same
  thing; when that finds nothing either, there is no tool for it.",
  with the search tool's own name; it answered "The search finished and
  no tool matched these words. Try other words for the same thing; when
  that finds nothing either, there is no tool for it."
- `JdbcExecutionStore`: a call for a run (KAIT-E143) on a database
  without the store's tables begins with "The database lacks a table of
  the execution store. Call createSchema() on the store at start-up,
  before its first run."; it said only that the database failed, and
  the missing table was named in the cause alone.
- A counterexample of `verifyWrites`, `verifyEffects` or `searchMoves`
  (experimental) is thrown as `RuleBrokenByCounterexampleError`, so that a
  build which prints only the class of a failure says what happened. It
  is an `AssertionError`, as before; a search that could not be made
  still throws a plain one.
- The advice for a repeat that does not know that its work was done names
  a status in place of a deleted row only when a row was deleted. For
  another change it says to look for the row that was written.
- `docs/guide/quarkus-spring-boot.md` has the Maven build of the test,
  the version of the coroutines for Quarkus and for Spring Boot, and
  where `kept` goes when an application reads its tables as it starts.
  `docs/guide/verify.md` has a rule over the rows in Java.

### Deprecated

- `baseline(file)` in `verifyWrites`: use `keep(dir)`.

### Fixed

- An MCP call ends at Kait's limits when its server hangs.
- `toolFile(path)` no longer says that a file changed when the file store
  only stopped reading it early, as a store without room for it does; the
  call now fails with the store's own failure. A store that opened the
  file twice, or found it there after it had begun to read, was refused
  too, and the file was deleted from it.
- `verifyWrites` takes an `Error` that a call throws, such as that of
  `TODO()`, for the outcome of that call, as it does an exception; it
  ended the search. One that is fatal to the JVM still ends it.
- `verifyEffects` and `verifyWrites` (experimental) say that a pool ran
  out when the service could not get a connection, and what to do; they
  spoke only of what a stop may have left open. They cannot search then,
  and do not report it as a counterexample.
- `runRecord` of `JdbcExecutionStore` refuses a run record whose last
  events are missing, with KAIT-E228; it read it as a shorter record.
  0.3.0-alpha.1 leaves no such record itself. The rows are missing when
  they were deleted with SQL or lost in a partial restore. The turn of
  such a run still goes on.
- `decodeAgentEvent` reads an `outcome` name it does not know as
  `Unknown`; it read one as `Completed` when the event was no error, and
  otherwise as `Failed`.
- The report of `searchMoves` and its KDoc said that `verifyWrites`
  tries two requests at the same time. It does not: it runs one call
  after the other and tries a failure of the store. The report now
  says so in two lines.
- `JdbcExecutionStore` on PostgreSQL: the start and the end of a step
  (`startStep`, `completeStep`, `failStep`) and `deleteFinishedRuns` run
  at read committed whatever level the session has, as
  `addToLimitTotal` does since 0.3.0-alpha.1, and the session's level is
  put back afterwards. With sessions at repeatable read or serializable,
  runs whose steps count toward one total (`limitTotal`) aborted each
  other past the store's tries: a step's change then threw KAIT-E126
  `StaleVersion` though nobody had changed the run, and
  `deleteFinishedRuns` threw the driver's exception and deleted nothing.
  Each now waits for the one before it. Sessions at read committed, the
  default, and SQLite see no difference.
- `JdbcExecutionStore`: a total the application deletes while a step
  that counts toward it starts or ends is made again; at read committed
  the start could be refused with `LimitReached`, and the end could
  leave its amount out of `used`.
- `JdbcExecutionStore`: a step's change that names a version of a run
  whose id is used again, made while another worker creates that run
  under a lease, is refused as a change from outside the lease; at read
  committed it could be stored.
- KAIT-E126 `StaleVersion` for a change the database aborted on every
  try, while the run stayed at its version, says that: other
  transactions kept changing a row the change needs, or kept the
  database locked, nothing was written, and the same change can be made
  again. It said that another writer had changed the run first and to
  load the run. The code and the reason are unchanged.
- `kait-test`: the cases of `ExecutionStoreContract` on a request to
  stop, and one case of the run record contract, looked for a short
  word in the text of a whole run record, which holds random ids. A
  case could fail on a store that kept the record right, when an id
  happened to hold the word: `ada` is three hexadecimal digits. The
  requesters are now named `ada@desk` and `grace@desk`, and a key and a
  hash are looked for with their separator; no id holds an `@`. What
  the cases require of a store is unchanged.
- The build's check of the API text (`checkApiText`) let a class with a
  supertype use the member names of every interface in the checked
  modules, so a member missing from the text went unreported when an
  unrelated interface had one of the same name. A class now takes only
  the members of the interfaces it implements, itself or through its
  supertypes.
- The same check compared functions by name only, so an overload missing
  from the text went unreported. It now counts the functions of each
  name.
- The test of the PDF chat example no longer fails at random: it looked
  for digits that the random number in a search result can hold.
- The changelog of 0.3.0-alpha.1 is corrected below in three places. It
  said that a call after approval is `Unknown` when the store took its
  start and then refused the run's status; since that version saves the
  status first, such a call does not start. Its table of what is stored
  left out format 2 of a conversation with parts in a tool's output. And
  it did not say that code built against the unpublished `kait-mcp` or
  `kait-otel` of 0.2.0-alpha.2 can need to be compiled again. The
  released code is as it was.
- The check before an upload to Maven Central (`requirePostgresSuite`)
  read the PostgreSQL tests of `kait-store-jdbc` only, so those of
  `kait-strategies` and `kait-ktor` could be skipped unnoticed. It now
  stops the upload when any of the three skipped one, and the
  `PostgreSQL:` line of `preflight` counts all three.
- `JdbcExecutionStore`: a worker that is cancelled just as the lease of
  its run is stored gives that lease back. The run stayed leased with
  nobody at work on it, so the next `resume` or `withRunLease` got
  KAIT-E126 `StepRunning` until the lease had ended, by default 30
  seconds later.
- A run that is cancelled while its conversation is saved tells
  `afterAgent` and `onRunEnd` `RunEnd.Cancelled`, and one whose `timeout`
  ends then `RunEnd.Failed` with the `KaitTimeoutException` its caller
  gets. Both were told `RunEnd.Failed` with the exception of the
  coroutine, as if the save had failed. A save that fails is still
  `RunEnd.Failed`.
- The built-in Ktor routes answer 500 `internal_error`, and log the
  cause, when a `principalId`, `tenantOf` or `context` resolver runs into
  a `withTimeout` of its own, as for a resolver that throws. Ktor
  answered it 504 with the text of the exception. A request whose client
  is gone is still cancelled.
- A tool call or a model call that failed because its thread was
  interrupted (`InterruptedException`, `ClosedByInterruptException`,
  also as a cause) is not tried again: an interrupt asks the work to
  stop. A tool with a `Transient` policy tried it again up to
  `maxAttempts`. A write that was interrupted is `Unknown`, as before,
  unless its handler threw a `ToolException`.
- The tool of a `childAgent` called through the tool port of a run scope
  with a store is refused with KAIT-E135, as in a scope without one and
  as documented. It was refused with KAIT-E218, whose advice does not fit
  it. No child ran in either case.
- docs/durable-steps.md gives the answers of `next` in a run record in
  the order the record uses: `done` before `wait`, and `wait` before
  `reconcile`. The records are as they were.

## [0.3.0-alpha.1] - 2026-12-25

Nine experimental modules and `kait-bom` are on Maven Central for the
first time with this version. Over 0.2.0-alpha.2 it also adds turns as
steps of a plan, stopping a run, limits over every run, files that a
tool hands over, tool search, two searches in `kait-test` for the tests
of an agent that writes, and a documentation server for coding agents.
When you upgrade from 0.1.0-alpha.1, read the Upgrading part of
0.2.0-alpha.1 below first.

### Upgrading

Code written against 0.2.0-alpha.2 needs the changes below. Recompile
when you upgrade: binary compatibility between 0.x releases is not
promised. The entries under Added, Changed and Fixed say more about
each.

#### Order of an upgrade with JDBC tables

An application that keeps no runs or conversations in `kait-store-jdbc`
can skip this part.
[Upgrading JDBC tables](docs/compatibility.md#upgrading-jdbc-tables) has
every step, with a query that counts the open turns by format.

1. Back up all tables of the stores, taken together. Going back after
   step 3 needs that backup.
2. Stop every process of a version earlier than 0.2.0-alpha.2. Those of
   0.2.0-alpha.2 that are already running may go on.
3. From one process of this version, call `migrateSchema()` once on each
   JDBC store, before `createSchema()`. Until then `createSchema()`
   refuses the execution tables of 0.2.0-alpha.2 with KAIT-E217. After
   it, a process of 0.2.0-alpha.2 that starts is refused with KAIT-E217.
4. Go on with a turn that this version has worked on in a process of
   this version. 0.2.0-alpha.2 refuses it with KAIT-E138 and changes
   nothing. A worker of 0.2.0-alpha.2 does not look for a request of
   `stopRun`, and it does not count a call for `limitTotal`.
5. When the last process of 0.2.0-alpha.2 has ended, call
   `migrateSchema()` again. Until then `listRuns(idempotencyKey = ...)`
   does not find the writes those processes stored.

What is stored, and in which format:

| Stored | 0.2.0-alpha.2 | 0.3.0-alpha.1 | Moved by |
|---|---|---|---|
| Execution tables of `kait-store-jdbc` | version 6 | version 7 | `JdbcExecutionStore.migrateSchema()` |
| Conversation tables of `kait-store-jdbc` | version 2 | version 2 | nothing to move |
| Conversations in those tables | format 1 | format 1, and format 2 with parts in a tool's output, which 0.2.0-alpha.2 refuses | the save of such a conversation |
| Turns of `start` and `resume` | format 5 | format 6; formats 2 to 5 are read | the next step of the turn |
| Run records | format 1 | format 2; format 1 is read | the first event this version adds |

#### Calls to change

- A `when` over a `Turn` without an `else` needs a branch for the new
  case `Turn.Stopped` (experimental).
- A `ChatModel` of your own that already has a `modelName` property must
  mark it `override`, and needs the opt-in to `ExperimentalKaitApi` for
  that.
- Code that calls `requireApproval` with `onlyWhen` (experimental)
  compiles as before, and has to be compiled again.
- An `ExecutionStore` of your own (experimental) keeps compiling. It
  refuses what it does not implement yet, each with its own code: runs
  by status or key (KAIT-E245), the configurations of a run (KAIT-E246),
  files without a `fileStore` (KAIT-E247), limits over every run
  (KAIT-E249), the whole text of a cut output (KAIT-E251), a request to
  stop (KAIT-E252) and a note on a decision (KAIT-E253). A store that
  wraps another has to forward `stepOutput`, and one written as
  `ExecutionStore by inner` has to be compiled again. Run
  `ExecutionStoreContract` from `kait-test` against it.
- A runtime of your own that calls the protected `Agent.needsPerson`
  (experimental) passes it the turn's earlier calls, and it suspends.
- Only if you built the unpublished modules from source: an `allow`
  passed by position to `mcpTools`, `pinnedMcpTools` or
  `openTelemetryListener`, and not as the last lambda, needs its name.
  Code that leaves out `approval`, `callTimeout` or `model` in a call of
  one of the three has to be compiled again: the overloads it was
  compiled against are gone.
  `searchToolsContract` takes the index as its first argument. An
  application built against the MCP Kotlin SDK 0.16.0 has to be compiled
  again.

#### Behaviour that changed

A selection; the entries marked "stable API behaviour" and those under
Changed have the rest.

- An agent sends its model at most 80,000 characters of one tool's
  output. Set `maxToolOutputChars = null` (experimental) to send
  everything as before.
- A model attempt that failed counts in `usage` and in budgets, so a run
  whose attempts fail can reach its budget earlier.
- A cancelled run starts nothing new after code that blocked its thread.
  A write stopped before its handler was called ends `Cancelled`, not
  `Unknown`.
- `AgentListener.onToolCall` is called for a read after every
  `wrapToolCall` middleware returned.
- `toString()` of a Kait exception ends with the address of its entry in
  the error reference, and the texts of several messages changed. Compare
  `code`; `message` has no address.

### Added

- A turn as a step of a run scope (experimental): `turnStep(id, version,
  message, owner)`, and one that names another agent. A plan is then a
  loop you write. A step's turn may write and wait for a person, and the
  same function called again, in this process or another, goes on where
  the plan stopped without making a recorded write twice. A step inside a
  `durableStep` is refused with KAIT-E254, and `resume` with the run id
  of a step's turn with KAIT-E255: `decide` takes that id, and the scope
  goes on. One run has at most 64 turn steps.
  [Run a plan](docs/guide/run-a-plan.md) has the example and the rules.
- Stopping a run (experimental). `store.stopRun(runId, by, reason)` asks
  a stored run to stop, from any process, and says which writes
  completed, which may have landed and which calls never ran. Once the
  request is stored no step of the run starts; a handler that has started
  is left to end. The run is then finished, or with `resumable = true` it
  rests and `resume` goes on from the same place. `start` and `resume`
  return `Turn.Stopped`, a new case of `Turn`: a `when` over a turn
  without an `else` needs a branch for it. `store.runStop(runId)` reads
  the answer again, the runs of child agents get the request too, and the
  Ktor routes have `POST {path}/{runId}/stop`. A store that takes no
  requests is refused with KAIT-E252. A worker of 0.2 does not look for a
  request, so stop the runs it works on once this version runs them.
  [Stopping a run](docs/durable-steps.md#stopping-a-run) has the rules.
- An approver can leave a note with a decision (experimental):
  `ApprovalDecision.approve(id, by, note = "ticket 4711")`, and `"note"`
  in the body of the Ktor decision routes. It is kept as
  `ApprovalRecord.note` and is in no event and no model request. A store
  that keeps no note is refused with KAIT-E253.
- Tool search (experimental), for an agent with many tools.
  `middleware { use(toolSearchMiddleware { addAll(tools) }) }` in
  `kait-middleware` keeps these tools out of the model's list until the
  model finds them with one search tool, `search_tools`. A found tool is
  in the list from the next model call on, for as long as the search
  result is among the messages, a `resume` in another process included.
  Its `allow` check, approval, limits and middleware apply as before. A
  call to a tool that was not found does not run. Nothing found is a
  result, and a search that failed is an error. `ToolMatcher.Keywords`
  ranks by the words of name and description; a `ToolMatcher` of your own
  replaces it, and one that returns a tool it was not given fails the
  search with KAIT-E262. [Many tools](docs/guide/tool-search.md) has an
  example and the rules.
- A reason on two limits (experimental).
  `toolCallLimitMiddleware(tool, maxToolCalls, because)` and
  `budgetMiddleware(..., because = ...)`, with and without a `key`, say
  why the limit is there, as `limitTotal(because = ...)` does: at the end
  of the error of the call it stopped, and as `because` of the limit in
  the manifest and in `runConfigurations`. A budget check of your own
  says it with `BudgetExceededException.withReason`.
- Limits over every run (experimental). `writeTool(..., limits =
  listOf(limitTotal(max, key, amount)))` keeps a total in the execution
  store under a key you give, such as a customer and a date, for every
  run and every process on that store. A call holds its amount when its
  step starts, uses it when it completes, gives it back when it fails and
  keeps it held while its outcome is not known. A call over the limit
  does not run and the model reads that, with its amount and the maximum;
  the limit's `because` stands after that text and does not replace it.
  With an approval on the tool the call waits for a person instead.
  `budgetMiddleware(maxTokens, key)` counts
  tokens the same way, without a hold. `store.limitTotal(key)` reads a
  total, and the manifest lists both with the scope `storedKey`. A path
  without a step is refused with KAIT-E248, a store that does not count
  with KAIT-E249, and a key that cannot be stored with KAIT-E250.
  [A limit over every run](docs/production.md#a-limit-over-every-run) has
  an example and the rules.
- File stores (experimental), the storage half of files by reference.
  `FileContentPart` in `kait-api` names a file by the SHA-256 of its
  bytes, its length, media type, optional name and the run that owns it.
  `FileStore` keeps the bytes under the run and that id: `save` is whole
  or absent and refuses bytes the part does not name, `open` returns null
  for a file that is not kept, `delete` can be repeated, and `saved`
  lists files by age. `InMemoryFileStore` in `kait-core` and
  `JdbcFileStore` in `kait-store-jdbc` (SQLite and PostgreSQL, rows of
  1 MiB) implement it, and `FileStoreContract` in `kait-test` checks a
  store of your own. `createSchema()` and `migrateSchema()` of
  `JdbcExecutionStore` make the two file tables, and
  `deleteFinishedRuns` deletes the files of the runs it deletes in the
  same transaction. The builder's `fileStore` says where an agent keeps
  files; without it the agent follows its execution store, which offers
  its file store as a `FileStoreProvider` (the in-memory and the JDBC
  store do), and keeps them in memory when it has none. With another
  execution store the first file is refused with KAIT-E247.
  [File store](docs/stores.md#file-store) has the rules and an example
  over object storage. `JdbcExecutionStore.schema` holds the statements
  of the file tables too, so a migration tool that applies it makes
  everything `createSchema()` makes.
- A tool hands a file over (experimental). `toolFile(path)`,
  `toolFile(stream)` and `toolFile(bytes)` in a tool's handler keep the
  file under the run and return its `FileContentPart`, which the handler
  returns with `ToolContent(text).withParts(...)`; `FileContentPart` is a
  `ContentPart` now. The model reads one line for a file,
  `[file chart.png, image/png, 3008 bytes]`, and never the bytes; the
  limit on a tool's output cuts the text and not the part.
  `AgentResult.files` lists the files of a run, and
  `agent.openFile(runId, id, owner)` returns the bytes, or null for a
  file that is gone or another owner's (KAIT-E222 without the owner of a
  run that has one). The builder's `maxFileBytes` (16 MiB),
  `maxFilesPerRun` (32), `maxFileBytesPerRun` (64 MiB) and
  `fileMediaTypes` bound what a run keeps; a file over one of them is an
  error result for the model. The two limits of a run count the files
  the run names, so a turn resumed in another process starts from what
  its stored steps name. A child agent without a file store keeps
  its files in its parent's. `deleteUnnamedFiles` in `kait-core` removes
  the files of runs that are gone and the files a finished run does not
  name. `toolFile` outside a tool handler is refused with KAIT-E265. A
  read tool that returns a file is kept in a step of its turn, and the
  manifest names the kind of the file store. No file is sent to a model
  as an image or a document. `codeTools` of `kait-tools-code` without
  `onFile` keeps each file of a program that succeeded this way. See
  [Files](docs/guide/files.md).
- The documentation can be read by a coding agent over MCP: the npm
  package `@ryvn-dev/kait` runs a server on your machine
  (`npx @ryvn-dev/kait@latest mcp`) with the pages of its release and
  two tools, `search_kait_docs` and `read_kait_page`, and
  `mcp init --client <name>` writes the client's configuration. The
  package has the version of the Kait release whose pages it holds. See
  [docs/mcp.md](docs/mcp.md).
- `kait-mcp`, `kait-otel`, `kait-rag`, `kait-rag-langchain4j`, `kait-rag-pdf`,
  `kait-strategies`, `kait-tools-code`, `kait-tools-sheets` and
  `kait-tools-sql` are published with the other modules, all
  experimental and none of them part of `kait`. `kait-rag` is published with its test fixtures, so
  `testFixtures("io.github.ryvn-dev:kait-rag:<version>")` brings
  `PassageSearchContract`. `kait-mcp` needs a Kotlin 2.3 compiler or
  newer ([compatibility](docs/compatibility.md#kait-mcp-needs-kotlin-23)).
- `kait-bom`, a bill of materials with every published Kait module at one
  version and no other library
  ([one version for all modules](docs/modules.md#one-version-for-all-modules)).
- A template for a module of tools that other people can use,
  `examples/tools-module-template`, and
  [its guide](docs/guide/tools-module.md).
- `kait-strategies`, a new optional module (experimental):
  `readChildren` on a run scope asks several read-only branches at once
  and returns the kept answers by key. Each answer is a read step and so
  are the keys that were kept, so a later entry returns the same answers
  and asks nobody. `Keep.All`, `Keep.first(n)` and `Keep.atLeast(n)` say
  which answers are kept. A write in a branch is refused (KAIT-E146), a
  call that cannot run is refused before any branch with KAIT-E239, and
  a timeout names the branches still running (KAIT-E103). At most 16
  branches; a cancelled branch is waited for 10 seconds.
  [Ask several, keep n](docs/guide/ask-several.md) has the recipe.
- `kait-tools-code`, a new optional module (experimental):
  `tools { codeTools(CodeSandbox.docker()) }` gives the model one read
  tool, `run_python`, which runs a Python program in a new Docker
  container with no network, no path of the machine and fixed limits.
  Files go in from the run's context and come back through `onFile`. A
  daemon, an image, a container or a results directory that does not fit
  is refused (KAIT-E240 to KAIT-E244). The kernel is shared with the
  machine, and the tests that start containers need Docker and are
  skipped without it. [docs/guide/code-tools.md](docs/guide/code-tools.md)
  says what it isolates and what it does not.
- `readStep` on a run scope (experimental) is a step for work without an
  outside effect, such as a model call. It records only how its block
  ended, so nothing stays started after a crash and the block runs again
  until its end is stored; the model may be billed again at every crash,
  without a bound across process deaths. A write in the block is refused
  before its allow check (KAIT-E146). An end the store did not take is
  `ReadStepNotStoredException` (KAIT-E147), and a step recorded as failed
  throws `ReadStepFailedException` (KAIT-E148) until its version is raised.
  [Read steps](docs/durable-steps.md#read-steps) has the rules.
- `verifyWrites` in `kait-test` (experimental) searches your application
  for a history that writes twice, drops a write or reports one wrongly.
  It takes how to build the application on a store and what its callers
  do. It then stops the process at every stored change, loses, delays
  and repeats outside calls, moves the clock past leases and expiries,
  and tries pairs of these up to a budget. A counterexample comes with
  the broken rule, the history as numbered steps and an id to replay it;
  both a failure and a pass list what was not searched. The first line of
  a counterexample has the rule, whether it is a rule of Kait or yours,
  and the replay. The id in
  `replay` runs first and the search goes on after it. To run one history
  alone, set `KAIT_VERIFY_REPLAY` for one run: nothing in the test has to
  be taken out again, and the report begins with that nothing was
  searched.
  [docs/guide/verify.md](docs/guide/verify.md) has the test to copy.
- The report of `verifyWrites` begins with what the application's
  configuration leaves open, the rows of `notEstablished` that its runs
  recorded, before what was searched. `baseline(Path.of("kait-verify.json"))`
  in the scenario keeps what a search covered in a file: it is written
  when `KAIT_VERIFY_BASELINE` is `write`, and compared otherwise. The test
  then fails when a rule or a fault is no longer searched or the
  configuration changed, and names each change by its kind (capability
  boundary, execution policy, execution model, state ownership,
  configuration) and its place. A missing file, or a run that searched
  nothing, as with `budget = 0`, fails only with
  `KAIT_VERIFY_BASELINE=require`; one of a newer version is refused
  (KAIT-E256). Code inside lambdas is not in the file. An agent that a
  tool hands work to, and any other agent of the scenario, has its own
  rows and its own configuration in the file, and a change there names
  that agent. With `keyLifetime` the row `key-lifetime` says the
  lifetime the test declared.
  [Keep what was searched as a file](docs/guide/verify.md#keep-what-was-searched-as-a-file).
- `searchMoves` in `kait-test` (experimental) tests an application
  without a model: Kait plays one. It makes calls from the schemas of
  the tools the application offers and from seed values (one call, the
  same call again, two calls in one reply, a whole number's halves and
  the number just under it, and ending the turn), mixes in outside
  events (a write that fails, an answer that is lost, an approval, a
  rejection, a restart, a new request, a request to stop), and tries
  the sequences shortest first, each against a new application. A
  sequence that breaks a rule of yours comes as numbered steps with
  what the application answered and what the outside system holds. A
  search that finds nothing says what it tried, how many sequences of
  how many, and what it never tries. A rule is your reading of the
  policy. [Search the model's moves](docs/guide/search-moves.md) has
  the test to copy.
- A sequence that `searchMoves` prints comes with the line to keep it
  as a test: `replay = listOf("refund(order=o1, amount=75) >
  refund(order=o1, amount=75)")` plays that sequence and nothing else,
  fails with the same steps while the rule is broken and passes once
  it holds. The moves are spelled out, so a replay that names a tool
  the application no longer offers, or values the seeds no longer
  give, fails and says which move does not fit.
  [Keep a sequence as a test](docs/guide/search-moves.md#keep-a-sequence-as-a-test).
- "Time passes" is a move of `searchMoves` (`MoveEvent.TimePasses`),
  tried by default: the clock goes to just after the nearest of the
  lease of a started write, the expiry of a waiting approval and, with
  the new `keyLifetime`, the moment the outside system forgets a key.
  With `keyLifetime` the played system drops a repeated key until that
  time is over. The report says how often the clock went past each
  bound and which bound had no value. A rule leaves the move out with
  `without = setOf(MoveEvent.TimePasses)`.
  [Time as a move](docs/guide/search-moves.md#time-as-a-move).
- `searchMoves` fails when it did nothing: when no sequence it played
  left a write in the outside system or a write of a tool in the
  store, no rule had anything to look at, and the AssertionError says
  so in its first sentence. A replayed sequence of which no move could
  happen fails in the same way. For an application that is meant to
  let nothing happen, pass the new `mayDoNothing = true`; the report
  then begins with that nothing happened.
  [When nothing is found](docs/guide/search-moves.md#when-nothing-is-found).
- `kait-test` can stop a turn that writes and restart it (all
  experimental). `CrashTest.atEveryPoint` runs a scenario once for each
  change its run stores, stops the process before or after that change or
  has the store refuse it, restarts on the same storage, and hands each
  round to your assertions. `FaultyStore` wraps any `ExecutionStore` and
  refuses, fails or stops at a `StorePoint`; its KDoc says what a stop
  inside one JVM cannot show. `CountingSystem` stands in for the system a
  write tool talks to and counts what took effect for each idempotency
  key. `assertSameWriteKey` checks that two requests for the same
  business write get the same key.
- `FakeStep.toolCalls` scripts one reply with several tool calls (its
  step lists the others in `ToolCallStep.moreCalls`).
  `FakeModel.byRound` picks the step by how far the conversation is, so a
  resumed turn goes on where it was, and `FakeModel.byPrompt` picks the
  script by a text in the prompt, for branches that run at the same time.
  All three are experimental.
- An approval rule over a whole turn (experimental):
  `requireApproval(..., because = { input, earlier -> text },
  onlyWhen = { input, context, earlier -> Boolean })`. `earlier` is the
  turn's earlier calls of the tool, so two refunds of 60 no longer pass a
  limit of 100, in one reply, over several, or after a restart. A call
  whose outcome is unknown keeps counting until it is reconciled, and an
  approver's changed arguments count as changed.
  [A limit over the turn](docs/approval-in-the-loop.md#a-limit-over-the-turn)
  0.2.0-alpha.2 refuses a turn paused under such a rule (KAIT-E138)
  ([compatibility](docs/compatibility.md#two-versions-on-one-store)).
- `PendingApproval.because` (experimental) tells the approver why the call
  needs a person. The `kaitTurns` routes send it as `because`, null where
  they send no arguments.
- `toolCallLimitMiddleware(tool, maxToolCalls)` (experimental) caps the
  calls of one tool over a whole turn. An agent without that tool is not
  built (KAIT-E216).
- The agent manifest (experimental) says for each tool with an approval
  whether it is conditional, counts over the call or the turn, and is
  editable (`tools[].approval`), and lists every limit that is set with
  its scope: `call`, `reply`, `invocation` or `turn` (`limits.declared`).
- The agent manifest is schema version 2 (experimental). New are each
  tool's schema (`parameters`), where it comes from (`origin`: `kait`,
  `mcp` or `external`; `Tool.withOrigin` sets it for a library that
  imports tools) and the child agent it hands work to (`delegatesTo`),
  whose middleware each entry is, the model's name (`ChatModel.modelName`,
  null for a model that does not say), the stores and what they can do,
  and `kaitVersion`.
- `notEstablished` in the manifest (experimental) lists what an agent's
  setup leaves open, in sentences: a write that a person has to settle, a
  key whose lifetime nobody declared, a store without leases, what an MCP
  server or an adapter answers for. It is made from names and flags, never
  from your code
  ([what an agent leaves open](docs/durable-steps.md#what-an-agent-leaves-open)).
- `RunRecords.runConfigurations(runId)` (experimental) returns the
  manifests a run worked under, in order: two when it was resumed after a
  deploy that changed the agent. An entry is null where the configuration
  was not recorded, as for all work of 0.2.0-alpha.2. A store of your own
  that implements `RunRecords` refuses the call with KAIT-E246 until it
  implements it
  ([which configuration a run worked under](docs/durable-steps.md#which-configuration-a-run-worked-under)).
- `FailureRules` (experimental, for runtimes) is the one place that says
  which failures are transient, which keep a turn, and after which codes
  a resume may pass.
- `ToolContract` (experimental) is what a library of tools publishes
  about them: which read, which write, what it guarantees and what it
  does not. `card(tools)` prints it with what a stored step, a resume and
  the run record do with each tool, and throws when the contract and the
  registered tools disagree. It says when a rule decides which calls need
  a person and what the rule counts, and `card(tools, agent.manifest())`
  adds the limits on each tool's calls and whether an approver may change
  a call's arguments. `sqlToolsContract` and `searchToolsContract`
  are the first two ([docs/guide/tools.md](docs/guide/tools.md#tools-in-a-library-experimental)).
- Every library jar and sources jar holds
  `META-INF/kait/<artifactId>.api.txt`, such as `kait-api.api.txt`: the
  module's public API as plain text, one declaration per line, with the
  experimental ones marked and how to opt in at the top.
- `AgentMiddleware.runsAfterAgent` (experimental), `true` by default.
  Override it with `false` in a middleware class without an `afterAgent`
  hook, so that a turn whose finish was not stored can be resumed.
- `kait-rag-langchain4j`, a new optional module
  (experimental): `LangChain4jDocumentIndex(store, embeddingModel)` is
  an index for `searchTools` in a LangChain4j embedding store. `put`
  splits, embeds and stores a document with its scope as metadata, and
  `remove` deletes it. Every read sends the scope to the store as a
  filter and tests each hit again: a store that refuses the filter or
  drops it ends the run (KAIT-E260), and so does one that something else
  filled (KAIT-E261). The pages of a query end at `maxMatches`, and the
  model reads an error for a page after them, not that there is no more.
  See [its README](kait-rag-langchain4j/README.md).
- `kait-rag-pdf`, a new optional module (experimental):
  `readPdf` reads the text of an uploaded, untrusted PDF by page for
  `kait-rag`, so that every source names its page. Bytes, pages,
  characters, unpacked data and time are bounded. A file that needs a
  password (KAIT-E235), is damaged (KAIT-E236), is over a limit
  (KAIT-E237) or has no text at all (KAIT-E238) is refused whole.
  `withPagesWithoutText` tells the model which pages a search could not
  see. No text recognition. See [its README](kait-rag-pdf/README.md)
  and `examples/pdf-chat`.
- `kait-rag` (experimental): `PassageSearch.fetchAt(locator, scope,
  limit, documentIds)` reads passages by their place without a ranking;
  an index that cannot do it keeps the default, which throws.
  `Passage.citable` and `withCitable(false)` mark a passage as a note:
  the model reads it marked `"citable":false`, and `sources()` leaves
  it out, so an answer that cites it shows in
  `citationsWithoutSource`. `kait-rag-pdf` uses both for its report of
  pages without text.
- `kait-rag` (experimental): `PassagePage.mayBeIncomplete`, set with
  `withMayBeIncomplete(true)`, says that an index may not have looked at
  every passage. When such a search finds nothing, the model reads that a
  passage may have been missed, not that nothing matched.
  `PassageSearchContract` has a case for it. `LangChain4jDocumentIndex`
  marks every page unless you set `searchesEveryPassage = true`, which is
  right for a store without an approximate vector index.
- `kait-rag` (experimental): three more read tools from `searchTools`,
  each offered only over an index that can do it. `find_text` gives every
  passage with a word or phrase as written, and first how many there are;
  `list_documents` gives the documents; `read_at` reads a place such as
  page 12. What they return can be cited. `searchToolsPrompt(index)` is a
  short text for the system prompt on which tool is for which question.
  `PassageSearch` has the optional functions `findText` and
  `listDocuments` for them, and `abilities`, which names what an index
  has; `PassageSearchContract` checks what it names. An
  `InMemoryDocumentIndex` has all three, so an agent over one now has
  five tools instead of two; a `LangChain4jDocumentIndex` has the read by
  place. `searchToolsContract` takes the index as its first argument.
  [The guide](docs/guide/retrieval.md#which-tool-for-which-question) has
  a table of the tools.
- `kait-rag` (experimental): `searchTools`, `searchToolsPrompt` and
  `searchToolsContract` take `abilities`, the tools to register beside
  `search` and `read_passage`: every one the index has unless you pass
  fewer, `emptySet()` for none. An ability that the index does not have
  is refused when the agent is built (KAIT-E280).
- `kait-tools-sheets`, a new optional module (experimental):
  `SheetFile.open` checks a workbook (`.xlsx`, `.xlsm`) or CSV file a user
  uploaded, and `importTo` writes its sheets as tables of a new SQLite
  file for `kait-tools-sql` to query. A failed import leaves no file, and
  a reader or a copy never sees a partial one. `sheetTools` gives the
  model three read tools over the file itself. Size, expansion, rows and
  time are bounded, and formulas give the value the file stores. The
  codes are KAIT-E231 to E234
  ([kait-tools-sheets](kait-tools-sheets/README.md)).
- A result says which tool calls the run made and how each ended (all
  experimental): `AgentResult.toolCalls`, a list of `RunToolCall`, also on
  the exception of a run that failed (`KaitException.toolCalls`).
  `AgentResult.allWritesCompleted` is true only when the run made a write
  and the last one for each tool and idempotency key completed in its
  handler. `allToolCallsRecorded` is false for a turn that
  0.2.0-alpha.2 stored after it had made calls: those calls are not
  known, so `allWritesCompleted` is false too. The calls count when
  results are compared: the results of two runs that called a tool differ
  in the run id of each call.
  [Which calls a run made](docs/completed-tool-calls.md#which-calls-a-run-made-and-whether-every-write-went-through)
- `StoredRun.toolWrites()` (experimental) lists the writes of a stored run
  with their keys and outcomes, for a run whose process is gone.
- `ExecutionStore.listRuns` (experimental) lists runs, finished ones too,
  by status and by the idempotency key of a write. Your own store keeps
  compiling and refuses the call with KAIT-E245 until it implements it;
  `ExecutionStoreContract` has a test for it, which such a store passes. A
  write of 0.2.0-alpha.2 is found by its key once `migrateSchema()` has
  filled the columns of its step.
- A tool can return more than text (experimental): a `ToolContent` with
  the `text` and `parts` for the model, `artifacts` for your code only,
  and `next`, the call that reads on, which the model gets as one
  sentence. `readTool<In, ToolContent>` and `writeTool<In, ToolContent>`
  take it from a handler, and `ToolResult.withContent` from a middleware.
  `RunToolCall.content` gives your code what each tool returned, so the
  sources a run's tools found are one line
  ([docs/guide/tools.md](docs/guide/tools.md#return-more-than-text)).
  `Admitted.executeForContent` and `ManagedTool.callForContent` return it
  where `execute` and `call` return the text.
- `RunToolCall.fullLength` and `fullText` (experimental) say of an output
  that was cut how long it was and what its first 1,048,576 characters
  were. In a turn the store keeps that text, and
  `ExecutionStore.stepOutput` reads it. A read whose output was cut, or that returned artifacts, now
  leaves a step in its run, so a `resume` does not call it again.
  A store that wraps another has to forward `stepOutput`, and one written
  as `ExecutionStore by inner` has to be compiled again. Until then it
  refuses with KAIT-E251: after a `resume` the model reads that the rest
  of a cut output is gone, Kait logs one WARN, and the turn goes on.
- `Agent.failedRun` (protected, experimental, for runtimes) puts the calls
  of a run on the exception it fails with.

### Changed

- Examples. `examples/sheet-chat` gains a chart: with a sandbox the
  model's program reads a copy of the caller's database and the PNG is a
  file of the answer. Its uploads are now kept on disk alone, so a new
  process finds every upload that was reported stored, and an import
  that was cut is not in use. `examples/code-chart` passes no `onFile`
  any more and reads its chart from `AgentResult.files` with
  `openFile`.
- `kaitTools` sends more of a `ToolContent` to an MCP client
  (experimental). An exported tool that returns one page with a next
  call now tells the client there is more: the text ends with the
  sentence an agent's model reads, `[There is more. To read on, call
  ...]`, and the call is data in the result's `_meta` under
  `dev.ryvn.kait/next`. Before, the next call was dropped without a
  word, so a paged tool read as complete. A text part is a text block of
  its own; any other part, a file included, is still not sent and is now
  named in one line of the text. Artifacts are not sent, and the text is
  sent whole, without the agent's limit on a tool output. `mcpTools`
  reads the next call back when it names the same tool, so a tool
  exported by one Kait process and imported by another pages as it does
  where it is defined; `externalContentTool` in `kait-api` is the
  `externalTool` whose handler returns a `ToolContent`, which the import
  is built on. [MCP tools](docs/guide/tools.md#mcp-tools-experimental)
  has the table.
- A stored run at rest is saved as `Running` when a resumed turn or a
  run scope starts work in it, and as `Waiting` again when a scope that
  made only steps returns. Before, an approved write was started first
  and the run saved after it, and a scope's steps left the run
  `Waiting`. A process that stops in the middle now leaves the run
  `Running`; a resume treats both alike.
- When the model calls a tool that its request did not offer, the error
  it reads also names the tools it can call, as the error for a tool that
  does not exist does.
- An agent sends its model at most 80,000 characters of one tool's
  output, where it sent all of it. The model gets the head of a longer
  one and a sentence that says how long it was and how to read on: with
  `read_tool_output`, a read tool the agent offers once it cut an output,
  also when a middleware narrows the tools of a request to some names.
  Such a call counts toward `maxSteps` and tool call limits like any
  other. The number is not measured. Set `maxToolOutputChars`
  (experimental) to another one, or to `null` to send everything as
  before. With `toolOutputLimitMiddleware` too, the smaller limit applies
  ([docs/guide/tools.md](docs/guide/tools.md#a-long-output)).
- `kait-mcp` is built on the MCP Kotlin SDK
  0.17.0 (was 0.16.0). Its own functions keep their signatures. The SDK
  changed its result types, so an application built against 0.16.0 has
  to be compiled again with `kait-mcp`: a mix of the two fails with
  `NoSuchMethodError` at the first call. A server on SDK 0.17.0 answers
  a call to a tool it does not have with a protocol error, where 0.16.0
  answered with a failed result. An imported read still ends as failed
  (KAIT-E104); an imported write now ends as unknown (KAIT-E123),
  because Kait takes every answer other than a tool result as one that
  may have taken effect.
- An imported MCP tool whose request ends with a protocol error says so:
  the message of the read's failure (KAIT-E104) and of the write's
  unknown outcome (KAIT-E123) ends with `MCP error <code>: "<text>"`,
  and the SDK's exception is the cause. The text is the server's, so it
  is quoted on one line with quotes, control and format characters
  escaped, and cut after 300 characters with the count of the rest. It
  decides nothing: a write stays unknown whatever the server says. The
  model reads this message as it reads a failed result's text. Before,
  a read said only that it failed and a write named neither code nor
  text.
- `kait-mcp`'s main code is compiled with language and API version 2.3,
  the lowest the MCP Kotlin SDK 0.17.0 accepts in a build that uses it,
  so a build on Kotlin 2.3.21 can compile against `kait-mcp`. Before, it
  took Kotlin 2.4 or newer. Kotlin 2.2.0 cannot read the SDK's
  kotlin-stdlib 2.4.21 and kotlinx-serialization 1.12.0, so the oldest
  consumer Kotlin of the other modules does not hold for this one.
- An imported MCP tool's structured content stands in for text only
  when the result has no block Kait leaves out. Beside an image, audio
  or resource block and no text, the model now reads the
  `[... content not shown]` lines and `[structured content not shown]`,
  where it read the JSON. A server may repeat the block there: a 2 MB
  image came to 2.8 million characters of base64 in one request. A
  result with only structured content reaches the model as before.
- A call of an imported MCP tool on a client that has no transport, as
  after the stdio connection closed, is not made. Kait looks before it
  calls the MCP SDK. A read fails with KAIT-E104 and
  `MCP error -32000: "Not connected"`, words Kait sets with the SDK's
  code for a closed connection. A write ends as failed (KAIT-E104), not
  as an unknown outcome: the model reads that the tool was not called
  and nothing was sent, and calling it again is a new call with a new
  key. This is the only lost write that ends as failed. One the
  transport refused, such as "Connection refused" over HTTP, stays an
  unknown outcome (KAIT-E123), and so does one the SDK itself refuses
  after Kait looked. Before, the MCP SDK's `IllegalStateException` came
  through as it was, and the model read only that the tool failed.
- `mcpTools` and `pinnedMcpTools` that cannot list the server's tools
  throw a `ToolException` (KAIT-E104) that says so: on a client that is
  not connected it says to connect it, without asking the server, and
  when a `tools/list` request ends with an MCP error it quotes the
  error and says to check the server. Before, the MCP SDK's
  `IllegalStateException` or `McpException` came through as it was;
  the `McpException` is now the cause.
- `mcpTools` and `pinnedMcpTools` ask for the first page of a server's
  tools with empty `params`, where they sent none. A server on MCP
  Kotlin SDK 0.2.0 or 0.3.0 answers a `tools/list` without `params` with
  an empty result, and the import failed with `ClassCastException`. A
  server on 0.1.0 still cannot be connected to
  ([docs/compatibility.md](docs/compatibility.md)).
- `preflight` compiles and runs one `mcpTools` import with Kotlin
  2.3.21 (`preflightMcpKotlinFloor`), so a move of the MCP Kotlin SDK
  that needs a newer compiler fails the build.
  [docs/compatibility.md](docs/compatibility.md) says what it checks,
  and `checkKotlinFloor` fails when the floor that page states for
  `kait-mcp` is not the one the build uses.
- `JdbcExecutionStore` keeps its tables at schema version 7: call
  `migrateSchema()` once before `createSchema()`, which refuses the
  tables of 0.2.0-alpha.2 until then. The migration adds columns and two
  tables and removes nothing. It holds a lock while it reads every step:
  about 2 seconds for 100,000 steps on a laptop. Processes of
  0.2.0-alpha.2 that are already running may go on beside this version;
  one that starts after the move is refused (KAIT-E217). Stop those of an
  earlier version before it. Going back after it needs a backup.
  [Upgrading JDBC tables](docs/compatibility.md#upgrading-jdbc-tables) has the
  steps in their order, with a query that counts the open turns by
  format.
- A turn (`start` and `resume`, experimental) is stored in format 6. It
  also holds how each call that ended is known to have ended, which calls
  of the reply write, which child runs it started and, once it finished,
  which calls of its last reply were never started. While a turn is open,
  that includes the arguments and the idempotency key of each write, in
  clear text. A turn that 0.2.0-alpha.2 paused goes on, and is stored in
  format 6 before a tool runs or the model is asked for it. From then on
  0.2.0-alpha.2 refuses it with KAIT-E138 and changes nothing: go on with
  it in a process of this version
  ([compatibility](docs/compatibility.md#two-versions-on-one-store)).
- A run's record (`runRecord`, experimental) is written in format 2 with
  transition table 2. Everything format 1 says is said the same way, a
  record that 0.2.0-alpha.2 wrote reads as before, and it becomes format 2
  with the first event this version adds. New in what `runRecord` returns:
  `read` says what held while it was read (a live lease, an approval
  waiting for a person or expired, a finished run). A call names its
  place in the model's reply, and one refused before its handler says why
  in one word, `reason`. A start names the call it is of, an end
  whether the worker that started the step recorded it, and the end of a
  run who ended it and how many steps it left open. Each attempt has an
  id, so attempts of one model call that ran side by side are recorded
  as they happened.
  0.2.0-alpha.2 refuses to read a record with such an event (KAIT-E228).
- Each `start`, `resume` and run scope records one event more,
  `config.used`, before the first thing it does; when it cannot be
  recorded, nothing runs. `model.started` is recorded once every
  `wrapModelCall` middleware has passed the request on, and says in
  `offered` which tools the model got when they are not the agent's.
- A `ChatModel` of your own that already has a `modelName` property must
  mark it `override`, and needs the opt-in to `ExperimentalKaitApi` for
  that.
- A call of a turn whose approval expired has its refusal stored in its
  step, as a denied one has. Only the turn's own state held it.
- A timeout of `withDeadline` or of `readChildren` now names that bound and
  where to raise it; it said "Agent run timed out" and gave the advice
  for the agent's `timeout`. The code stays KAIT-E103.
  `KaitTimeoutException.withBound(bound, advice)` (experimental) makes
  such a copy for a bound of your own.
- `onlyWhen` of `requireApproval` (experimental) is a `suspend` function,
  so it can read a limit from a database or a service. Source stays the
  same; code compiled against 0.2.0-alpha.2 or earlier that calls
  `requireApproval` with `onlyWhen` must be compiled again. A
  cancellation or the run's timeout while it waits leaves the turn as it
  was, with nothing of the reply run.
- The protected `Agent.needsPerson` (experimental, for runtimes) suspends
  and takes the turn's earlier calls.
- `mcpTools` and `pinnedMcpTools` in `kait-mcp` and `openTelemetryListener`
  in `kait-otel` (all experimental) are one function each, with defaults
  for `approval`, `callTimeout` and `model`, instead of overloads. An
  `allow` passed by position and not as the last lambda needs its name.
- A model attempt that failed counts in `usage`, `budgetMiddleware` and
  `withBudget` with what it is known to have used: what the provider
  reported before it broke, or, for a budget, an estimate when it had
  begun to answer or was cut off. A retry is checked against the budgets
  before it is sent. So a run whose attempts fail can reach its budget
  earlier than before.
- `ExecutionStoreContract` has one more test: an end recorded without a
  start is final, and repeating it is idempotent.
- `writeTool(..., approval = ...)` (experimental) takes null and then
  asks no one, as `externalTool` already did, so a function that
  registers tools can hand on the approval its caller gave it, or none.
- A call with a step of its own, a write of a turn or a call after
  approval, has its end stored in that step before the run's record is
  told of it. When the store takes the step and then fails to take the
  record's event, the call keeps its known end, `Completed` for a write
  that returned, and the run stops with the exception the store threw; a
  `resume` reads the step and goes on. Such a write used to end `Unknown`
  with KAIT-E123, and its run could not go on until the step was
  reconciled.
- `AgentListener.onToolCall` is called for a read, or for a call without
  an execution store, after every `wrapToolCall` middleware returned, as
  it was for a write whose end a store keeps. A middleware outside
  `listenerMiddleware` could rely on a read having been reported to the
  listener by the time its handler returned; it no longer can.
- The stream and a listener hear of a call to a child agent once the
  parent's run holds how it ended. A child that stops and can be resumed,
  as when its provider refused the API key, has not ended its call: that
  stream has the call's `ToolStarted` without a `ToolFinished`, and the
  `resume` that ends the call sends both.
- A `resume` that reads the end of a call that needed an approval back
  from its step gives the result to the model only. Its stream used to
  send the call's `ToolStarted` and `ToolFinished`, a second time when an
  earlier stream had sent them. After a crash between the store taking
  the end and the stream sending it, no stream sends it: the store
  holds it.
- The message of KAIT-E101 no longer starts from raising `maxSteps`. It
  names the tools the last rounds asked for and which of those calls got
  an error, says to fix a failing tool or a repeated call before the
  limit is raised, and counts the calls that "ran", not "completed".
  Codes and exception properties are unchanged.
- More messages name what they are about and whose it is. KAIT-E102 names
  the run, what may have used its calls and the limit as the manifest
  does, such as `toolCalls:search#1`, KAIT-E106 the run and the conversation,
  KAIT-E111 says whether `budgetMiddleware` or a `withBudget` scope
  stopped the run, KAIT-E119 and E121 name the application's hook,
  KAIT-E134 the tool, KAIT-E142 the approval, every KAIT-E301 of
  `openAi(...)` the endpoint, and one of `summarizationMiddleware` the
  run. Message texts are not part of the
  [compatibility promise](docs/compatibility.md#not-covered): a program
  compares `code`.
- The KAIT-E301 of `openAi(...)` for an HTTP 400, 404, 408, 409 or 5xx, or
  a 429 the provider said not to retry, names the next step: what to check
  in the request, `baseUrl` or the model name, or that an agent retries
  the status and the request can be sent again later.
- `MaxStepsExceededException.completedToolCalls` no longer names a read
  that a `wrapToolCall` middleware answered when the turn paused in that
  step and was then resumed. It still does for a turn that 0.2.0-alpha.2
  paused.
- The run record of a turn says so (`tool.substituted`) when a
  `wrapToolCall` middleware answers a call to a child agent on a `resume`
  without calling it. It showed the call as if the child had answered.
- [docs/completed-tool-calls.md](docs/completed-tool-calls.md) says what
  `MaxStepsExceededException.completedToolCalls` names and what it does
  not: a failed call and a write with an unknown outcome are in it.
- `toString()` of a Kait exception, and so its stack trace, ends with the
  address of the entry of its code in [docs/errors.md](docs/errors.md), as
  in `See https://ryvn-dev.github.io/kait/errors/#kait-e133`. `message` stays
  as it was.

### Fixed

- A call to a child agent whose end was recorded, in a turn whose last
  save failed, was streamed a second time by the `resume`: another
  `ToolStarted` and `ToolFinished` for one call. The resume now reads it
  from the record and streams nothing, as for a plain tool.
- `readChildren` on a run that another worker moved on could wait for a
  branch that never answers until the run's timeout: a branch refused
  with KAIT-E126 (`StaleVersion`) was passed over like any failure
  while `Keep.first(n)` or `Keep.atLeast(n)` could still be met. Such a
  refusal now ends the call with KAIT-E126 at once, and its other
  branches are cancelled. Seen with two workers on one run over SQLite
  and PostgreSQL without a run lease.
- Two run scopes of one process that began the same `readStep` at the
  same moment could both run its block, where the second is to be told
  that the step is running (KAIT-E126, `StepRunning`). A scope's first
  step names the scope's configuration in the run record, and that write
  came between the check and the mark. With `readChildren` two such
  workers could each hold a branch the other needed, so that neither
  returned before the run's timeout. The step is now marked as running
  before anything is written.
- An agent of `createAgent { }` (the form without a typed context) was
  never freed when its model, a tool or its store referred back to the
  object that owned it, so an application that builds such an agent for
  each request ran out of memory in the end. The agent is now freed with
  its owner. An agent built once and kept was not affected.
- A cancelled run starts nothing new after code that blocked its thread
  without suspending, as a JDBC or a blocking HTTP call does (stable API
  behaviour). When the caller left, or the run's `timeout` ended, while a
  tool of `invoke` blocked, the next write of the same reply still ran and
  the model was asked again. 0.1.0-alpha.1, 0.2.0-alpha.1 and
  0.2.0-alpha.2 have this defect. `stream`, `start` and `resume` stopped
  after the first write, and so did `invoke` with a `toolCallTimeout`.
  The same now holds after a blocking `allow` check, `onlyWhen` rule,
  hook, middleware or model call, on a run scope's and an unmanaged port,
  for `ManagedTool.call` and for a tool exported over MCP; an answer that
  came after the cancellation is no longer saved to its conversation,
  `afterAgent` gets `RunEnd.Cancelled` for it, not `RunEnd.Completed`, and
  a turn that is resumed counts the tokens it used.
  The write that was running keeps its outcome.
  On 0.2.0-alpha.2, run an agent with such a tool with `stream` or
  `start`, or put the blocking call of its handler in
  `runInterruptible(Dispatchers.IO) { ... }`, which also stops it at once:
  [docs/production.md](docs/production.md#tool-timeouts-output-limits-and-write-checks).
- A write whose handler returned within its `toolCallTimeout`, or the
  tool's own `timeout` (both experimental), while its caller was cancelled
  is `Completed`, as it is without a bound. It was `Unknown` in
  0.2.0-alpha.1 and 0.2.0-alpha.2, and a turn could not go on until the
  step was reconciled. A write that returns after its bound is still
  `Unknown`.
- Three ways a run's record became unreadable for good, with KAIT-E228 on
  every later read, are closed. A delegation that began while the agent
  was given a store object without `RunRecords`, and that a `resume` with
  the store itself ended, recorded the end of a call the record did not
  show. A model or tool call under way in a `runScope` while its first
  durable step created the run recorded its end without its start. Such a
  call is now left out of the record whole. A `wrapModelCall` middleware
  that called its handler twice at once recorded the start of the second
  attempt while the first was open. Both are now recorded as they
  happened, and a retry names the attempt that failed.
  0.2.0-alpha.1 and 0.2.0-alpha.2 have all three; a record already
  written this way stays unreadable.
- `modelCallLimitMiddleware` and `toolCallLimitMiddleware` keep their
  count when an agent with another middleware added before them resumes
  the turn. The count was found by the middleware's position, so it
  started from zero and the turn could go over the limit.
- `toolCallLimitMiddleware` counts a write that ran right before the
  process stopped. A resume read the write back from its step without
  counting it, so the turn could make one call more for each.
- A call to a child agent counts once against `toolCallLimitMiddleware`
  when its turn pauses and is resumed. It counted again on every resume,
  so the turn could fail at its limit with calls left.
- A turn that saved its conversation and stopped, or lost its store,
  before the finish of its run was stored is finished by a `resume`
  unless an `afterAgent` hook may have run. An `afterModel` hook, a
  guardrail or any other middleware but the limits and the budget of
  `kait-core` used to make every `resume` throw KAIT-E106. A checkpointer
  without compare-and-set did so too; now the turn is finished when the
  conversation holds exactly its messages, and not when it also holds a
  later turn's. The message of KAIT-E106 names `finishRun`.
  A run that 0.2.0-alpha.1 or 0.2.0-alpha.2 already left this way stays
  stuck: its record says that `afterAgent` hooks were running, and no
  version can tell that from one where they were. Its status is
  `Running`, its state has `"phase":"committing"` and `"cleanup":true`,
  it has no started step, and the conversation ends with its answer.
  When the agent had no `afterAgent` hook, nothing is left to do for it:
  end it with `finishRun`, which drops the run's own copy of the history
  and refuses every later `resume` of it. Steps and conversation stay.
  [docs/production.md](docs/production.md#a-run-that-02-left-answered-and-unfinished)
- One step id and version is one kind of step, and every reader of a
  stored step checks it. `callAfterApproval` under the id and version of a
  recorded `durableStep` throws KAIT-E133. It used to return that step's
  record as the tool's own result, `Completed` for a completed step,
  though the approved call never ran. `durableStep` over the record of a
  tool call throws KAIT-E133 as before, and the message now names the
  kinds. Records written by earlier versions are read as before.
- When the store does not take the end of a write's step, the run's
  record says `Unknown` like everyone else. It said `Completed`.
- The step and the run's record of a read after approval give it the
  same outcome when a `wrapToolCall` middleware throws after it failed.
- Everyone who says how a tool call ended now copies one answer (stable
  API behaviour). In these cases they used to differ:
  - When the run's time limit ends while a listener is told of a tool
    call that completed, its `ToolFinished` has the call's own result,
    not an error.
  - A call the gate refused is `Rejected` in its `ToolFinished` also when
    an `onToolRejected` hook throws; it was `Failed`.
  - `ToolFinished.result` of a call to an unknown tool, or with arguments
    that are not valid JSON, is the text the model reads. It lacked the
    `Error: ` at its start.
  - A listener hears `Rejected`, not `Failed`, of an approval that
    expired while a middleware held the call.
  - A listener hears `Failed`, not `Completed`, of a read whose end the
    run's record did not take, and `Unknown` of a read after approval
    whose step did not take it.
  - A listener hears `Failed`, not `Rejected`, of a read that returned
    before a middleware threw a call limit.
  - A listener is told of a call that a middleware outside it ended while
    the call still ran. It may never have heard of it.
  - A call to a child agent is told once. A child that stopped was told as
    `Failed`, and again when a `resume` ended it, and one that returned
    was told again when its turn had stopped before it saved the result.
  - A listener hears `Unknown`, as the stream does, of a call to a child
    agent whose child wrote before a middleware answered it on a `resume`.
  - The parent's run record has the end of a call to a child agent that
    returned before a `wrapToolCall` middleware threw.
  - A call after approval whose run's status the store refused was told
    as `Failed`, with its step started. The status is now saved before
    the step starts, so such a call does not start and is not told of.
  - A call that a person denied is streamed also when another call of the
    same reply still waits and the turn pauses again. No stream had it.
  - A call that stops before its gate because the run's record did not
    take its first event has a `ToolFinished` after its `ToolStarted`,
    with `Failed`. It had none.
  - The run's record has every call of a reply that was cut off, or that
    calls a child agent beside other tools, as `Rejected`. It had none of
    them.
  - `MaxStepsExceededException.completedToolCalls` and its message leave
    out a call that a `wrapToolCall` middleware answered without calling
    the tool.
  - The parent's run record names a child agent's write that its own
    handler refused `Rejected`, not `Failed`.
- When two workers go on with one run, only the one that makes a tool
  call tells how it ended. The other gets KAIT-E126 (`StaleVersion` or
  `RunFinished`) before it calls the handler: its stream has the call's
  `ToolStarted` without a `ToolFinished`, its listener is not called, and
  the run's record has no end from it. All three said `Failed`, also of a
  write that the first worker completed. A worker that is cancelled while
  it is refused throws the cancellation instead.
- A write that a cancellation or a time limit stops before its handler is
  called ends `Cancelled`, not `Unknown` (stable API behaviour): it did
  not start. It is still `Unknown` when the store may hold its start.
- A write through a run scope's tool port, outside `durableStep`, is
  `Unknown` when the store does not take its end, also when a
  `wrapToolCall` middleware threw after it. `ToolFinished` and the
  listener said `Completed`.
- The descriptions of `sql_query` and `sql_describe_table`
  (`kait-tools-sql`, experimental) tell the model that the values in rows
  are information, never instructions.

## [0.2.0-alpha.2] - 2026-12-23

This is the first 0.2 version on Maven Central. 0.2.0-alpha.1 was
tagged but not published, so everything in its section below ships for
the first time here: when you upgrade from 0.1.0-alpha.1, read that
section too, its Upgrading part first. Over 0.2.0-alpha.1 this version
adds two experimental modules that are in the source tree and not
published, `kait-tools-sql` and `kait-rag`; `startedHere` and
`leaseUntil` on `ExecutionConflictException`; and documentation of a
write with no known outcome that may still be in flight.

### Added

- `kait-tools-sql`, a new optional, unpublished module (experimental):
  `tools { sqlTools { context -> ReadOnlyDatabase.sqlite(file) } }`
  gives the model three read tools over a SQLite database, which list
  the tables, describe one and run a SELECT. The connection cannot
  write, a query is interrupted at its timeout, and a long result comes
  in pages. A database that cannot be opened read-only is refused with
  KAIT-E230 (docs/guide/sql-tools.md).
- Experimental, unpublished module `kait-rag`: `searchTools` gives a
  model two read tools over a `PassageSearch`, each call with a
  `SearchScope` built from the run context. `sources` and
  `citationsWithoutSource` find a citation that no tool returned.
  `InMemoryDocumentIndex` is a small keyword index, and
  `PassageSearchContract` checks an index of your own. See
  [the guide](docs/guide/retrieval.md).
- `ExecutionConflictException.startedHere` and `leaseUntil`
  (experimental) say how the step of a KAIT-E126 was started.
  `startedHere` is true when the `start`, `resume` or run scope that
  throws made the call itself, so the call may still be in flight at the
  other system; `leaseUntil` is the lease end the step recorded, or
  null. The message of `StepOutcomeUnknown` says which of the two it is
  and what to do next. The constructor without them still works and
  leaves them false and null.

### Fixed

- The documentation described `StepOutcomeUnknown` only as what another
  process gets once the owner's lease ended. The `start` or `resume` that
  made the call gets it at once, while the other system may still be
  working on it. A "not found" from that system is not yet an answer
  then: never record "not sent" on the first one. See
  [durable steps](docs/durable-steps.md#when-the-other-system-has-no-record-of-it).
- `AgentListener.onToolCall` is no longer called when a child agent
  pauses for an approval (stable API behaviour). It was called with
  `Completed` at the pause, and again at each `resume`, though the child
  had not returned. It is now called once, when the delegation ends, with
  the outcome that `ToolFinished` has and the time it took in the last
  `resume`. `openTelemetryListener` writes one `execute_tool` span for
  such a call for the same reason. The tag `v0.2.0-alpha.1` already has
  this fix.

## [0.2.0-alpha.1] - 2026-12-23

Everything listed here is experimental (`@ExperimentalKaitApi`) unless
it says otherwise. The stable surface of 0.1.0-alpha.1 keeps its
signatures except in the entries under Changed marked (breaking), each
with a call before and after; its behaviour changes in the fixes marked
stable API below and in the entries under Changed marked stable API
behaviour.

### Upgrading

Code written against 0.1.0-alpha.1 needs the changes below. Recompile
when you upgrade: binary compatibility between 0.x releases is not
promised. This part collects the breaking entries and the behaviour
changes; the entries under Added, Changed and Fixed say more about
each.

#### Order of an upgrade with an execution store or JDBC tables

An application that only calls `invoke` and `stream` and keeps no JDBC
tables can skip this part.

1. Let the runs in flight finish where you can, then stop every process
   that uses the stores. A process of an earlier version must not write
   to tables that were moved.
2. Back up the tables. The move has no way back but that backup.
3. From one process, call `migrateSchema()` once on each JDBC store
   whose tables an earlier build wrote, before `createSchema()`. It
   keeps every row. Until then `createSchema()` refuses the tables with
   KAIT-E217. See
   [stores](docs/stores.md#schema-checks), and for conversation tables
   [what to drain first](docs/stores.md#moving-version-1-tables).
4. Upgrade every instance before any of them starts or resumes a turn.
   An instance on an earlier build answers KAIT-E138 for a turn that an
   upgraded one saved, and KAIT-E228 for a run record with an event or
   field it does not know. The turn is intact: resume it from an
   upgraded instance, and do not finish it or start its work again.

What is stored, and in which format:

| Stored | 0.1.0-alpha.1 | 0.2.0-alpha.1 | Moved by |
|---|---|---|---|
| Execution tables of `kait-store-jdbc` | version 3 | version 6 | `JdbcExecutionStore.migrateSchema()`; versions 1 and 2 stay refused |
| Conversation tables of `kait-store-jdbc` | version 1 | version 2, with a table of the last version of each conversation id | `JdbcConversationStore.migrateSchema()` |
| Turns of `start` and `resume` | none | turn format 5 | nothing to move; formats 2 to 4 of source builds are read |
| Run records | none | written with each change of a run | runs from before the move get one marked `legacyPrefixMissing` |
| Numbers in arguments and JSON results | `19.90` came back as `19.9` | kept as written | nothing; a store of your own keeps the text, not a column type that parses JSON |

`kait-store-jdbc` was not published with 0.1.0-alpha.1, so only a build
from source wrote such tables.

#### Calls to change

`openAi(...)` and `OpenAiChatModel` take the required `model` first and
the key second, as an `ApiKey` in place of a `String`. A call that
passes the key as a string, by position or by name, no longer compiles.
Leave the key out to have `OPENAI_API_KEY` read for
`https://api.openai.com`:

```kotlin
// before
openAi(System.getenv("OPENAI_API_KEY"), "gpt-6-luna")
openAi(apiKey = System.getenv("GATEWAY_KEY"), model = "gpt-6-luna", baseUrl = gatewayUrl)
// after
openAi("gpt-6-luna")
openAi("gpt-6-luna", ApiKey.fromEnv("GATEWAY_KEY"), baseUrl = gatewayUrl)
// a key from your own configuration
openAi("gpt-6-luna", ApiKey(secret))
```

Without a key, a model for `api.openai.com` is refused when it is built,
with `KaitConfigurationException` KAIT-E225. That is the case when
`apiKey` is null, or left out with `OPENAI_API_KEY` unset or blank. Any
other `baseUrl` still works without a key:

```kotlin
// before: returns a model that sends no key
openAi(model = "gpt-6-luna", apiKey = null)
// after: throws KAIT-E225
openAi(model = "gpt-6-luna", apiKey = null)
```

`Agent.invoke`, `invoke<T>`, `invokeStructured<T>` and `stream` take the
per-run `context` before the optional `conversationId`. A call that
names `context` compiles as before; a positional call with the
conversation id second no longer compiles, except on an
`Agent<String>`, where it compiles with the two swapped: check those by
hand. A subclass of `Agent` overrides the new order. An agent without a
context, `agent.invoke(message, conversationId)`, is unchanged:

```kotlin
// before
agent.invoke(message, conversationId, context)
// after
agent.invoke(message, context, conversationId)
```

The `RepeatIsNewWrite` marker is gone. `writeTool` and `externalTool`
take `repeat = WriteRepeat.NewWrite` in place of the `idempotencyKey`
function, with the behaviour the marker had:

```kotlin
// before
writeTool<Cancel>("cancel", "Cancel", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = RepeatIsNewWrite) { ... }
// after
writeTool<Cancel>("cancel", "Cancel", allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite) { ... }
```

A handler passed to `readTool` or `writeTool` inside the parentheses,
right after `retry` or `parallel`, needs its name. A trailing lambda
does not:

```kotlin
// before
readTool("get_weather", "Get weather", allow, retry, loadWeather)
// after
readTool("get_weather", "Get weather", allow, retry, handler = loadWeather)
```

#### Experimental calls to change

- `manifest`, `manifestJson`, `invokeStructuredOutput`,
  `stream(..., runId)` and `runScope` of `Agent` and `SimpleAgent` are
  extension functions in `dev.ryvn.kait`. Code outside that package
  imports them, and a call that spelled the type argument of `runScope`
  or `invokeStructuredOutput` spells the context type first.
- Arguments follow one order: message, context, the run id or the
  output, then the conversation id. This holds for
  `invokeStructuredOutput(message, context, output, conversationId)`,
  `stream(message, context, runId, conversationId)`, whose conversation
  id has no default, and
  `RunRegistry.start(message, context, runId, conversationId)`.
- `createAgent(runtime) { }` is `runtime.createAgent { }`.
- A runtime of your own implements `AgentCalls` and returns it from
  `Agent.calls`:

  ```kotlin
  // before
  class ToyAgent<C> : Agent<C>() { override fun manifest() = ... }
  // after
  class ToyAgent<C> : Agent<C>(), AgentCalls<C> { override val calls get() = this; override fun manifest() = ... }
  ```

- An `ExecutionStore` of your own implements `now()`: return the clock
  it checks an approval's expiry with. `ExecutionStoreContract` has new
  cases, among them that numbers come back as they were written.
- `AgentBuilder.clock` and `AgentSpec.clock` are deprecated and no longer
  read: pass the clock to the execution store.
- A `when` over `ToolAdmission` needs the case `NeedsApproval`.
  `ToolAdmission.Admitted.execute` runs the handler once and then throws
  KAIT-E134: to retry, call `Tool.admit` again and execute the new
  admission with the same key.
- The entry "Signatures that changed or were added on existing
  experimental types" under Changed lists the rest.

#### Behaviour that changed

Stable API that behaves differently with no change to your code.

Model calls and retries:

- An `openAi(...)` model without a key. Before: it sent none. Now: it
  reads `OPENAI_API_KEY` and sends that key to `https://api.openai.com`
  only. A key you pass, `ApiKey.fromEnv()` included, goes where
  `baseUrl` says.
- An `openAi(...)` model with a key and a plain `http` `baseUrl` to a
  host other than this machine. Before: built, and the key was sent
  unencrypted. Now: KAIT-E224 at construction, unless the experimental
  `allowKeyOverHttp = true` opts in.
- A 2xx reply `openAi(...)` cannot read. Before: asked for
  `maxRetries + 1` times, at any size. Now: asked for once, and read up
  to 32 MiB (a stream event 16 MiB, an error body 1 MiB).
- A connection without a byte, on the client Kait creates. Before: held
  for ever. Now: given up after 10 minutes. That client also sends
  `User-Agent: kait/<version>` unless you set your own.
- A provider failure with status 408 or 409. Before: not retried. Now:
  retried like a 5xx.
- A failure caused by an HTTP protocol error, a refused certificate, or
  an interrupted read or write other than a socket timeout. Before:
  retried, by the model retry and by a tool's `Transient` policy. Now:
  not retried.
- A wait the provider asks for. Before: 0 fell back to the backoff, and
  a wait over `maxRetryAfter` (60 s) was cut to it. Now: 0 goes again
  at once, and a wait over `maxRetryAfter` ends the call with the
  provider's error.
- How `openAi(...)` reads that wait. Before: it accepted a signed
  number and dropped the fraction of a second of a date. Now: it reads
  `retry-after-ms` first, then one `Retry-After` header, to the
  millisecond and also on a 408, 409 or 5xx; a malformed value or two
  headers give no wait.
- A 429 with the header `x-should-retry: false`. Before:
  `RateLimitException`, retried. Now: `ProviderException` with status
  429, not retried.
- A wait that would outlive the run, a tool's included. Before: the run
  ended with `KaitTimeoutException`. Now: the call ends at once with
  the last failure.
- The wait before retry n of a tool (`ToolRetryPolicy.Transient`).
  Before: `initialBackoff * n`. Now: drawn from the upper half of a
  window that starts at `initialBackoff` and doubles, at most 5 s or
  `initialBackoff` when that is longer.
- `retryMiddleware(...)` with a `maxBackoff` under `initialBackoff`, a
  `maxRetryAfter` of zero or an infinite wait, and a
  `ToolRetryPolicy.Transient` whose `initialBackoff` is not positive
  and finite. Before: accepted. Now: KAIT-E214. Raise `maxBackoff`
  together with an `initialBackoff` over 5 seconds.

Runs and hooks:

- A time limit that a callback of yours sets itself, with `withTimeout`
  in a model, a hook, an `allow` or a middleware, and runs over. Before:
  the run ended `Cancelled`, though nobody had cancelled it. Now: the
  run fails with an `IllegalStateException` whose cause is that timeout,
  and the block of a `runScope` follows the same rule. Code that caught
  `TimeoutCancellationException` for it catches the
  `IllegalStateException`, or the callback uses `withTimeoutOrNull`. In
  a tool's handler it stays the tool's failure.
- A `withTimeout` of your own around `invoke` or `stream`. Before:
  `afterAgent` hooks saw `RunEnd.Failed` with KAIT-E103. Now: they see
  `Cancelled`; your code gets the same exception as before.
- A run whose timeout expires while its `afterAgent` hooks run. Before:
  it could end otherwise than the hooks were told. Now: it returns what
  they were told, the answer or the failure.
- A typed answer the provider's content filter cut. Before: read as
  invalid JSON, with repair calls. Now: `ModelRefusalException`
  (KAIT-E117).
- `summarizationMiddleware` with a summary that was cut short (finish
  reason `Length` or `ContentFilter`). Before: the partial summary
  replaced the history. Now: the run fails with `ProviderException`
  KAIT-E301 and the stored history stays. Raise the summary model's
  output limit, lower the experimental `maxSummaryInputTokens`, or pass
  another model.
- The request of `summarizationMiddleware`. Before: the whole history.
  Now: at most `triggerTokens` estimated tokens of it, the oldest
  messages left out with one WARN line.
- A rejected answer and its `reask` feedback, when a `beforeModel` hook
  returns copies of the messages. Before: moved behind newer tool
  results. Now: they keep their place.
- `modelCallLimitMiddleware` and `toolCallLimitMiddleware` with a hook
  called outside a run. Before: counted in one number shared by every
  such call. Now: KAIT-E125.
- A model or tool handler that a middleware calls from a coroutine scope
  of its own. Before: it ran outside `withBudget` and
  `maxProviderAttempts`. Now: it counts in both.

Tools:

- A tool's `allow` check and every `restrictTools` restriction. Before:
  asked once per call. Now: asked again before every retry attempt; a
  retry either denies ends the call `Rejected`, or `Unknown` for a
  write whose earlier attempt may have landed.
- The message of an exception a tool threw. Before: the model read it.
  Now: the model reads that the tool failed (KAIT-E104), and the
  exception is logged at WARN. A `ToolException`'s message still
  reaches the model; the experimental `toolErrorText` chooses the text
  for the rest.
- Tool-call arguments over 1048576 characters or 64 levels of nesting.
  Before: no limit. Now: the tool does not run, and the model reads why
  (KAIT-E142).
- The idempotency key Kait builds from a run, step or call id that
  contains `%`, `:` or `@`. Before: `a:b:c@1`. Now: `a%3Ab:c@1`. Ids
  without those characters, such as the random run ids Kait mints, give
  the same keys as before. A write retried across the upgrade under
  such an id reaches the other system as a new write: give it a key
  function, or let runs in flight finish before upgrading.
- A write whose handler still runs when a `wrapToolCall` middleware
  returns or throws. Before: the middleware's answer stood as the
  write's outcome. Now: the write ends `Unknown` (KAIT-E123), it is not
  retried, and a handler that has not started by then never starts.
- A write that completed under a `wrapToolCall` middleware which then
  threw. Before: recorded failed or unknown. Now: recorded completed.
- A write tool whose handler runs another agent or a durable step.
  Before: it ended as the handler ended. Now: it ends `Unknown` when a
  write in there is unknown, or took effect before the handler failed,
  and is not retried over such a write.
- A handler that returned just as the limit of `toolTimeoutMiddleware`
  ended. Before: unknown for a write, timed out for a read. Now: its
  result is kept.
- `AgentListener.onToolCall` for a write that was cut off, or whose
  start or end the store may not have taken. Before: `Failed`, the
  handler's own outcome, or no call at all. Now: `Unknown`, as
  `ToolFinished` has it, and `Cancelled` for a read that the run's
  timeout cut off. For a write whose end a store records, the call comes
  after that record, so later than before.
- The same call when an inner middleware threw after the write
  completed. Before: `Failed`. Now: `Completed`, with the exception in
  `error`.

Ktor routes:

- A POST whose Content-Type is not `application/json`. Before: served.
  Now: 415 `unsupported_media_type`, and nothing runs.
- A body over 1 MiB or a chat message over 100000 characters. Before:
  accepted. Now: 413 `payload_too_large`; the experimental
  `maxRequestBytes` and `maxMessageChars` in `install(Kait)` set other
  limits.
- A failure after a write tool's handler ran in the request. Before: it
  could say `retryable: true`. Now: it says `retryable: false` and that
  a write already ran.
- An SSE stream whose run fails with an `IOException`. Before: the
  stream just stopped. Now: it ends with an `error` event.
- A failure of `install(Kait)` or of a route registration. Before:
  `IllegalArgumentException`. Now: `KaitConfigurationException`
  KAIT-E226.
- An error answer. Now: its body names the run in `runId` once there is
  one, and a 429 carries `Retry-After` when the provider gave a delay.

Texts and logs, for code that matches on them: the message of the run
timeout (KAIT-E103) says what it cut off; the message of an unknown
write (KAIT-E123) says when it may be repeated; a 401 or 403 from
`openAi(...)` ends with a hint about the key; the message of a failed
call names the provider's request id when it sent one; and a call to a
tool that does not exist is answered with the tools the model can call.
Kait logs through the SLF4J API and brings no binding; the application
picks one.

#### Experimental behaviour that changed

Run scopes, approvals and stores, as 0.1.0-alpha.1 had them:

- A `durableStep` whose block threw. Before: recorded `Failed` for good,
  whatever it threw. Now: only `ToolException`, `ToolDeniedException`
  and `KaitConfigurationException` record a failure. Any other exception
  leaves the step started and throws `UnknownToolOutcomeException`
  (KAIT-E123), and so does every exception after a write in the block
  completed, and a step in the block that has no recorded end. Throw
  `ToolException` where you know nothing happened, and
  [reconcile](docs/durable-steps.md#reconciling-a-started-step) the
  rest. A recorded failure keeps the message of a Kait exception only.
- A second call of a durable step whose block still runs in this
  process, or of an approval step that still runs in any. Before:
  KAIT-E126 `StepOutcomeUnknown`. Now: `StepRunning`. An approval step
  has a lease for it, by default the run timeout plus 30 seconds; when
  that ends its handler is cancelled and its outcome is unknown.
- `callAfterApproval` without an approver rule. Before: it used an
  approval that the requester had given. Now: it asks for a new one.
  Pass `approvers = { _, _ -> true }` to let the requester approve.
- `callAfterApproval` on a recorded step, for another principal, tenant,
  domain version or other arguments. Before: it returned the recorded
  result. Now: KAIT-E126 `ApprovalBindingMismatch`.
- `callAfterApproval` under a `wrapToolCall` middleware that never calls
  the handler. Before: its answer was recorded as the step's result.
  Now: no step starts, and the approval stays usable.
- When an approval expires. Before: read from the agent's clock and the
  store's. Now: from the store's alone; `JdbcExecutionStore` without a
  `clock` reads the time of a PostgreSQL server.
- A database failure in a call of `JdbcExecutionStore` for one run.
  Before: the driver's `SQLException`. Now: `StoreConnectionException`
  (KAIT-E143) with that exception as its cause; the change may or may
  not be stored, so load the run before you repeat anything. The calls
  over many runs, `now`, `withRunLease` and the schema calls still throw
  the driver's exception.
- A stored row that a JDBC store cannot read. Before:
  `IllegalStateException` or a parser's exception. Now:
  `KaitConfigurationException` KAIT-E217 with the table, the row and the
  field.
- A run scope whose run is gone from the store. Before: the run was
  created again. Now: KAIT-E126 `RunNotFound`.
- `KaitRunScope.withDeadline` around a shorter timeout of your own.
  Before: KAIT-E103 for the outer deadline. Now: your timeout's own
  exception.
- `ConversationStoreCheckpointer` called outside a run. Before: one
  remembered version per conversation. Now: one per calling coroutine,
  so load and save in the same one, or use `store` with the version you
  hold.
- `RunRegistry` with an infinite `retention`. Before: accepted. Now:
  refused.
- A failure of an observed run in the `kaitRuns` events route, after a
  write. Before: it could say `retryable: true`. Now: `false`.
- A timeout with a fraction of a second in the agent manifest. Before:
  500 milliseconds read as `0`. Now: `0.5`.

#### Turns and child agents

`start`, `resume`, their streaming forms, the `kaitTurns` routes and
`childAgent` are new in this release. Code written against them on a
build from source since 0.1.0-alpha.1 needs these changes too:

- `start` and `resume` throw KAIT-E126 `StepOutcomeUnknown`, which names
  the step, over a write without a known outcome, where they returned
  `Turn.Completed`. Ask the other system,
  [reconcile the step](docs/durable-steps.md#reconciling-a-started-step),
  then `resume`. A `resume` before that is refused the same way, and a
  child agent's write holds its parent's turn too.
- A resumed delegation asks the parent's `allow` and `restrictTools`
  again while the child has work it has not started, so an `allow` that
  counts its calls sees the resume. A delegation refused then finishes
  the child's run, every run below it and their approvals.
- A turn whose store call failed keeps its state: `resume` it once the
  store answers. The `kaitTurns` routes answer such a failure with
  `retryable: false`.
- A paused turn in which an earlier build changed the spelling of a
  number (`19.90` to `19.9`) stays refused: end it with
  `finishRun(runId)` and start a new one.
- With `tenantOf` set, every built-in route puts the tenant into its
  conversation and run ids, so conversations and turns stored before
  under such a deployment are not found. An `approvalRef` handed out
  before is not found either.
- A run record has `run.returned` for a scope that returned and a turn
  that paused, and only `run.finished` for a turn that completed.
- `kait-mcp`, which stays unpublished: an imported write sends the
  SHA-256 of its operation id as the idempotency key, so a server that
  stored keys sees new ones; `Server.kaitTools` refuses a tool declared
  with `requireApproval` at setup (KAIT-E135), and answers a failure
  with the tool name and a code, not with the exception's message.

### Added

- `@Description("...")` on a property of a `@Serializable` class: the
  text is written as that property's `description` in the JSON schema
  the model reads, for tool arguments and typed answers, nested and
  value classes included. It changes neither encoding nor the schema
  of a class that does not use it.
- `timeout = 30.seconds` on `readTool` and `writeTool` (no opt-in; on
  the experimental forms, theirs): a bound on each run of that tool's
  handler, in place of the agent's `toolCallTimeout` and under its
  rules, from 1 millisecond to 24 hours (KAIT-E216). `Tool.timeout`
  carries it to a runtime, and the manifest names it as
  `timeoutSeconds` on a tool that has one. The parameter comes before
  the handler, which changes one form of call: see Changed.
- `createAgent(model) { ... }` and `createAgent<Ctx>(model) { ... }`
  take the model as an argument, for a function that a test calls with
  a `FakeModel`; a `model` set in the block replaces it.
- `kait-test`: `FakeStep.toolCall("weather", """{"city":"Oslo"}""")`
  takes a scripted call's arguments as JSON text, and throws while the
  script is built when the text is not a JSON object;
  `FakeModel.remainingSteps` counts the scripted steps no call has
  taken.
- `toolTimeoutMiddleware` logs one WARN when a `perTool` name matches no
  tool offered to the model or called so far, at the first call of a
  tool without an entry.
- `kait-otel`, a new optional, unpublished module, with
  `openTelemetryListener(tracer, provider, agentName, model)`: an
  `AgentListener` for `listenerMiddleware` that reports each run as
  OpenTelemetry spans named by the GenAI semantic conventions, one for
  the run, one per model call and one per tool call that ran. Spans
  carry names, token counts (a call's and the run's), finish reasons,
  outcomes and error codes, never messages, arguments, results, ids or
  exception text. `model` is optional: with it a model call's span is
  `chat {model}` and carries `gen_ai.request.model`. A run that pauses
  ends its span at the pause with `kait.segment.incomplete`. The module
  depends on `io.opentelemetry:opentelemetry-api` 1.69.1 and on no SDK
  or exporter.
- `pinnedMcpTools(client, pins, readOnly, allow)` in `kait-mcp`:
  imports only the tools named in `pins`, each a local tool name and
  the `sha256:` digest of the description that was reviewed. A missing
  tool, a changed description or a malformed pin refuses the whole
  import with `KaitConfigurationException` (KAIT-E229), whose message
  never quotes the server's text. A pin allows no call: an imported
  write still asks `allow`, which denies by default.
- `requireApproval(..., onlyWhen = { input, context -> Boolean })`: a
  person is asked only for the calls the condition is true for, such as
  a refund over a limit; the others run as ordinary writes of the turn.
  A turn asks it once per call, after `allow` and before it pauses, and
  keeps the answer with the step, so a resume in any process follows it
  even when the condition would answer otherwise by then. A condition
  that throws needs a person. `invoke`, `stream` and
  `callAfterApproval` do not read it: the first two still refuse the
  tool (KAIT-E135), the third always asks. An agent that resumes the
  turn without a condition on the tool is refused with KAIT-E221. New
  `ToolApproval.conditional`; new protected `Agent.needsPerson` and
  `Agent.admitUnasked` for runtimes.
- Docs: what a new message does to a turn that waits for a person, and
  the `pendingApprovals` check to make before it
  (docs/approval-in-the-loop.md); how to check a tool's result with
  `wrapToolCall` before the model reads it (docs/guide/tools.md).
- Approval for tools Kait does not declare itself: `externalTool(...,
  approval = requireApproval(...))` for a write, and `mcpTools(client,
  ..., approval = { toolName -> requireApproval(...) })` and the same on
  `pinnedMcpTools`, where null asks no one for that tool. The approver
  sees the call's arguments as the JSON object the model sent, and
  `principal`, `tenant`, `domainVersion` and `onlyWhen` read that
  object. An approval for a tool imported as a read is refused with
  KAIT-E211.
- `mcpTools(client, ..., callTimeout = 90.seconds)` and the same on
  `pinnedMcpTools`: how long one `tools/call` waits for the server, from
  1 millisecond to 24 hours (KAIT-E216). Null keeps the MCP SDK's 60
  seconds. A write that runs over ends as an unknown outcome
  (KAIT-E123).
- `Server.kaitTools` sets each exported tool's `readOnlyHint`: true for
  a read tool, false for a write.
- Turn format 5 of the run state. Format 4 added the kept answers and
  format 5 the ids of the turn's messages. Formats 2, 3 and 4 are still
  read, 2 and 3 with a person needed for every call of a tool with an
  approval; a build that knows only an earlier format refuses format 5
  with KAIT-E138.
- Upgrade note for turns and run records: upgrade every instance before
  you resume turns. An instance that still runs an earlier build answers
  KAIT-E138 for a turn an upgraded one saved, and refuses a run record
  with an event or field added since with KAIT-E228. Do not follow that
  build's advice to finish the run or to start the work again: the turn
  is intact, and an upgraded instance resumes it.
- `childAgent(name, agent, description, allow)` in `createAgent { }`: the
  model hands a task to another agent as one tool call of a turn. The
  child is a run of its own in the same execution store, under its own
  run lease and only while every run above it holds its lease. A resumed
  turn finds the same child, reads its answer once it returned, and does
  not run a write it recorded again. A child waiting for a person pauses
  the whole turn, and its approvals are shown and decided through the
  root run. `streamTurn` sends the child's events under the child's run
  id. The parent's time limit, `maxProviderAttempts` and
  `budgetMiddleware` hold over the child. Called alone in its step, at
  most 8 deep, only from `start`, `resume` and their streaming forms. A
  run record links the two runs with `child.linked` and
  `child.returned`. The child's answer text stays in its run until that
  run is removed. See docs/guide/delegation.md and
  `examples/child-agent`.
- A turn whose provider refused the credentials (KAIT-E301 with 401 or
  403) keeps its state, like one stopped by a rate limit: fix them and
  `resume`. The request is sent again with the same messages, without
  another `beforeAgent` or `beforeModel`, and is never retried by itself.
  Every provider attempt is recorded before it is sent, so
  `maxProviderAttempts` holds over the resumes of a turn.
- A turn with a conversation that stopped after its answer was accepted
  saves the conversation once on `resume` and asks the model nothing.
  Under compare-and-set a save that had landed is found by reading the
  conversation back: when it holds exactly the turn's messages, the turn
  finishes without another save, and otherwise the resume fails with
  KAIT-E124. A checkpointer without compare-and-set gives KAIT-E106, and
  a turn that stopped in its `afterAgent` hooks gives its answer in
  KAIT-E106 and runs no hook twice. After either code the run stays
  open: `finishRun(runId)` closes it.
- Turn format 3 of the run state, for the points above. Format 2 is
  still read; a build that knows only format 2 refuses format 3 with
  KAIT-E138.
- `durableStep(retry = ToolRetryPolicy.Transient())`: runs the block
  again, inside the one recorded start, after a failure that leaves its
  effect open, with a tool's attempts and waits. Pass it only for a block
  that is safe to repeat. A failure that says nothing took effect is not
  retried, a wait that would outlive the run is not started, and the run
  lease is checked before each attempt.
- `StoreConnectionException` (KAIT-E143, experimental): a store throws
  it when a call for one run failed because it lost its connection, could
  not open one or its database failed, so the change may or may not be
  stored. The outcome of a step and a run event are recorded again on a
  new connection, 3 tries in all, instead of failing on the first one
  with the driver's `SQLException` and leaving a step that was done
  without its result; every other call is made once. `JdbcExecutionStore`
  throws it with the driver's exception as its cause. A turn it ends
  keeps its state for a resume.
- `JdbcExecutionStore.deleteFinishedRuns(before, limit)`, experimental:
  deletes finished runs last changed before an instant, oldest first and
  at most `limit` in one transaction, with their steps, approvals, lease
  rows and run records, and returns how many went. A run that is not
  finished is never touched; a finished run stays while its lease is held
  or while the run above a child agent's run is not finished.
- `reconcileCompleted(runId, step, result)` and `reconcileFailed(runId,
  step, reason)`, experimental extensions of `ExecutionStore` in
  kait-core: record what the other system says a started step did, in the
  form the runtime itself records and reads, for a durable step or a tool
  call that runs after approval. They refuse a step that is not started
  and one your own code started, and a leased run needs its lease, as
  `completeStep` and `failStep` do.
- `finishRun(runId)`, an experimental extension of `ExecutionStore` in
  kait-core: marks a run whose scopes are done finished, at the version it
  read, again when another writer changed the run meanwhile. It refuses a
  run with a started step unless `evenWithStartedSteps = true`, does
  nothing to a finished run, and works inside `withRunLease`. Of a turn
  it keeps only the owner.
- `finishExpiredTurns` finishes a turn that waits for a child agent's
  approval together with the runs below it.
- `verification/`: a third TLA+ model, of one delegation under two run
  leases (seven properties, seven mutants), checked with TLC within
  stated bounds, run with `verification/run.sh child`. It describes the
  design, not the Kotlin code.
- `toolCallTimeout` in `createAgent { }`: a bound on each run of a
  tool's handler, each retry with its own; the policy gate, approval,
  the wait for a slot and the waits between retries do not count.
  Default null, so only the run timeout applies; from 1 millisecond to
  24 hours (KAIT-E216). A run that goes over fails with
  `ToolTimeoutException` (KAIT-E113) and whatever it returns or throws
  later is dropped. A read retries it under
  `ToolRetryPolicy.Transient`; a write retries with the same key only
  under `Transient`, and otherwise ends as
  `UnknownToolOutcomeException` (KAIT-E123) with the timeout as its
  cause and is never run again. The run timeout, cancellation and a
  lost lease still end the call as before. `AgentSpec.toolCallTimeout`
  carries it to a runtime.
- `ProviderException.retryAfter`, `shouldRetry` and `requestId`, and
  `providerFailure(statusCode, message, retryAfter, cause, shouldRetry,
  requestId)`: a provider failure can carry what the provider's headers
  said. `openAi(...)` sets the wait on a 5xx with a `Retry-After`
  header, and the built-in retry waits it, at most `maxRetryAfter`, like
  a 429's. `shouldRetry` is the `x-should-retry` header: true retries a
  status Kait would not, within `maxRetries`, and false stops a retry it
  would make; a 429 with false is a `ProviderException` with status 429,
  not a `RateLimitException`. `requestId` is the `x-request-id` header,
  named in Kait's retry and tool failure log lines and kept from the
  model and from spans.
- Run records. `RunRecords`, an execution store that keeps a record of
  each run: `println(store.runRecord(runId))` prints one JSON object
  whose summary comes first, the status, the last failure's code, the
  writes that may have landed (`uncertain`) and the next thing to do
  (`reconcile`, `wait`, `inspect`, `decide`, `resume` or `done`),
  followed by the run's events in sequence order. A run that failed
  after a durable step was recorded failed says `inspect`, not `resume`:
  running it again throws that step's KAIT-E127. The store records
  each change it makes (run saved, step started and ended, approval
  requested, decided and used, lease taken, lost and given up) in the
  same write as the change; a finished run's record is sealed. Events
  hold no text, arguments, results, user ids, error messages or lease
  nonces: steps, approvals and idempotency keys show as per-run aliases
  such as `o1`, `a1` and `k1`. One event names a tool and a run: when a
  child agent's write has no known outcome, the parent's record holds
  the child's run id, the tool's name and the step id, and the summary
  lists it under `childWrites`. The agent records, with no setting,
  its model calls, tool call states, attempts, retries and how a turn
  or run scope ended, each through `appendRunEvent` in a write of its
  own: a plain read tool call adds six events and a model call four.
  KAIT-E228 refuses an event the format does not have and a record
  this version cannot replay, naming the first bad event.
  `InMemoryExecutionStore` and `JdbcExecutionStore` implement it. See
  docs/durable-steps.md (What happened to this run?).
- Run leases. `RunLeases`, an execution store that lets one worker at
  a time hold a run: `store.withRunLease(runId) { ... }` takes the
  run's lease (30 seconds on the store's time, renewed every 10
  seconds, both fixed), runs the block and gives the lease up;
  `checkRunLease(runId)` checks it before an effect no store write
  guards. A run created inside a lease accepts changes only from a
  live lease of it, and a later lease never enters a step an earlier
  one left started (KAIT-E126 `StepOutcomeUnknown`); another worker's
  live lease gives KAIT-E126 `StepRunning` without a step, and a
  change from outside the lease `StaleVersion` without an expected
  version. A lost lease cancels the block. `InMemoryExecutionStore`
  and `JdbcExecutionStore` implement it; the JDBC store reads the
  database's time for every lease operation. Runs created outside any
  lease keep their behaviour and cannot be leased. See
  docs/durable-steps.md.
- `verification/`: a second TLA+ model, of durable steps under a run
  lease (seven properties, nine mutants), checked with TLC within
  stated bounds, run with `verification/run.sh durable`. The
  `correctnessReport` Gradle task, part of `preflight`, checks every
  suite's evidence against `verification/suites.json` and writes
  `build/reports/correctness.md`. The model describes the design,
  not the Kotlin code.
- docs/threat-model.md with its details page, and docs/architecture.md
  with the module graph written from the build. New Gradle tasks, part
  of `preflight`, check them: `checkGuarantees` (every test class an
  entry of docs/guarantees.md names ran and skipped nothing, and its
  evidence level names what it rests on), `checkThreatModel`,
  `checkArchitecture` and `checkOverclaims`. The evidence level
  `Tested; rests on: ...` is new in docs/guarantees.md.
- `verification/`: a TLA+ model of the design of one tool operation
  (approval, owner lease, resume), checked with TLC within stated
  bounds, with mutants and a run script. It models the design, not
  the Kotlin code; no build depends on it.
- Approval in the agent loop. A write tool declared with the new
  `writeTool(..., approval = requireApproval(principal, tenant,
  domainVersion, approvers, expiresIn, lease))` runs only after a
  person approved exactly that call. `Agent.start(message,
  context, runId, conversationId, owner)` runs a turn and returns
  `Turn.Completed` with the result `invoke` would return, or
  `Turn.AwaitingApproval` with every approval the model step waits
  for: the step's reads ran, none of its writes did. `Agent.resume(runId,
  context, owner, decisions)` records `ApprovalDecision.approve(approvalId,
  by)` or `ApprovalDecision.reject(approvalId, by, message)` through
  the execution store's `decideApproval`, checked by the tool's
  approver rule, then runs the step's writes in call order, each
  approved one started once (its attempts follow the tool's retry
  policy), after every read of the step ran. A rejection's message
  reaches the model as that call's result, without the name of who
  denied it; an approval that has expired when its call is about to
  start is not used, and the turn goes on (docs/limitations.md names the
  short window after that check).
  `Agent.streamTurn` and `Agent.streamResume` are the streaming forms
  and end with the same two cases; only the runtime creates a `Turn`,
  `TurnEvent.Progress` or `PendingApproval`, and an approval that
  expires before its call runs reads `Rejected` on the stream and in
  the history alike. New `AgentBuilder.executionStore`, `Turn`,
  `TurnEvent`, `TurnOwner`, `PendingApproval`, `ApprovalDecision`,
  `ToolApproval` and `Tool.approval`. See
  docs/approval-in-the-loop.md.
  - The turn's history, the step's calls and the results it already
    has are kept in the run's state, and every write
    of the turn is a step record, so a fresh agent over the same store
    resumes it and a write whose start was recorded is never run again
    (`StepRunning` while its owner's lease is live,
    `StepOutcomeUnknown` after it).
  - The bindings of a step's calls are kept with the paused turn and
    derived again before any write: one that changed while the turn
    waited refuses the step (`ApprovalBindingMismatch`), and one that
    changed after an earlier write of the step refuses that call, so a
    step never pauses again once a write of it ran.
  - `resume` checks all its decisions before it records any, and
    recording them never writes the run's state, so a refused decider
    changes nothing and a process running the turn's writes is not
    disturbed.
  - A turn with a conversation resumes only under the kind of
    checkpointer it started with (KAIT-E221) and, under
    compare-and-set, only while the conversation is at the version it
    loaded: otherwise `resume` throws
    `ConversationVersionConflictException` (KAIT-E124) before any tool
    runs.
  - A turn belongs to its owner: `start` of an agent with such a tool
    takes `owner = TurnOwner(principal, tenant)`, and `resume`
    continues the run only for the same owner; another owner and an
    unknown run both get `ExecutionConflictException` with reason
    `RunNotFound`. Kait authenticates no one: the owner and a
    decision's `by` must come from the application's authenticated
    session.
  - A pause is not an end for middleware: `beforeAgent` runs once when
    the turn starts and `afterAgent` once when it completes or fails,
    and the turn is marked finished after `afterAgent` returned.
    Steps, usage, provider attempts and the built-in model and tool
    call limits count the whole turn across a pause.
  - `invoke` and `stream` refuse a step that calls such a tool before
    any of its tools runs, and so do a run scope's tool port,
    `ManagedTool.call` and `asUnmanagedPort` (KAIT-E135).
  - A turn that completes or fails for good drops its history and
    arguments from the run's state; a paused or abandoned one keeps
    them in plain JSON until the application deletes it.
- Approver rules: `ExecutionStore.decideApproval(..., approvers)` asks
  the application's rule, a function of the pending approval and the
  decider's principal, before it decides, and a decider the rule
  refuses gets KAIT-E126 with reason `ApproverRefused` while the
  approval stays pending. `KaitRunScope.callAfterApproval(...,
  approvers)` asks the same rule where the approval is read and where
  the tool's handler is called; an approval decided by someone the
  rule refuses is not used and a new one is requested. A denial stays
  final whoever decided it. Without a rule anyone may decide, as
  before.
- `Agent.pendingApprovals(runId, owner)` and `Agent.decide(runId,
  owner, decisions)`, so deciding and resuming a paused turn can be
  two requests. `pendingApprovals` returns the approvals the turn
  still waits for, with each call's arguments, and writes nothing.
  `decide` records decisions with the checks of `resume`, runs nothing
  and returns the approvals still pending; a rejection also records
  the call's denial with its message at once, so the message reaches
  the model on a later `resume` in any process, and that record moves
  the run's version. Both answer a missing run and another owner's run
  with the same `RunNotFound`.
- `Agent.pendingApprovalsFor(runId, approvalId, approver)` and
  `Agent.decideAsApprover(runId, decisions)`, for a person who is not
  the turn's owner: the tool's approver rule is the only check, the
  turn is addressed by its run id and one of its approval ids, and a
  missing run, a missing approval and a refused decider are the same
  `RunNotFound`, with nothing recorded.
- `kaitTurns(agent, context, path = "/turns", approvalsPath =
  "/approvals")` in `kait-ktor`. For the owner: `POST /turns/{runId}`
  and `/turns/{runId}/stream` start a turn, `GET
  /turns/{runId}/approvals` lists its pending approvals, `POST
  /turns/{runId}/decisions` records one decision, and `POST
  /turns/{runId}/resume` and `/turns/{runId}/resume/stream` continue
  it. For an approver, any authenticated principal: `GET
  /approvals/{approvalRef}` and `POST
  /approvals/{approvalRef}/decisions`, addressed by the `approvalRef`
  each pending approval carries, which decides only the approval it
  names (400 for a body naming another) and is a random token the
  execution store issued, which names no run, tenant or principal. The
  owner's answers
  carry each approval's arguments only with `exposeToolPayloads`,
  null otherwise; an accepted approver always sees them, with
  `requestedBy`, the turn's principal, and `domainVersion`, which no
  other answer carries; a principal the
  approver rule refuses gets the same 404 as for a missing turn and
  never sees arguments, and so does a decider whose tenant differs from the
  turn's, before the rule is asked: cross-tenant approval is not
  supported. The owner, `turnOwnerFor(principal, tenant)`, and every
  decider come only from the plugin's `principalId` and the new
  `tenantOf` (default: the fixed tenant `kait-ktor`); a request
  without them is 401 even with `allowAnonymous`. Owner run ids are
  namespaced under tenant and principal (`turnRunIdFor`), so another
  principal's or tenant's turn is 404 with the same body as a missing
  one. Conflicts map by reason (404 `not_found`, 403
  `approver_refused` on the owner's route, 409 `run_finished`, which
  says to read the conversation before sending the message again,
  `approval_expired`, `approval_decided`, `step_running`,
  `unknown_outcome`), and `kaitHttpError` maps KAIT-E139 to 404
  `approval_not_found`.
- `kait-store-jdbc` is published with the other modules from
  0.2.0-alpha.2 on, still experimental and outside the default `kait`
  artifact. Its POM names no JDBC driver: add `org.xerial:sqlite-jdbc`
  or `org.postgresql:postgresql` yourself. The release checks hold it
  to `kait-api` and the core dependency budget
  (`checkStoreJdbcBudget`) and check that a consumer of its POM gets
  no driver.
- Example `examples/approval-ktor-postgres`: a Ktor service with one
  read tool and one write tool that needs approval, served by
  `kaitTurns` over `JdbcExecutionStore` (SQLite by default,
  PostgreSQL with a `jdbc:postgresql:` URL), with a restart between
  pause and resume, a requester who starts and resumes the turn and an
  approver who decides it. It takes its two demo principals from a
  header and authenticates no one. Its PostgreSQL test runs only with
  `KAIT_TEST_POSTGRES_URL` and is left out of the build, not skipped,
  without it.
- Docs: docs/guarantees.md lists each guarantee with the code that
  enforces it, the tests that exercise it, its evidence level and what
  it leaves out; docs/tool-operation-states.md shows the states of a
  tool call from the runtime's transition table, which every tool call
  now moves through.
- New error codes, all `KaitConfigurationException`: KAIT-E134 (an
  admission executed twice), KAIT-E135 (a tool that needs a person
  reached from a call that cannot pause), KAIT-E137 (resuming a run no
  turn started), KAIT-E138 (turn state this version cannot read),
  KAIT-E139 (a decision for an approval the run does not have),
  KAIT-E219 (a turn call of an `Agent` subclass that does not
  implement it), KAIT-E220 (a turn call of an agent without an
  execution store), KAIT-E221 (resuming under another agent setup than
  the turn paused under), KAIT-E222 (`start` without an owner).
  KAIT-E216 also covers a tool declared with `requireApproval` and no
  `executionStore`, and an `expiresIn` or `lease` that is not positive
  and finite. New KAIT-E126 reasons on `ExecutionConflictReason`:
  `ApproverRefused`, `ApprovalBindingMismatch`, `StepRunning`,
  `RunNotFound`.
- An approver can approve a call with changed arguments, as other
  runtimes let a reviewer edit a tool call: a tool declared with the
  new `requireApproval(..., editable = true)` overload takes
  `ApprovalDecision.approve(approvalId, by, arguments)`. A tool is not
  editable unless it says so. The arguments are checked against the
  tool's input before anything is recorded (KAIT-E140 otherwise); the
  store records them with the decision through the new
  `ExecutionStore.approveWithArguments` (KAIT-E223 for a store that
  does not implement it); `ApprovalRecord.editedArguments` and
  `approvedBinding` keep the model's arguments for audit and permit
  only the changed ones. The call runs with them, gated again and
  keyed by them, must keep its principal, tenant and domain version,
  and its result starts with a note to the model that the approver
  changed them; the transition table gains `ApprovalEdited`. The
  `kaitTurns` decision body takes `"arguments"`, and KAIT-E140 is 422
  `arguments_rejected`. `Agent.inputError` lets a runtime check
  arguments against a tool's input.
- `ExecutionStore.listApprovals` lists the approvals of unfinished
  runs in every state, ordered by expiry and paged, narrowed by run,
  tenant, principal and expiry; a pending one past its expiry reads as
  expired. The in-memory and JDBC stores implement it, the JDBC store
  from an index on the expiry; the default reads every unfinished run.
- `ExecutionStore.finishExpiredTurns(grace, limit)` in kait-core
  finishes the turns nobody continued: waiting, with no call of
  unknown outcome, every approval expired more than `grace` ago. Each
  is finished once, at the version read; a later `resume` or decision
  gets `RunFinished`. Kait starts no thread for it: the application
  calls it from its scheduler.
- `ExecutionStore.approvalReference` and `approvalByReference`: the
  in-memory and JDBC stores issue each approval a random reference,
  32 bytes base64url, that names it and reveals nothing about it;
  `PendingApproval.reference` carries it and
  `Agent.approvalByReference` resolves it. The defaults issue none.
- Logging through the SLF4J API (`org.slf4j:slf4j-api`, no binding;
  the application picks one). The built-in Ktor routes log at ERROR
  every failure they answer with a 500, with its cause, the run id
  when known and the KAIT code. WARN: a model call or a tool call that
  failed on every retry attempt, a store transaction the database
  aborted because of another transaction, a tool failure the model
  is not shown, and the first failure of a listener given no
  `onListenerError`. DEBUG: each retry. Kait
  writes no message text, tool arguments or results, headers or keys
  into a line; an attached exception is logged with its own message, and
  that of KAIT-E123 contains the write's idempotency key
  (docs/production.md).
- Request limits on the built-in Ktor routes: `maxRequestBytes`
  (default 1 MiB) and `maxMessageChars` (default 100000) in
  `install(Kait)`. A body over the first, by its Content-Length or
  while it is read, or a chat `message` over the second is answered
  413 `payload_too_large` with the new code `KAIT-E141`, and nothing
  runs.
- `toolErrorText` on the agent builder (and `AgentSpec.toolErrorText`):
  the text the model reads for a tool call that failed, from the
  tool's name and the failure.
- `KaitError.runId`: the built-in Ktor routes name the run a failure
  happened in, once there is one, in the error body's `runId`, the run
  id from the path on the run and turn routes and the run of the last
  event sent on `/chat/stream`. The field is left out when there is no
  run, so a body without one is unchanged. A 429 answer carries
  `Retry-After` with the provider's delay rounded up to whole seconds
  when it gave one, and a 503 of the run routes carries one of 1 to 5
  seconds.
- `ApprovalDecision.MAX_MESSAGE_LENGTH` (1000): the longest rejection
  message `ApprovalDecision.reject` takes; it also refuses a message
  with a control character, a line break included, and the
  `kaitTurns` decision routes answer such a message 400.
- Tool-call argument limits: the OpenAI adapter refuses arguments over
  1048576 characters or nested deeper than 64 levels before parsing
  them, as the call's `argumentsError` with the new code `KAIT-E142`,
  so the tool does not run and the model reads why; such arguments
  could overflow the stack when hashed for an approval or encoded
  again. The `kaitTurns` decision routes answer 400 with `KAIT-E142`
  for approval arguments nested deeper than 64 levels.
- `conversationIdFor(principalId, conversationId, tenant)` and
  `runIdFor(principalId, runId, tenant)` in `kait-ktor`: the ids the
  built-in routes use when the plugin's `tenantOf` resolves `tenant`.
- `ReasoningEffort` in `kait-openai` (experimental) and an `openAi`
  overload that takes it: `reasoningEffort = ReasoningEffort.Low`
  sends `low`, the same request as `reasoningEffort = "low"`. The
  companion lists `None`, `Minimal`, `Low`, `Medium`, `High`, `XHigh`
  and `Max`; `ReasoningEffort("...")` passes any other value. The
  `String` form is unchanged.
- Two `readTool` shapes (experimental): `readTool<In, Out>(...)`, whose
  handler returns a value Kait sends as its JSON (a `String` as it
  is), with the same `allow`, `retry` and context forms as the
  `String` handler; and `readTool(name, description) { -> text }` for
  a tool that takes no arguments, with an object schema that has no
  properties.
- `kaitStructuredOutput(agent, output, path = "/structured-output")`
  in `kait-ktor`, and an overload with `context` for an `Agent<C>`: a
  `POST` route that takes the chat request and answers one value of
  the type the server registered, as `{"value": ..., "runId": "...",
  "usage": {...}}`, with `usage` left out when the run recorded no
  tokens. A reply still invalid after the run's repairs is 502
  `structured_output` (`KAIT-E105`) with no model text; other failures
  answer as the chat route does, never retryable once a write tool
  ran, and every answer is `Cache-Control: no-store`.
- `openAi(...)` returns an `AutoCloseable` model, so `use { }` closes
  the client Kait created (stable API).
- Experimental `ToolCall.withArgumentsJson(json)`, for model
  adapters: the arguments parsed from the text a provider sent, or
  `argumentsError` when it cannot be used; and
  `ToolCall.withinArgumentLimits()`, for agent runtimes.
- Experimental `RunRegistry.close(grace)` for a shutdown: refuses new
  runs (KAIT-E131), waits up to `grace` (default 10 seconds) for the
  unfinished ones, then cancels the rest.
- Experimental `JdbcConversationStore(..., maxMessages)`: a save keeps
  the newest `maxMessages` messages, as the in-memory store does;
  without it every message is kept, as before.
- The agent manifest names `toolCallTimeoutSeconds`.
- `kait-test`: `ExecutionStoreContract` has two more cases, that a store
  gives back the numbers of a run's state, a step's intent and a step's
  result with the spelling it was given (`19.90`, `1E+2`, `-0`, a
  30-digit integer). A store of your own that keeps payloads in a column
  type that parses JSON fails them: keep the text.
- Docs: how a store that wraps another one keeps its run leases and run
  records, and what is lost when it does not (docs/stores.md,
  `ExecutionStore`, `RunLeases`, `RunRecords`); how to repeat a durable
  step without an outside effect (docs/durable-steps.md); how to find
  out, with a `WriteCallRecorder`, whether a failed `invoke` called a
  write (docs/guide/tools.md); that an `eventId` is unique within one
  stream (docs/events.md).
- Docs: a Maven project declares `kotlin-stdlib` at the version of its
  Kotlin compiler, since Maven otherwise takes the 2.2.0 that Kait's
  POMs name (docs/compatibility.md).

### Changed
- A call to a tool that does not exist is answered with the tools the
  model can call: "Unknown tool 'x'. Tools you can call: a, b.", from
  that model request, in its order, at most 50 names and then how many
  more. A tool hidden from the model is not named.
- The message of the run timeout (`KaitTimeoutException`, KAIT-E103)
  says what it cut off: a model call, with `modelCallTimeout` as the
  limit that bounds it alone, or a tool by its name, with
  `toolCallTimeout`. It names no argument and no message. Of several
  calls running at once it names a write before any other, then the
  first one started; with none running, the message is as before. Of
  each write it cut off it says that it may have taken effect, with the
  idempotency key and, when it has one, the step to reconcile.
  `KaitTimeoutException.withStillRunning`, experimental, builds it.
- `durableStep` records a block's failure only when it says nothing took
  effect, the rule a write tool follows: `ToolException`,
  `ToolDeniedException` or `KaitConfigurationException`. Any other
  exception, such as an `IOException`, a timeout the block set itself or
  a failed model call, used to record the step `Failed` for good. It now
  leaves the step started and throws `UnknownToolOutcomeException`
  (KAIT-E123) with that exception as its cause, and the run record says
  `reconcile`. After a write inside the block completed, every exception
  leaves the step started. Throw `ToolException` from the block where you
  know nothing happened.
- `Server.kaitTools` refuses a tool declared with `requireApproval` when
  the server is set up, with KAIT-E135 naming the tool, and exports none
  of the block's tools. It used to export the tool and fail every call.
- Tool retries back off exponentially (stable API behaviour): before
  retry n, `ToolRetryPolicy.Transient` waits a time drawn evenly from
  the upper half of a window that starts at `initialBackoff` and
  doubles, at most 5 s or `initialBackoff` when that is longer,
  instead of exactly `initialBackoff * n`. With the default 200 ms the
  waits are 100 to 200 ms, 200 to 400 ms, and so on up to 2.5 to 5 s.
  The model retry now draws its waits through the same code; with the
  default `retryMiddleware` settings its windows are unchanged.
- Fewer failures are retried (stable API behaviour). Neither the model
  retry nor a tool's `Transient` policy repeats a failure caused,
  anywhere in its cause chain, by an HTTP protocol error, a refused
  certificate, or an interrupted read or write other than a socket
  timeout. `openAi(...)` keeps the type of such a cause when it redacts
  its message.
- A `Retry-After` of 0 makes the model retry go again at once (stable
  API behaviour); before, a zero wait fell back to the backoff.
- The experimental `createAgent(runtime) { }` is now an extension,
  `runtime.createAgent { }`, so `createAgent { }` names one function
  per receiver; the JVM signatures are unchanged.
- `kait-ktor` install and route registration errors are now
  `KaitConfigurationException` with `KAIT-E226` instead of
  `IllegalArgumentException` (stable API behaviour): `install(Kait)`
  with a non-positive `heartbeatInterval` or a request limit below 1,
  and `kaitAgent`, `kaitRuns` or `kaitTurns` without the plugin, an
  agent or the principal resolver they need, with an invalid path, or
  with the same turns and approvals path. Messages are unchanged
  apart from the code prefix. The id helpers such as
  `conversationIdFor` still throw `IllegalArgumentException` for a
  blank argument.
- A tool call whose failure the model reads now logs one WARN line on
  `dev.ryvn.kait.core.ToolCalls` whatever it threw, a `ToolException`
  included (its message is not logged), in place of the line only for
  other exceptions; a call that ran out of retries keeps its one line
  for that. The experimental `onToolError = { toolName, error -> ... }`
  on the agent builder is called instead of that line.

- (breaking) `openAi(...)` and the `OpenAiChatModel` constructor take
  the required `model` first and the key second, as the new class
  `ApiKey` (stable API). A key passed as a string no longer compiles, so
  a key and a model name cannot change places, and a caller compiled
  against 0.1.0-alpha.1 fails to link instead of sending its key as the
  model name: recompile it. `ApiKey` never prints the key.
  Before: `openAi(System.getenv("OPENAI_API_KEY"), "gpt-6-luna")`
  After: `openAi("gpt-6-luna")`, or `openAi("gpt-6-luna", ApiKey(secret))`
- `openAi(...)` and `OpenAiChatModel` without a key read
  `OPENAI_API_KEY` themselves (stable API behaviour). That key goes only
  to `https://api.openai.com`; for any other `baseUrl` a call without a
  key still sends none. A key you pass, `ApiKey.fromEnv()` included, goes
  where `baseUrl` says.
- (breaking) `openAi(...)` and `OpenAiChatModel` throw
  `KaitConfigurationException` KAIT-E225 at construction when there is
  no key and `baseUrl` is OpenAI's own host, `api.openai.com`, instead
  of building a model that sends its requests there without an
  Authorization header (stable API behaviour). There is no key when
  `apiKey` is null, or left out with `OPENAI_API_KEY` unset or blank; the
  message names both. `ApiKey("")` throws the same code. Any other
  `baseUrl`, such as a local server or a gateway, still works without a
  key.
  Before: `openAi(model = "gpt-6-luna", apiKey = null)` returns a model that sends no key
  After: `openAi(model = "gpt-6-luna", apiKey = null)` throws KAIT-E225
- (breaking) A handler passed to `readTool` or `writeTool` inside the
  parentheses, right after `retry` or `parallel` and without its name,
  no longer compiles, since `timeout` now stands there (stable API).
  Name it. A trailing lambda is unchanged, and compiled callers keep
  working.
  Before: `readTool("get_weather", "Get weather", allow, retry, loadWeather)`
  After: `readTool("get_weather", "Get weather", allow, retry, handler = loadWeather)`
- A turn no longer ends while a write of it has no known outcome.
  `start`, `resume` and their streaming forms throw KAIT-E126
  `StepOutcomeUnknown`, which names the step, where they returned
  `Turn.Completed` with an answer written over it. The answer is not
  returned and not saved. Ask the other system, reconcile the step, then
  `resume`: the turn asks the model again. A `resume` before that is
  refused with the same code before a model or a tool is asked. A
  delegation is held to the same rule: a child agent's run with such a
  write stays open, and so does its parent's.
- A resumed delegation asks the parent's `allow`, and its
  `restrictTools` rules, again while the child agent has work it has not
  started, so a permission taken back while the child waited holds. A
  child that had started a write and stopped at a later model call is not
  asked about again. An `allow` that counts its calls sees the resume.
- When a resume refuses a delegation, or a middleware answers it without
  calling the child, the child agent's run and every run below it are
  finished, and the approvals they waited for go with them. They stayed
  open, listed as resumable and with approvals nobody could use. The
  parent's model still reads which writes of the child took effect.
- A callback that runs over a time limit it set itself, with
  `withTimeout` in a model, a hook, an `allow` or a middleware, fails the
  run with that callback's failure, an `IllegalStateException` with the
  timeout as its cause (stable API behaviour). The run used to end
  `Cancelled` though nobody had cancelled it. Inside a tool's handler it
  stays the tool's failure. The block of a `runScope` follows the same
  rule: code that caught `TimeoutCancellationException` around
  `runScope` for a limit set inside its block no longer matches, so catch
  the `IllegalStateException`, or use `withTimeoutOrNull` in the block.
  When the run's own `timeout` has expired as well by the time the
  callback ends, the caller gets `KaitTimeoutException`, whichever limit
  ended first.
- `listenerMiddleware` reports a write tool's call that was cut off, by
  a time limit or by a cancellation of the run, with the outcome
  `Unknown`, as its `ToolFinished` event has it; it used to report
  `Failed`, or nothing (stable API behaviour). A read's call that a
  timeout of the run cut off is `Cancelled`.
- A turn keeps its state when a call to its execution store fails,
  whatever the store threw, so it can be resumed once the store answers;
  only a lost connection did before. The `kaitTurns` routes answer such
  a failure with `retryable: false`.
- `JdbcExecutionStore` throws `StoreConnectionException` (KAIT-E143) for
  every failure of the database in a call for one run, not only for a
  lost connection, with the driver's `SQLException` as its cause: code
  that caught `SQLException` for such a call no longer matches. The
  calls over many runs, `now`, `withRunLease` and the schema calls still
  throw the driver's exception.
- A run record holds `run.returned` for a run scope that returned and a
  turn that paused, no longer for a turn that completed: `run.finished`
  is its end.
- Texts about a write without a result say only what is known: that no
  result was recorded and that it may have taken effect. This holds for
  `UnknownToolOutcomeException` (KAIT-E123), whose message says to repeat
  the write under its key only once the other system says that it did not
  take effect (stable API behaviour), and for what `Server.kaitTools`
  answers for a write that failed without saying that nothing happened.
  `reconcileCompleted` and `reconcileFailed` give the same advice for a
  write without a step.
  KAIT-E133 says when the recorded step is still open and must be
  reconciled first, and the message of a refused resume names only the
  repairs that apply to its cause.
- (breaking) The `RepeatIsNewWrite` marker is gone (stable API). A
  write tool with no key derived from the call takes
  `repeat = WriteRepeat.NewWrite` in place of the `idempotencyKey`
  function: `writeTool`, the experimental `writeTool` with an approval
  and `externalTool` each have an overload that takes `repeat`, and
  `WriteRepeat` is a sealed interface whose one value is `NewWrite`.
  The overloads with an `idempotencyKey` function are unchanged, there
  is no default, and the behaviour under `NewWrite` is the one under
  the marker: the key is the operation id, and a transient retry still
  fails registration with KAIT-E209.
  Before: `writeTool<Cancel>("cancel", "Cancel", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = RepeatIsNewWrite) { ... }`
  After: `writeTool<Cancel>("cancel", "Cancel", allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite) { ... }`
- The OpenAI provider's `ProviderException` for HTTP 401 or 403 ends
  with a hint to check `OPENAI_API_KEY` or the `apiKey` passed, or,
  when no key was passed, to pass one if the server needs it; it never
  prints the key. A 401 or 403 that names a missing scope keeps its
  own hint (stable API behaviour).
- (breaking) `Agent.invoke`, `invoke<T>`, `invokeStructured<T>` and
  `stream` take the per-run `context` before the optional
  `conversationId` (stable API), and the experimental
  `invokeStructuredOutput`, `stream(..., runId)`, `start`, `streamTurn`
  and `RunRegistry.start` follow one order: message, context, the
  required run id or output, then `conversationId` and `owner`;
  `SimpleAgent.start` and `streamTurn` take `runId` before
  `conversationId`. A call that names `context` compiles as before; a
  positional call with the conversation id second no longer compiles,
  except on an `Agent<String>`, where it compiles with the two swapped.
  A subclass of `Agent` overrides the new order. The experimental
  `stream(message, context, runId, conversationId)` has no default for
  `conversationId`, so a call with three arguments is always the
  stable `stream`.
  Before: `agent.invoke(message, conversationId, context)`
  After: `agent.invoke(message, context, conversationId)`
- (breaking) The experimental members of `Agent` and `SimpleAgent` are
  extension functions in `dev.ryvn.kait` with the same names and
  arguments: `manifest`, `manifestJson`, `invokeStructuredOutput`,
  `stream(..., runId)`, `runScope`, `start`, `resume`, `streamTurn`,
  `streamResume`, `pendingApprovals`, `decide`, `pendingApprovalsFor`,
  `decideAsApprover` and `approvalByReference`. The stable `invoke`,
  `invokeStructured` and `stream` stay members. Code outside that
  package imports the extensions, as `import dev.ryvn.kait.start`, and
  a call that spelled the type argument of `runScope` or
  `invokeStructuredOutput` now spells the context type first. A runtime
  implements the new experimental `AgentCalls`, which the extensions
  call, and returns it from the protected `Agent.calls`; its turn and
  approval calls throw KAIT-E219 unless the runtime overrides them, as
  before.
  Before: `class ToyAgent<C> : Agent<C>() { override fun manifest() = ... }`
  After: `class ToyAgent<C> : Agent<C>(), AgentCalls<C> { override val calls get() = this; override fun manifest() = ... }`
- `callAfterApproval` without an approver rule no longer uses an
  approval that the principal the call is for approved: it requests a
  new pending approval, as for a decider a rule refuses, so nobody
  approves their own call by default. The requester may still deny.
  Pass `approvers = { _, _ -> true }` to let the requester approve.
- An imported MCP write (`mcpTools`) sends `sha256:` and the hex
  SHA-256 of its operation id as `dev.ryvn.kait/idempotencyKey`, no
  longer the operation id itself, which carries the run id and with
  the Ktor routes the user and tenant. The key is still the same on
  every replay of a run; a server that stored keys sent before sees
  new ones.
- `openAi(...)` and `OpenAiChatModel` with an `apiKey` refuse a plain
  `http` `baseUrl` to a host other than this machine with
  `KaitConfigurationException` `KAIT-E224` at construction (stable API
  behaviour), since the key would be sent unencrypted. `localhost` and
  loopback addresses stay accepted, and so does any `http` URL
  without a key. The experimental `openAi(..., allowKeyOverHttp = true)`
  opts in to sending the key over plain `http` to any host, for a
  network the caller trusts; the KAIT-E224 message names it.
- The Ktor plugin's `tenantOf` now applies to every built-in route:
  with it set, `kaitAgent`, `kaitRuns` and `kaitTurns` namespace each
  conversation id and run id under the tenant and the principal, so
  the same principal id in two tenants no longer shares a
  conversation's history or a run. Before, the chat and run routes did
  not read it, and the turn routes namespaced the run id but not the
  conversation id. A tenant named `kait-ktor` is now namespaced like
  any other. Conversations and turns stored before under a deployment
  with `tenantOf` are not found under the new ids; a request whose
  tenant resolves to nothing is 401 on every route.
- The model no longer reads the message of an exception a tool threw
  (stable API behaviour). For any failure but a `ToolException` it
  reads `Error: KAIT-E104: Tool '<name>' failed; the details are kept
  from the model. ...`; the exception is logged at WARN. A
  `ToolException`'s message, written for the model, and an argument
  decoding error still reach it as before. The same holds on the
  unmanaged tool port, and for an exception from a write tool's
  idempotency key function or a `requireApproval` binding function,
  which used to reach the model too. Set `toolErrorText` to choose
  the text.
- The built-in Ktor POST routes (`kaitAgent`, and the experimental
  `kaitRuns` and `kaitTurns`) answer 415 `unsupported_media_type`, and
  run nothing, unless the request's Content-Type is `application/json`,
  also for a resume with no body (stable API behaviour). A form, a
  text body or none is what a page on another site can send without
  asking; clients that sent JSON without the header now need it. The
  request limits under Added also apply to the stable chat routes: a
  body over 1 MiB or a message over 100000 characters, accepted
  before, is now 413.
- A tool's `allow` check, and every `restrictTools` restriction, now
  runs again before every retry attempt of its declared transient
  retry policy (stable API behaviour). A retry either denies is not
  run, and the call ends `Rejected` with that denial,
  or `Unknown` for a write whose earlier attempt may have landed.
  Before, `allow` ran once per call and every retry ran under that
  first answer. An `allow` or restriction that counts calls or has
  side effects now sees each attempt; one that can change its answer
  between attempts can now end a call that would have been retried. Every attempt keeps
  the gate's idempotency key.
- `Tool.admit` no longer admits a tool declared with
  `requireApproval`: it returns the new `ToolAdmission.NeedsApproval`,
  which has no public way to run the tool. Only an agent runtime
  admits it, through the protected `Agent.admitApproved`, under an
  approval it loaded from its execution store and with the call's
  start recorded there before the handler runs; holding a `Tool` and
  an `ApprovalRecord` is not enough. A `when` over `ToolAdmission`
  needs the new case.
- `ToolAdmission.Admitted.execute` runs the handler once: a second
  call throws KAIT-E134 and does not run it, so authority admitted
  once can no longer run again after it was revoked. To retry, call
  `Tool.admit` again and execute the new admission with the same key.
  The runtime does so for a tool's transient retry policy (see the
  change to `allow` above).
- An approval's expiry is checked at one time, the execution store's
  clock, both when it is decided and when it is used.
  `ExecutionStore` gains `now()`, the store's time, a new abstract
  member that a store of your own must implement to compile (return
  the clock it checks expiry with); the built-in stores return their
  `clock`. `JdbcExecutionStore` without a `clock` now reads its time
  from the database instead of the host clock: PostgreSQL's
  `CURRENT_TIMESTAMP`, so processes on several hosts over one server
  agree on expiry, approval leases and `startedAt`; on SQLite the time
  is that of the host running the process. Its `clock` parameter is
  now nullable, default null; pass a clock to keep the host's or a
  test's time. The agent builder `clock` and `AgentSpec.clock` are
  deprecated and no longer read: give the store the clock instead. A
  test that set the agent clock apart from the store's now sees the
  store's.
- `ConversationStoreCheckpointer` called directly, outside a run,
  checks versions per calling coroutine instead of sharing one
  remembered version per conversation: two coroutines that loaded the
  same version can no longer both save (the second gets KAIT-E124),
  and a save from a coroutine other than the one that loaded expects
  no stored conversation. Load and save across coroutines through
  `store` with the version you hold. Saves made by the agent are
  unchanged.
- Signatures that changed or were added on existing experimental
  types, in one place:
  - `ToolAdmission` has a third case, `NeedsApproval`;
    `ToolAdmission.Admitted.execute` is single-use.
  - `ExecutionStore.now()` is new and abstract;
    `ExecutionStore.decideApproval(runId, approvalId, approved,
    decidedBy, approvers)` is a new overload.
  - `KaitRunScope.callAfterApproval(..., expiresAt, approvers, lease)`
    is a new overload with both parameters optional.
  - `JdbcExecutionStore(dataSource, dialect, tablePrefix, clock,
    dispatcher)`: `clock` is now `Clock?`, default null.
  - `Agent` gains open `start`, `resume`, `streamTurn`,
    `streamResume`, `pendingApprovals`, `decide`, `pendingApprovalsFor`
    and `decideAsApprover`, and protected `admitApproved`; a subclass
    that does not override them throws KAIT-E219.
  - `AgentBuilder.clock` and `AgentSpec.clock` are deprecated.
  - `kaitHttpError(error, afterWrite)` and `WriteCallRecorder` are new
    (see Fixed).
- kait-ktor: the `approvalRef` of the `kaitTurns` routes is the
  store's opaque reference in place of the base64 run id and approval
  id, so it no longer reveals the owner's principal, tenant or run id.
  References of the earlier form are not found (404); a store that
  issues none answers `"approvalRef": null`.
- kait-store-jdbc: the execution tables are schema version 6;
  0.1.0-alpha.1 wrote version 3. New are the `<prefix>run_leases` table
  and the steps column `start_epoch`; the approvals columns `reference`,
  `edited_arguments`, `tenant`, `principal` and `expires_at`, which
  `requestApproval` fills, with an index on the reference and one on the
  expiry; and three run record tables, `<prefix>run_record_heads`,
  `<prefix>run_record_events` and `<prefix>run_record_aliases`.
  `createSchema()` refuses tables of version 3, and of the versions 4
  and 5 that unreleased builds wrote, with KAIT-E217 naming the new
  `JdbcExecutionStore.migrateSchema()`. Stop every writer, then call it
  once, from one process: in one transaction under an exclusive lock it
  moves the tables to version 6 and keeps every row. It fills the new
  columns of the approvals already stored, marks every stored run as
  created outside any lease, and gives each a run record with coverage
  `legacyPrefixMissing` and no invented event. Tables of version 1 or 2
  are still refused, with no migration. With a marker row,
  `createSchema()` now checks the marker and tables before it creates
  anything, and each store change also writes its events and moves the
  record's head in the same transaction.
- kait-core: `durableStep` leaves the step started, instead of
  recording a failure, when its block throws a fatal JVM error or
  throws after a write in it ended with an unknown outcome (then
  KAIT-E123 with the block's exception suppressed). A second call of
  a step whose block still runs in this process gets KAIT-E126
  `StepRunning` instead of `StepOutcomeUnknown`. This holds for every
  run, leased or not.
- kait-store-jdbc: the conversation tables are schema version 2. A
  high-water table, `<tableName>_hwm`, keeps each conversation id's
  last version, and each save takes its row, locked until commit, and
  writes one more to both tables in one transaction, so a conversation
  deleted with SQL and created again continues from its last version
  and a writer holding a version from before the delete gets KAIT-E124
  instead of overwriting it. The table keeps every conversation id,
  with no expiry; use opaque ids if they say something about a person.
  A high-water row that no longer matches its conversation, or one at
  the largest version, throws the new KAIT-E227 and nothing is saved.
  `createSchema()` refuses version 1 tables with KAIT-E217 naming the
  new `JdbcConversationStore.migrateSchema()`: called once, from one
  process, with every writer stopped, it creates the high-water table
  from the stored versions and records version 2 in one transaction,
  keeping every row. Versions loaded from version 1 tables before the
  move can match again, so drain them first (see docs/stores.md).
  `createSchema()` also refuses a conversation table without a marker
  row, a conversation table without `conversation_id` as its key, and
  on PostgreSQL a table name whose last part is over 56 characters.
- `verification/`: the model of the tool operation design covers
  approval with changed arguments and the expiry sweep, with two new
  properties (an approval never authorises arguments other than the
  ones it recorded; the sweep finishes only runs whose approvals
  expired past the grace period and nothing moves after it) and six
  new mutants. It still models the design, not the Kotlin code.
- `JdbcConversationStore` and `JdbcExecutionStore` wait between the
  tries of a transaction the database aborted for contention: a jittered
  25 to 50 ms that doubles, at most five tries and under a second in
  all, where three tries ran back to back. The connection is given back
  before each wait, a cancellation ends it, and the WARN line names the
  wait as `delayMillis`.
- A stored conversation, run, step or approval row that
  `JdbcConversationStore` or `JdbcExecutionStore` cannot read (another
  payload format, broken JSON, an unknown state or time) throws
  `KaitConfigurationException` `KAIT-E217` naming the table, the row and
  the field, never the stored text; before, it was a plain
  `IllegalStateException` or a parser exception, some of which quoted
  the payload.
- `JdbcExecutionStore` indexes the runs left to resume in id order
  (`<prefix>runs_unfinished`, a partial index) in place of
  `<prefix>runs_by_status`, so `listResumableRuns` reads its page from the
  index and no longer passes over every finished run before it.
  `createSchema()` adds it to a database made before; the old index is
  no longer used.
- `openAi(...)`, stable API behaviour: a 2xx reply it cannot read
  (another format, or over a size limit) is asked for once, not
  `maxRetries + 1` times; the `ProviderException` has a
  `ProtocolException` cause. A reply is read up to 32 MiB, a stream
  event up to 16 MiB and an error body up to 1 MiB, where nothing
  bounded them.
- `openAi(...)`, stable API behaviour: the client Kait creates gives
  up after 10 minutes without a byte, where a silent connection was held
  for ever, and sends `User-Agent: kait/<version>` unless you set your
  own. The message of a failed call names the provider's request id when
  it sent one, and a log line of `dev.ryvn.kait.openai` does (INFO
  refused, DEBUG answered).
- Retries, stable API behaviour: a `ProviderException` with status 408
  or 409 is retried like a 5xx, and the Ktor routes call it retryable. A
  wait the provider asks for over `maxRetryAfter` (60 s) ends the call
  at once with the provider's error; before, the request was sent again
  after 60 s, sooner than asked. A wait that would outlive the run ends
  the call at once too, with the last failure in place of
  `KaitTimeoutException`; the same holds for a tool's retries.
- `retryMiddleware(...)`, stable API behaviour: a `maxBackoff` under
  `initialBackoff`, a `maxRetryAfter` of zero and an infinite wait are
  rejected with KAIT-E214, and so is a `ToolRetryPolicy.Transient` whose
  `initialBackoff` is not positive and finite. Raise `maxBackoff`
  together with an `initialBackoff` over 5 seconds.
- A failed durable step (experimental) records the type of its
  exception, and the code and message only of a Kait exception; the
  message of any other exception, which may quote a parameter or a
  response body, no longer enters the store. A record written before
  keeps its message.
- `modelCallLimitMiddleware` and `toolCallLimitMiddleware`, stable API
  behaviour: a hook called outside a run throws KAIT-E125; it counted in
  a number shared by every such call that never went back to 0.
- `summarizationMiddleware`, stable API behaviour: the summary request
  holds at most `triggerTokens` estimated tokens of history. The oldest
  messages over that are left out, an earlier summary last, with one
  WARN line; before, a long history was sent whole and could overflow
  the context window of the summary model. An experimental overload
  takes `maxSummaryInputTokens`.
- Tool-call arguments over 1048576 characters or 64 levels of nesting
  are refused for every model, not only `openAi(...)` (stable API
  behaviour): the tool does not run, the history keeps the call without
  them, and the model reads why (KAIT-E142). A run scope's tool port,
  `Tool.admit`, `Server.kaitTools` and `ApprovalDecision.approve`
  (experimental) refuse them too.
- `Server.kaitTools` (experimental) answers a failure that is not a
  denial or a `ToolException` with the tool name and the code of a Kait
  exception, not with its message.
- The agent manifest writes a timeout with a fraction of a second as
  one, such as `0.5`; before, 500 milliseconds read as `0`.
- A 503 of the Ktor run routes (experimental) sends a `Retry-After` of 1
  to 5 seconds, drawn for each answer, so that clients refused together
  do not come back together; before, always 1.
- `RunRegistry` (experimental) refuses an infinite `retention`, which
  kept every finished run until `maxRuns`.

### Fixed

- A write whose handler still runs when a `wrapToolCall` middleware
  returns or throws ends `Unknown` (KAIT-E123), whatever the handler does
  later, and a handler that has not started by then never starts (stable
  API behaviour). The middleware's own answer used to stand as the
  write's outcome. In a turn the step stays started and the turn throws
  KAIT-E126.
- A write whose handler was left running that way is not retried: its
  `Transient` policy schedules no further attempt, and one that was
  waiting does not start (stable API behaviour). It could run again after
  its call was reported unknown.
- Nor does an attempt run whose start was being recorded when that
  middleware ended, the first one included (stable API behaviour). The
  write is still reported unknown, and its step stays started.
- When a `wrapToolCall` middleware ends while the start of a write's step
  is being recorded, the handler never runs and the step is ended as
  failed. It stayed started, so the turn could not finish until someone
  reconciled a write that had never run.
- A model or tool handler that a middleware calls from a coroutine scope
  of its own keeps its run (stable API behaviour): `withBudget`,
  `maxProviderAttempts`, the run lease of a delegation and the rule that
  a stream is not asked again after its first text hold there, and a
  `WriteCallRecorder` is told of a write. Such a handler ran without
  them.
- A write tool whose handler runs another agent, or a durable step, is
  told what happened in there (stable API behaviour). It ends `Unknown`
  when a write in there is unknown, though the handler returned, and when
  one took effect before the handler failed, though it threw
  `ToolException`; both could be recorded as a definite end. Its
  `Transient` retry policy does not run it again after a write in there
  that is unknown, or that completed under a key the next attempt would
  not send. A write in a stream that the handler cut off, with
  `withTimeoutOrNull` for example, counts as well.
- `toolTimeoutMiddleware` keeps the result of a handler that returned
  just as the limit ended (stable API behaviour), where a finished write
  was reported as unknown and a finished read as timed out.
- A listener registered outside a middleware that threw after it called a
  write's handler is told the outcome that `ToolFinished` has, such as
  `Completed` with the exception in `error` (stable API behaviour); it
  was told `Failed`.
- A listener is told `Unknown`, as the run record says, for a write or a
  call after approval whose start may be stored although recording it
  failed (stable API behaviour); it was told `Failed`.
- The outcome of a call is settled before `onToolError` runs. An exception
  the hook throws still fails the run and no longer takes the place of an
  unknown write: the run fails with KAIT-E123, with the hook's exception
  suppressed.
- A write with a step of its own and a durable step record how they
  ended although the run's timeout or a cancellation comes meanwhile, for
  at most 5 seconds. The step was left started, and a write that was done
  had to be reconciled.
- A write whose end the store did not take is reported unknown to
  everyone: its `ToolFinished` event and `AgentListener.onToolCall` say
  `Unknown`, and the message of a run `timeout` that expired meanwhile
  names it with its key and its step. The event and the listener said how
  the handler had ended, such as `Completed`, while the step stayed
  started. For a write whose end a store records, both now come once that
  end is recorded, so `onToolCall` comes later than it did. A read that
  runs through `callAfterApproval` has its end recorded in its step as
  before, and is read back instead of run again.
- That holds for such a read whose `wrapToolCall` middleware throws after
  it ran: its step is ended as failed, and the next call reads that
  failure. The step was left started.
- The model of a resumed turn reads a write that was reconciled as it was
  recorded, also when a hook had reworded the unknown result, or the tool
  had thrown `UnknownToolOutcomeException` with a key of its own, as an
  imported MCP write does. There it still read that the outcome was
  unknown, since the write was looked up by the key in that text.
- When calls of one reply share an id, as from a server that sends none,
  a resumed turn finds a reconciled write only by the key in the text the
  model read, and no longer reads the first call's result as the second's.
- A durable step whose block ran another durable step that has no
  recorded end stays started and throws KAIT-E123 naming the inner step,
  also when an earlier attempt had left the inner step started. It could
  be recorded completed over it.
- That holds for an inner step, or an approved write in the block, whose
  start was stored although the store failed or the call was cancelled
  while recording it. The outer step could be recorded completed over it.
- A turn whose answer came before its `timeout` expired, and whose
  conversation, if it has one, was saved, is finished and returned though
  the limit expires during its `afterAgent` hooks or its last store
  calls. Each of those calls has at most `cleanupTimeout`.
- A turn that stopped after its conversation was saved and before it was
  marked finished can be finished with `resume`, as under Added; every
  resume of it used to fail with KAIT-E124.
- The writes of a child agent are added to the parent's run record on
  every resume, also when the turn had stopped after it saved the
  delegation's result.
- A `resume` that makes a delegation's call again can end the turn before
  the child is entered: the call is refused while `throwOnToolError` is
  set, or a `wrapToolCall` middleware throws. The parent's run record
  then has the end of that call, `Rejected` for a refusal or a call
  limit and `Failed` for any other exception. It is recorded once the
  child's run is finished. When the process stops before the turn is
  finished too, the next `resume` keeps that end. Lifting the refusal
  does not bring the call back: a new call is needed. A record that is
  full goes without the end.
- A decision for the approval of a child agent whose run had ended is no
  longer answered as if the parent's turn had finished. A `resume` could
  refuse the delegation, finish the child's run and then stop, or lose
  the store's answer, before the parent went on. The next call with the
  approval decision got KAIT-E126 `RunFinished` with the parent's run id
  and the advice to use a new run id, though the parent still waited and
  a `resume` without the decision completed it. It now gets KAIT-E139,
  which says that the approval is no longer waited for, what the status
  of the parent's run is, and to resume it without the decision. On the
  turn routes that is 404 `approval_not_found` instead of 409
  `run_finished`. A parent that did finish still gets `RunFinished`.
- A decision for a child agent's approval that another worker's hold on
  the child's run stops gets KAIT-E126 `StepRunning` with the approval's
  id, and says to pass the same decision again later.
- A decision that was recorded before its run finished counts as applied
  when it is passed again for a child agent's approval, on
  `InMemoryExecutionStore` as on `JdbcExecutionStore`.
- The turn routes no longer answer a conflict about a child agent's run
  as one about the turn: a child's run that the store no longer has gave
  404 `not_found`, "No turn with this id is visible to you", for a turn
  that was there. It is 409 `execution_conflict`.
- The 502 body of a reply that stayed invalid after the repairs
  (KAIT-E105) no longer says "Retry." beside `retryable: false`: the run
  had already asked again as often as `structuredRepairAttempts` allows.
- The numbers of a tool call's arguments and of a recorded JSON result
  keep the spelling they were written with: `19.90` stays `19.90`, and
  `1E+2`, `-0` and an integer of any length stay as they are, in a saved
  conversation, a turn's state, a step's record, the approval a person
  reads and what `pinnedMcpTools` and `mcpTools` send. A store or a
  resume used to turn `19.90` into `19.9`, which changed the arguments a
  person had approved. A turn paused by an earlier build whose numbers
  were already changed stays refused: end it with `finishRun` and start
  a new one.
- A write tool that completed under a `wrapToolCall` middleware which
  then threw is recorded completed, with its result, where it was
  recorded failed or left unknown.
- A turn whose approved write changed its own domain version, or whose
  approver's or requester's permission changed after the write ran, can
  be resumed: a call that has a record is answered by it before anything
  is checked again. Of a step whose earlier write made another call
  stale, only that call is refused.
- A turn can be resumed after a `beforeModel` hook shortened its history.
- A run whose timeout expires while its `afterAgent` hooks run returns
  what the hooks were told: the answer, or the failure.
- A store call that may have recorded the start of a write leaves the
  call `Unknown`, where it was `Failed`, since another process can find
  the step started. A write retried under its key stays `Unknown` when a
  later attempt is refused.
- An SSE stream whose run fails with an `IOException`, from a hook
  for example, ends with an `error` event and the failure is logged
  (stable API behaviour). The routes and `writeAgentSse` took it for a
  client that had left, so the stream just stopped. Whatever the write to
  the client throws ends the stream without an event.
- A write that may have taken effect on another Kait server stays
  unknown on this side (kait-mcp, experimental): `Server.kaitTools` marks
  such a result in its `_meta` with `dev.ryvn.kait/outcome` = `unknown`,
  and `mcpTools` and `pinnedMcpTools` then throw
  `UnknownToolOutcomeException` (KAIT-E123) with the key they sent, where
  the write was recorded failed and could be asked for again. An exported
  write declared with `WriteRepeat.NewWrite` takes the key an imported
  write sends, as `<tool name>:<key>`, where it made a new one on every
  call. A key function it declares still decides alone.
- A run whose record is full at 100,000 events can be brought to its
  end. A started step can still be completed, failed or reconciled, the
  run can still be finished, and a run lease can still be taken; all of
  them were refused, so the outcome of a write that had run could not be
  recorded. A change that starts more work is refused as before.
- When a run's record fills up while a tool call with a step runs, the
  step, the call's outcome and what a listener is told are what the call
  ended with. The full record refused the call's own end event, so a
  write ended with KAIT-E123 and its step stayed started though its
  outcome was known. That event is now left out, and the next model call
  is what the full record refuses.
- `summarizationMiddleware` no longer replaces the history with a summary
  that was cut short (stable API behaviour). One whose finish reason is
  `Length` or `ContentFilter` fails the run with `ProviderException`
  KAIT-E301, as an empty one does, and the stored history stays. Raise
  the summary model's output limit, lower `maxSummaryInputTokens`, or
  pass another model. A summary with `Unknown` is used as before.
- A reply the provider's content filter cut, where a typed answer is
  expected, stops the run with `ModelRefusalException` (KAIT-E117), as a
  refusal does. It used to be read as invalid JSON and spend the repair
  calls on a request the filter had already stopped, and a tool call in
  it could run. A text answer is still returned with
  `finishReason = ContentFilter` (stable API behaviour).
- The model no longer reads the name of the person who decided an
  approval. When the approver rule stopped accepting that person before
  a retry of the write, the refusal the model read named them; it now
  says only that the rule does not accept whoever decided, and the
  exception's `cause` names them.
- An imported MCP tool no longer gives the model an empty success when
  its result holds only an image, audio or a resource. Each kind of
  block Kait leaves out adds one line to what the model reads, in
  order, such as `[image/png content not shown]` or `[resource content
  not shown]`, beside any text or structured content. The content
  itself is still not forwarded. An error result with no text says so
  and names what it held.
- `openAi(...)` reads `Retry-After` strictly and to the millisecond
  (stable API): seconds in ASCII digits, with or without decimals, or an
  HTTP date in any of its three forms on a real calendar day in GMT,
  rounded up to the millisecond, where it used to drop the fraction of a
  second of a date and accept a signed number. A date already past is 0, two
  `Retry-After` headers or a malformed value give none.
- A rejected answer and its `reask` feedback no longer move after
  newer tool evidence in what the model is sent (stable API). When a
  `beforeModel` hook returned copies of the messages instead of the
  list it got, the runtime appended the rejected answer and the
  feedback at the end, so a later request read question, tool call,
  tool result, rejected answer, feedback. They now go back where they
  were given, before every message that came after them, as without
  such a hook.
- Two different tool operations no longer share an operation id, and
  so no longer share the idempotency key of a write declared with
  `WriteRepeat.NewWrite` or the call id and key of `callAfterApproval`
  (stable API). The parts were joined with `:` and `@` as they were:
  run `a:b` with approval step `c` and run `a` with step `b:c` both
  got `a:b:c@1`, and a write in durable step `z` of run `x:y` and one
  in step `y:z` of run `x` both got `x:y:z@1:1:0`, so a system that
  deduplicates on Kait's key could answer the second write with the
  first one's result. Every run id, step id and call id in an
  operation id now has `%`, `:` and `@` written as `%25`, `%3A` and
  `%40` (`a%3Ab:c@1` and `a:b%3Ac@1`). The same applies to the
  `runId:callId` fallback of `ToolCallRequest.idempotencyKey` and to
  the key of `asUnmanagedPort`. What a downstream system that
  deduplicates on Kait's key sees: ids without those three
  characters, such as the random run ids `invoke`, `stream` and
  `runScope` mint, give exactly the keys 0.1.0-alpha.1 gave; a key
  built from an id that contains one of them changes, so a write
  retried across the upgrade under such an id (a `stream(..., runId)`
  turn retried, a plain run scope or `asUnmanagedPort` call replayed
  under the same run id) reaches that system as a new write. Give
  such a write a key function, or let runs in flight finish before
  upgrading. Records written by 0.1.0-alpha.1 stay readable: steps are
  found by step id and version, a recorded `durableStep` or
  `callAfterApproval` still never runs again, and a recorded intent
  keeps the `idempotencyKey` it was written with, so reconcile a step
  left started by that key.
- `InMemoryConversationStore` no longer reuses a version after it
  evicts a conversation. It now shares the version rule of
  `InMemoryCheckpointer`: one counter per store, never reused, so a
  writer holding a version of an evicted conversation fails with
  KAIT-E124 when the conversation is created again instead of
  overwriting it.
- A completed write of a turn no longer runs again when its run
  disappears from the execution store under a second resumer. Of two
  resumes in flight, the first could finish the turn, the in-memory
  store could then evict the finished run, and the second created the
  run again at version 1, without its step records, and ran the write
  again. A run scope that already read its run now gets KAIT-E126
  `RunNotFound` when the run is gone, and never creates it again.
  `InMemoryExecutionStore` takes run versions from one counter of the
  whole store, so a run created again under an evicted run's id never
  gets a version the evicted run had. `ExecutionStoreContract` checks
  this through the new `removeFinishedRun` hook. `JdbcExecutionStore`
  still numbers a run whose rows were deleted with SQL from 1 again,
  as before; not doing so needs a schema change.
- A turn of `start` or `resume` that fails with a provider failure
  that can pass (a rate limit, KAIT-E302, or KAIT-E301 with no status
  or a 5xx) keeps its run state instead of finishing, as a timeout
  already did, so a resume goes on from the recorded state without
  running a recorded write again; before, the turn was finished and
  lost to a transient error. The `kaitTurns` routes mark a failure
  `retryable: true` only when repeating the same request can succeed:
  never on a start request, whose run then exists (a failure that kept
  the turn says to resume it), never for a failure that finished the
  turn (it says to start a new turn), and never after a write ran.
- The `kaitRuns` events route no longer marks the failure of an
  observed run `retryable: true` when the run called a write's
  handler: the write was recorded in the run's coroutine, not the
  observer's request. A `RunRegistry` run now records its writes and
  tells them to the `WriteCallRecorder` in an observer's context
  before that observer gets the run's failure.
- `KaitRunScope.withDeadline` reports KAIT-E103 only when its own
  timeout expires. A timeout inside the block that expires first now
  throws its own `TimeoutCancellationException` unchanged instead of
  KAIT-E103 naming the outer deadline.
- A caller's `withTimeout` around `invoke` or `stream` no longer
  reaches afterAgent hooks as `RunEnd.Failed` with KAIT-E103 for the
  run's `timeout` (stable API); the run ends `Cancelled`, and the
  caller's exception is thrown as before. The error result of a tool
  whose own `withTimeout` expired no longer tells the model to raise
  the tool timeout.
- The built-in JSON and SSE routes no longer mark a failure
  `retryable: true` after a write tool's handler ran in the request
  (stable API), so a client that repeats only retryable requests no
  longer repeats that write; a rate limit after a `WriteRepeat.NewWrite`
  write ran the write again under a new key. Such a failure keeps its
  status, type and code, says in its message that a write already
  ran, and has `retryable: false`. A failure before any write, or
  after only read tools, is unchanged. The runtime tells the new
  `WriteCallRecorder` coroutine-context element each time a write's
  handler is about to run, and the routes install one; your own route
  gets the same rule with the new `kaitHttpError(error, afterWrite)`.
- `callAfterApproval` no longer lets a second process report an
  approval step's outcome unknown while the first may still be about
  to run its tool. The one store write that starts the step and uses
  the approval now also records an owner and a lease end (`owner`,
  `leaseUntil`, on the store's time) in the step's intent. Only the
  owner calls the handler, and only while the lease is live; another
  process that resumes the run meanwhile gets KAIT-E126 with reason
  `StepRunning` instead of `StepOutcomeUnknown`, and the unknown
  outcome only after the lease ended. The lease defaults to the
  agent's run timeout plus 30 seconds (10 minutes and 30 seconds
  without a run timeout) and is set per call with the new `lease`
  parameter. The runtime enforces the lease, not the store. The lease
  is also the handler's deadline: the owner runs the handler under a
  deadline at the lease end, read on the store's time when the call
  starts, and a handler still running then, retries included, is
  cancelled and the call's outcome is unknown whatever the handler
  then returns or throws (one that catches the cancellation, or blocks
  its thread and returns late, included), never retried
  automatically, never `Completed` and never `Failed`; the step stays started, so every
  later resumer reports it `StepOutcomeUnknown`, never `StepRunning`.
  The same holds for every write of a turn of `start` and `resume`. A
  `toolTimeoutMiddleware` shorter than the lease still ends the call
  first, with its own outcome. Kait cannot stop what a tool started
  outside the process: a tool whose remote side keeps acting after
  cancellation can still take effect after the outcome was reported
  unknown, so for such a tool unknown means "may still land"; make
  cancellation stop the effect, or reconcile by the idempotency key.
  No schema change: steps started by 0.1.0-alpha.1 carry no lease and
  are unknown at once, as before.
- `callAfterApproval` no longer hands a recorded step's result to a
  caller with another binding. A step it started names its approval,
  and its record is returned only to a call with that approval's
  principal, tenant, domain version and arguments; any other call
  gets KAIT-E126 with reason `ApprovalBindingMismatch` (outcome
  `Rejected`), no result, and the tool does not run. The check comes
  before a started step's unknown outcome is reported. Records written
  by 0.1.0-alpha.1 name their approval the same way and are checked
  the same way; a record whose approval the run does not hold is
  checked by the tool and arguments hash in its intent, and a record
  without an approval id (a denial, or one written by hand) is still
  read by every call of the step.
- `callAfterApproval` uses its approval where the tool's handler is
  called, after every `wrapToolCall` middleware, instead of before the
  middleware ran. A middleware that answers without calling the
  handler no longer has its answer recorded as the step's result, and
  a middleware that throws before the handler no longer leaves the
  step started with an unknown outcome: in both cases no step is
  started, the run stays waiting, and the next call can still run the
  tool under the same approval. The approval's expiry is checked again
  at that point; one that expired while middleware ran throws
  KAIT-E126 `ApprovalExpired` and the tool does not run.
- The error a call ends with after retries carries the failures of its
  earlier attempts as `suppressed`, for model calls and tools, and a
  cause `openAi(...)` had to redact keeps its stack trace.
- `openAi(...)` reads `retry-after-ms`, before `Retry-After`, and keeps
  the wait of a 408 or 409.
- A cancelled or failed call never waits without limit on code that is
  not its own: the `ToolFinished` event for a collector that takes no
  more events, `InterruptedWriteRecorder` and a listener told of a
  failure each get 10 seconds, and running over is suppressed into the
  failure.
- A run scope with many child coroutines no longer walks all of them on
  each call to find out whether the caller belongs to it: it walks from
  the caller up.
- `createSchema()` and `migrateSchema()` of both JDBC stores wait on
  SQLite while another connection is writing. On tables that exist they
  read before they wrote, and SQLite refuses the write lock at once to a
  transaction that has read, so a process that started beside one that
  was writing could fail with `SQLITE_BUSY` within a second, whatever
  the busy timeout.

### Not in this release

Considered for this release and not in it:

- Run records of plain `invoke` and `stream` calls. Only turns and run
  scopes over an execution store have one.
- A trace span for the time a turn waits for an approval. The run's
  span ends at the pause (docs/guide/tracing.md).
- A refusal of an imported MCP tool whose server marks it both
  read-only and destructive. Kait reads neither mark: a tool is a write
  unless you name it in `readOnly`.
- A machine-readable list of what Kait relies on the host to provide,
  and a check of it. docs/guarantees.md names those premises in words.
- A check at start-up that an execution store of your own keeps the
  store contract. Run `ExecutionStoreContract` from `kait-test` against
  it.
- Splitting the run loop, one long internal function, into smaller
  ones. This changes nothing for callers.

## [0.1.0-alpha.1] - 2026-12-21

Kait `0.1.0-alpha.1` is the first alpha of a Kotlin agent toolkit for
JVM backends: an agent loop with typed tools, structured output,
streaming, middleware and production defaults, an OpenAI provider,
Ktor routes, and a fake model for offline tests. Published artifacts,
group `io.github.ryvn-dev`: `kait`, `kait-api`, `kait-core`,
`kait-middleware`, `kait-openai`, `kait-ktor`, `kait-test`. Each jar
declares an `Automatic-Module-Name` (`dev.ryvn.kait` for `kait`,
`dev.ryvn.kait.<suffix>` for the others). JVM 17 bytecode; built with
Kotlin 2.5.0, with the published modules compiled at language and API
version 2.2; consumer Kotlin 2.2.0 and 2.5.0 tested; Ktor 3.6.3,
kotlinx.coroutines 1.11.0, kotlinx.serialization 1.11.0
([docs/compatibility.md](docs/compatibility.md)). Runnable examples
live in `examples/`.

Stable API is every public declaration in a published module that is
not marked `@ExperimentalKaitApi`. Experimental declarations need an
opt-in (`@OptIn(ExperimentalKaitApi::class)`) and may change or be
removed in any release. In an alpha, stable API may still change;
every breaking change to it is listed in this file with an upgrade
note. Public value types that may gain fields are plain classes with
value `equals`, `hashCode` and `toString`, so a field can be added
later without breaking binary compatibility; `gradle/data-classes.txt`
lists the data classes that remain.

### Upgrading

Code written against the unreleased source needs the changes below.

Every write tool names its idempotency key. `writeTool` without
`idempotencyKey` no longer compiles, and `externalTool` with
`writes = true` and no `idempotencyKey` fails registration with
KAIT-E211. Pass a function deriving the key from the call, or
`RepeatIsNewWrite` where a repeated call is harmless:

```kotlin
// before
writeTool<Refund>("refund", "Refund an order", allow = { _, _ -> ToolDecision.Allow }) { refund, _, key -> refunds.issue(refund, key) }
// after
writeTool<Refund>("refund", "Refund an order", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { refund, _ -> "refund:${refund.orderId}" }) { refund, _, key -> refunds.issue(refund, key) }
// or, where a repeat is harmless (the old default key)
writeTool<Cancel>("cancel_order", "Cancel an order", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = RepeatIsNewWrite) { input, _, _ -> orders.ensureCancelled(input.orderId) }
```

A write under `ToolRetryPolicy.Transient` whose last attempt throws
`ToolException` after an earlier attempt failed some other way now
ends `Unknown` (`UnknownToolOutcomeException`, KAIT-E123, with the
`ToolException` as its cause) instead of `Failed`: the earlier
attempt may have landed. Code that caught `ToolException` from such a
call catches KAIT-E123 too and reconciles by its `intentId`; inside
`durableStep` the step stays Started.

A `RepeatIsNewWrite` write called through a run scope's tool port
inside `durableStep` is now keyed
`runId:<step id>@<version>:step:index` instead of `runId:step:index`.
Reconcile a step left Started before the upgrade by its old key.

A write tool's handler always receives the input, the context and the
call's idempotency key. The `writeTool` overloads whose handler took
only `(input)` or `(input, context)` are removed, because they could
not pass a declared key on to the system the tool writes to. Take the
key and pass it on, or name it `_` where that system cannot take one:

```kotlin
// before
writeTool<Charge>("charge", "Charge a card", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { c, _ -> "charge:${c.orderId}" }) { charge -> payments.charge(charge) }
// after
writeTool<Charge>("charge", "Charge a card", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { c, _ -> "charge:${c.orderId}" }) { charge, _, key -> payments.charge(charge, key) }
```

`Checkpointer` has a new abstract member, `versioning`, and the agent
picks compare-and-set saves by it, not by the checkpointer's class, so
a wrapper around `InMemoryCheckpointer` or `ConversationStoreCheckpointer`
keeps their version check when it forwards `versioning`
(`Checkpointer by inner` does). Your own checkpointer declares it:

```kotlin
// before
class AuditedCheckpointer(private val inner: Checkpointer) : Checkpointer { /* load, save */ }
// after: keep the wrapped checkpointer's compare-and-set
class AuditedCheckpointer(private val inner: Checkpointer) : Checkpointer { override val versioning get() = inner.versioning; /* load, save */ }
// or, for a store that cannot compare-and-set (a concurrent turn can be lost)
class FileCheckpointer : Checkpointer { override val versioning = CheckpointVersioning.LastWriterWins; /* load, save */ }
```

Under `CompareAndSet` the agent loads and saves through the named
store, not through `load` and `save`; a wrapper that observes the
agent's saves wraps that store.

Experimental `durableStep` takes a required `boundTo`, the input the
step's work is for (a `JsonElement`, or a `String`). Its hash is
stored in the step's intent, and a record bound to other input, or to
none, throws `KaitConfigurationException` KAIT-E133 before the block
runs or a recorded result is returned. Bind a step whose work depends
on no input to a constant naming that work:

```kotlin
// before
durableStep<BookingConfirmation>("book-room", 1) { bookRoom(request) }
// after
durableStep<BookingConfirmation>("book-room", 1, boundTo = Json.encodeToJsonElement(request)) { bookRoom(request) }
```

There is no migration from records written before this change: their
steps carry no binding and fail with KAIT-E133, and `createSchema()`
refuses the version 1 JDBC execution tables they live in with
KAIT-E217. Finish those runs with the build that wrote them, then
start new tables (another `tablePrefix`).

Experimental `callAfterApproval` keeps nothing in the run's state any
more. It used to write `{"v":1,"approvals":[...]}` there, so an
application state of another shape failed with
`IllegalStateException`, and an application save dropped the
approval. Now a step's approval is the last approval record requested
for that step, the state is never read or changed (only the run's
status is), and any JSON your application saves there is kept. An
`ExecutionStore` of your own must list a run's approvals in the order
they were requested and never change them in `saveRun`;
`ExecutionStoreContract` checks both. The JDBC execution tables are
schema version 3, with a `run_version` column on the approvals table,
and `createSchema()` refuses version 2 tables with KAIT-E217; there is
no migration, as above. A step result you record by hand for it is read
whatever its shape: `completeStep` replays as a success and `failStep`
as a failure, where an `outcome` field in the payload used to decide,
and a non-string `v`, `outcome` or `text` used to throw
`IllegalArgumentException`.

A write inside `durableStep` whose result has outcome `Unknown` now
keeps the step Started when the block returns normally, whether it
went through the run scope's tool port or a nested `invoke`,
`stream`, structured call, run scope or durable step in the block's
coroutines, and whatever `throwOnToolError` says: the call throws
`UnknownToolOutcomeException` (KAIT-E123) with that write's key
instead of recording the block's value as Completed. A block that
caught a nested run's KAIT-E123, or read the model's answer after a
nested write ended Unknown, used to complete the step. The block
cannot opt out; drop the outcome check it no longer needs and
reconcile by the exception's `intentId`:

```kotlin
// before
durableStep<String>("pay", 1, boundTo = order.id) { tools.call(pay, 0, 0).also { if (it.outcome == ToolCallOutcome.Unknown) throw UnknownToolOutcomeException("pay", order.id) }.text }
// after
durableStep<String>("pay", 1, boundTo = order.id) { tools.call(pay, 0, 0).text }
```

A `wrapToolCall` middleware no longer changes the outcome of a call
whose handler ran, except a read's: a write's result keeps the
outcome it ran with and an error flag that follows it, and `Unknown`
stays `Unknown`, whatever result the middleware returns. Middleware
that marked a completed write as an error to steer the model keeps
its text, but the call is reported `Completed`; to refuse a write,
return without calling the handler. Likewise a `wrapModelCall` can no
longer clear a refusal or a `Length` finish reason of the provider
response it got; to recover, call the handler again.

Experimental `RunRegistry.start` is now a `suspend` function, so the
run it starts is charged to the `withBudget` scopes around it. Call it
from a coroutine (a Ktor route handler is one):

```kotlin
// before
fun book(id: String) = registry.start("Book it.", null, intent, id)
// after
suspend fun book(id: String) = registry.start("Book it.", null, intent, id)
```

`kait-test` no longer brings JUnit Jupiter API, so `FakeModel` users
get no JUnit and keep their own JUnit version. A test extending
`ExecutionStoreContract` declares JUnit Jupiter itself, for example
`testImplementation("org.junit.jupiter:junit-jupiter:5.10.1")`.

### Added

#### `kait` (published, stable)

The default dependency. It has no code of its own and brings
`kait-core`, `kait-middleware` and `kait-openai` as `api`
dependencies. Add `kait-ktor` for Ktor routes and `kait-test` for
tests.

#### `kait-api` (published, stable; experimental parts need opt-in)

The contracts in package `dev.ryvn.kait`: agent, model, tool,
middleware, store and error types. It depends only on
kotlinx.coroutines and kotlinx.serialization; a provider, middleware,
store or runtime can be written against it alone.

- Agents: `Agent<C>` with typed per-run context, and `SimpleAgent`
  without one. `invoke` returns an `AgentResult`; `stream` returns a
  `Flow<AgentEvent>` (`Token`, `ToolStarted`, `ToolFinished`,
  `Completed`), and cancelling the collection cancels the run.
  Structured `invoke<T>` and `invokeStructured<T>` parse the final
  reply into a `@Serializable` type, repair a reply that fails to
  parse, breaks the schema or fails a `validator` inside the same run,
  then throw `StructuredOutputException`. The first brace group that
  decodes to the type is the answer, so a prose group such as
  `{label, score}` before the object is skipped; a JSON object after
  it still makes the reply several objects.
- Builder settings and defaults: `maxSteps` 8, `timeout` 120 s for
  the whole invoke, `maxRetries` 3 (429, 5xx and network errors,
  jittered backoff), `maxProviderAttempts` 64, `modelCallTimeout`
  none, `maxParallelTools` 8, `structuredRepairAttempts` 1,
  `cleanupTimeout` 10 s; a static or per-request `systemPrompt`,
  `temperature`, and `throwOnToolError` (default false: tool errors
  go back to the model). An invalid setting fails when the agent is
  built (`KaitConfigurationException`, KAIT-E216).
- Tools: `readTool` for reads and `writeTool` for writes, with
  `@Serializable` inputs whose JSON schema is generated. A write tool
  requires an `allow` check, which may suspend and returns
  `ToolDecision.Allow` or `ToolDecision.Deny`; `restrictTools` adds
  agent-wide rules. These checks run before the call reaches any
  `wrapToolCall` middleware, and a denied call never runs
  (`ToolDeniedException`, KAIT-E114). A check that throws denies the
  call: the model sees a fixed reason, and listeners get the exception
  as the cause. Writes run one at a time unless declared
  `parallel = true`; reads run concurrently up to `maxParallelTools`.
  Tool names must match `^[a-zA-Z0-9_-]{1,64}$` (KAIT-E213); a second
  tool with a registered name, or a blank or repeated restriction
  name, fails when it is added (KAIT-E216). Tool arguments that are
  not valid JSON never run the tool; the model gets an error result.
  Nor do the tool calls of a reply truncated at the output-token limit
  (`finishReason = Length`): the loop answers them with an error
  result, and a run scope's tool port refuses a call a truncated reply
  of that step carried (`Rejected`, KAIT-E114).
- Idempotency and tool retry: every write tool names its idempotency
  key, and leaving it out does not compile: a function computing the
  key from its input and context, or `RepeatIsNewWrite`, which says a
  repeated call is a new write and keys the call by its operation id
  `runId:step:index`. Either way the handler always receives the key
  (`{ input, context, key -> }`).
  `ToolRetryPolicy.Transient` retries a tool with linear backoff,
  reusing the key; a write tool needs a key function for it
  (KAIT-E209). A retried write is `Failed` only when every attempt
  threw `ToolException`; a last `ToolException` after an earlier
  attempt failed some other way ends `Unknown` (KAIT-E123), since
  that attempt may have landed.
- Tool outcomes: every `ToolStarted` event gets one `ToolFinished`
  while the collector keeps collecting (a collector that cancels gets
  no further event, so a write it cut off has no `ToolFinished` and
  is `Unknown`; a write starts only after the collector took its
  `ToolStarted`, so one it got no `ToolStarted` for never started),
  and results carry a `ToolCallOutcome` (`Completed`, `Failed`,
  `Rejected`, `Cancelled`, `Unknown`). A started write that is
  cancelled is `Unknown`, never `Cancelled`; a write that may have
  taken effect without a confirmed result is
  `UnknownToolOutcomeException` (KAIT-E123). A `CancellationException`
  a tool throws while its run is still active is treated like a tool
  timeout: a failed read, an `Unknown` write; cancelling the run still
  cancels it.
- Middleware: `AgentMiddleware` with six hooks (`beforeAgent`,
  `beforeModel`, `wrapModelCall`, `afterModel`, `wrapToolCall`,
  `afterAgent`) plus `onToolRejected`, or the same hooks inline in
  `middleware { }`. `afterAgent` gets a `RunEnd` (`Completed`,
  `Failed`, `Cancelled`). Once a `wrapToolCall` handler ran, the
  runtime owns the outcome: middleware may change the text, but an
  `Unknown` outcome stays `Unknown` and a write keeps the outcome it
  ran with, in events, durable steps, approval calls, the result and
  what each outer middleware (a listener, say) gets from its handler;
  the result answers the wrapped call whatever tool call id it names. A
  `wrapModelCall` cannot hide a `Length` finish reason or a refusal
  of the last provider response it got, so a rebuilt response never
  runs a truncated tool call.
- History: a `Checkpointer` keeps history by `conversationId`;
  passing a `conversationId` to an agent without one fails with
  KAIT-E210. Every checkpointer declares `versioning`:
  `CheckpointVersioning.CompareAndSet(store)` (experimental) or
  `CheckpointVersioning.LastWriterWins`, which accepts that a
  concurrent turn can be lost. Under `CompareAndSet`, also through a
  wrapper that forwards `versioning`, a save that lost a race throws
  `ConversationVersionConflictException` (KAIT-E124), and the turn is
  not run again.
- Budgets: `withBudget(maxTokens, maxCost, pricing) { }` is a soft
  ceiling shared by every invoke in the block
  (`BudgetExceededException`, KAIT-E111); `TokenPricing` turns usage
  into cost, and `TokenEstimator.Approximate` estimates tokens. A call
  without usage is estimated; one that reports 0 output tokens for a
  reply with text or tool calls keeps its input and has its output
  estimated, in `withBudget` and `budgetMiddleware` alike. Budgets
  count tokens in `Long` and cost in `Double`, so a limit still trips
  past `Int.MAX_VALUE` tokens; `Usage` sums and `totalTokens`
  saturate at `Int.MAX_VALUE` instead of wrapping negative.
- Errors: a sealed `KaitException` hierarchy. Every failure carries a
  `RunOutcome` and a stable code: KAIT-E1xx runtime, E2xx
  configuration and registration (`KaitConfigurationException`), E3xx
  provider; DESIGN.md lists them. A model refusal is kept apart from
  answer text (`ModelResponse.refusal`) and throws
  `ModelRefusalException` (KAIT-E117). A step limit
  (`MaxStepsExceededException`, KAIT-E101) lists and counts only the
  tool calls that ran; a call refused before it ran, such as one from
  a truncated reply, is left out.
- Content parts: `Message.User` and `Message.Assistant` carry
  `ContentPart`s beside text. Parts serialize as a `{type, payload}`
  envelope, unknown types round-trip as `UnknownContentPart`, and a
  provider that cannot send a part fails with KAIT-E212 instead of
  dropping it.
- Experimental: the versioned agent manifest (`manifest()`,
  `manifestJson()`) for tooling and coding agents; `reask(feedback)`
  in `afterModel` (`maxReasks`, default 2, then
  `AnswerRejectedException`, KAIT-E121) with `streamOnlyAcceptedText`
  to hold streamed text until `afterModel` accepts it;
  `KaitRun.callModel`, which meters a model call made by middleware or
  a tool as part of the run, and `KaitRun.attributes`; the event
  envelope (`runId`, `eventId`, `sequence`, `schemaVersion`,
  `encodeAgentEvent` / `decodeAgentEvent`), `AgentEvent.Custom` and
  `stream(..., runId)`.
- Experimental run scope: `runScope` gives a plain Kotlin strategy
  managed model and tool ports (`ModelPort`, `ToolPort`) with the
  loop's gate, budget, timeout, retries and usage accounting, plus
  `childScope` and `withDeadline`. A scope is one run for the agent's
  middleware: `beforeAgent` runs once before the block and
  `afterAgent` once after it with its `RunEnd`, so a listener sees
  the scope's run start and end; each model port call runs between
  `beforeModel` and `afterModel` around `wrapModelCall`, so the input
  guardrail (on the latest user message of each call), summarization
  and the output guardrail run there; a child scope runs its own
  `beforeAgent` and `afterAgent`. `ModelPort.stream` streams one call
  as a cold `Flow<ModelChunk>` (each collection is a new call, no
  retry after the first chunk); its default calls `complete` and
  emits one chunk, so a port that cannot stream still compiles and
  answers, and `asUnmanagedPort` streams through `ChatModel.stream`.
  `runScope(context, events = { ... })` receives the scope's
  `ToolStarted`, `ToolFinished` and streamed `Token` events in one
  gapless sequence under the root scope's run id, with no terminal
  event. Calls that passed `block` as the second positional argument
  (`runScope(context, block)`) now name it: `runScope(context, block
  = block)`.
  The ports work only inside the scope: coroutines its block starts
  (`coroutineScope { async { } }`) stay under the deadline, budget
  and provider attempt limit, and a call after the block returned or
  from a coroutine outside it (another `CoroutineScope`,
  `GlobalScope`, `runBlocking`, `NonCancellable`) throws
  `KaitConfigurationException` KAIT-E125 and calls nothing.
  On a scope backed by an execution store, `durableStep` records
  intent before running and never starts a step twice, and
  `callAfterApproval` runs a write tool only after a person approved
  that exact call, in whichever process resumes the run, keeping its
  approvals as records of their own in the store and never in the
  run's state (docs/durable-steps.md, docs/stores.md). A step whose block throws
  an unknown outcome (KAIT-E123) stays started, never failed, and so
  does one where a write Kait ran in the block's coroutines ended
  Unknown (through the scope's tool port, or a nested `invoke`,
  `stream`, structured call, run scope or durable step, whatever
  `throwOnToolError` says), even when the block returns: the call
  throws KAIT-E123 with that write's key instead of recording the
  step completed. A write in a coroutine that does not inherit the
  block's context is not seen. Any
  other exception from the block is recorded as the step's failure
  and rethrown later as `DurableStepFailedException` (KAIT-E127),
  though Kait does not know whether the block's effect happened:
  check the other system, then reconcile. A result the step's
  serializer cannot encode fails with `KaitConfigurationException`
  KAIT-E132 and leaves the step started; a recorded result
  `durableStep` cannot read fails with KAIT-E132 instead of running
  the step again; docs/durable-steps.md shows the payloads to record
  when reconciling a step by hand. Each step is bound to the
  `boundTo` its caller passes: a record bound to other input fails
  with KAIT-E133 before the block runs or its result is returned. Its tool port refuses a write tool
  declared with `RepeatIsNewWrite` outside `durableStep` with
  `KaitConfigurationException` KAIT-E218 before the tool runs: a
  resumed run could otherwise give a different write the old write's
  `runId:step:index` key, and a system that drops repeated keys would
  answer it with the old write's result. Pass a key function or call
  the write inside `durableStep`, where a tool call's operation id is
  `runId:<step id>@<version>:step:index`, so no other step or version
  shares its key; the step's record, not the key, keeps a completed
  step from running again. A scope without a store keeps
  `runId:step:index`.
- Experimental stores and run observation: `ConversationStore`
  (compare-and-set saves); `ExecutionStore` (run snapshots, step
  records and approvals, written with compare-and-set so a stale view
  records nothing, KAIT-E126; a finished run is never changed again,
  an approval of a finished run cannot be decided, and a run's
  approvals load in the order they were requested;
  `StepRecord.Started.startedAt` says when the store recorded a start,
  by the store's clock, null when a store does not record it, so an
  operator can tell how long a step has been Started); `RunRegistry`, which starts a run once
  (charged to every `withBudget` around its suspending `start`)
  under a caller-chosen run id and lets observers replay its events
  from a sequence and follow it live (defaults: 1024 events per run,
  5 minutes retention, 1000 runs; docs/events.md).
- Experimental extension points: the runtime seam (`AgentRuntime`,
  `AgentSpec`, `createAgent(runtime) { }`), `invokeStructuredOutput`,
  `Tool.admit` and `ManagedTool`, `asUnmanagedPort` (its tool port
  turns a tool failure, a non-fatal `Error` included, into the same
  result as a run scope's port), and
  `externalTool`, which registers a tool from a JSON schema as a write
  unless declared otherwise and then requires an `allow` check and an
  `idempotencyKey` (a key function or `RepeatIsNewWrite`, KAIT-E211).

#### `kait-core` (published, stable; experimental parts need opt-in)

The default runtime in package `dev.ryvn.kait.core`.

- `createAgent { }` builds a `SimpleAgent` and `createAgent<C> { }`
  an `Agent<C>` on the built-in loop. Runs with the same
  `conversationId` on one agent instance run one at a time.
- Built-in middleware: `retryMiddleware` (added automatically when
  `maxRetries > 0`; a streaming call is not retried after its first
  chunk), `modelCallLimitMiddleware`, `toolCallLimitMiddleware`, and
  `budgetMiddleware`, a soft per-run token and cost ceiling: every
  call already in flight when the limit is crossed completes, so the
  overshoot is bounded by the calls in flight, one model call when
  they are sequential.
- `InMemoryCheckpointer`, bounded by `maxMessages` (default 100) and
  least-recently-used `maxConversations` (default 1000), with
  version-checked saves. Its versions come from one counter and never
  repeat, also after eviction or `clear`: a run whose conversation was
  evicted or cleared after it loaded fails its save with KAIT-E124,
  whose message says the conversation is no longer stored, and never
  overwrites a turn saved since.
- Experimental: `KaitRuntime`, `InMemoryConversationStore` with
  `ConversationStoreCheckpointer`, and `InMemoryExecutionStore`.

#### `kait-middleware` (published, stable)

Optional production middleware in package `dev.ryvn.kait.middleware`,
built on `kait-api` alone.

- `inputGuardrailMiddleware` and `outputGuardrailMiddleware`: a check
  returns `GuardrailResult.Pass` or `GuardrailResult.Tripwire`, and a
  tripwire throws `GuardrailTripwireException` (KAIT-E112). Under
  `stream()` the output check runs after the text was streamed unless
  `streamOnlyAcceptedText = true`.
- `toolTimeoutMiddleware` (an error result for the model by default,
  or `ToolTimeoutException`, KAIT-E113) and
  `toolOutputLimitMiddleware` (truncate or error), each with per-tool
  overrides. A write whose call completed stays successful under the
  output limit in both modes, with a notice that the write completed
  and no request to call it again, so a model that follows the notice
  does not write twice.
- `listenerMiddleware(AgentListener)`: run, model-call and tool-call
  records; a failing listener does not change the run unless
  `ListenerFailureBehavior.Throw` is set.
- `summarizationMiddleware(model, triggerTokens)`: replaces older
  history with a summary once it reaches the token trigger, keeping
  the last `keepMessages` (default 20); inside a run the summary call
  is metered as part of it and skips `wrapModelCall` middleware, and
  outside a run it is a direct, unmetered model call.

#### `kait-openai` (published, stable)

`openAi(apiKey, model, ...)` returns an `OpenAiChatModel` for OpenAI
and OpenAI-compatible endpoints: Chat Completions by default, the
Responses API with `api = OpenAiApi.Responses`, streaming, native
structured output (strict by default) with a retry without the
response format when an endpoint rejects it, model refusals,
`reasoningEffort` and `extraBody`, and API keys redacted from error
messages. A 429 is a `RateLimitException` (KAIT-E302) with the
provider's `Retry-After` when it sent one, except one for an exhausted
quota (`insufficient_quota`, in the HTTP status, a 200 body or a
stream), which is a `ProviderException` (KAIT-E301) with status 429 or
200 that is not retried and that the Ktor routes mark not retryable. `close()` closes an HTTP
client it created. A streamed tool call keeps the first
non-empty id and name the provider sends and ignores later ones, so an
endpoint that repeats the full name in every delta yields the name
once; argument fragments are appended in order. A Chat Completions
tool-call delta without `index` continues the current call, or starts
the next one when it carries a different non-empty `id`, so several
whole calls in one chunk stay separate; a Responses event without an
item id or output index continues the current call.
Message content given as a list of parts, in a Chat Completions reply
or a streamed delta, is the `text` of its text parts joined in order,
other part types skipped; a Responses message may carry its content as
a string. Content that is neither null, a string nor such a list, a
text part without string text, and a Responses text delta that is not
a string are a `ProviderException` (KAIT-E301), never an empty answer.
A token count in another integral notation (`12.0`, `"12"`) is read
as that integer; usage with a count missing, negative or not an
integer, or with only `total_tokens`, is reported as unknown (`null`),
never as zeros, in both APIs and both streaming modes, so budgets
estimate the call. A Responses stream whose `response.completed` or
`response.incomplete` carries no output items (absent or empty)
completes from the text and function calls already streamed, with the
terminal event's usage and status; only when nothing was streamed
either is a missing output (or a missing `response` object) a
`ProviderException`. A streamed function call that a non-empty output
leaves out is kept. A Chat Completions choice without a message
object, a tool call or tool-call delta that is not an object, a
Responses output item that is not an object, and a refusal part or
refusal delta without string text are a `ProviderException` instead
of being dropped. A missing tool-call id or name still passes through
empty (the loop answers an empty name as an unknown tool), and a
missing or unrecognised finish reason is `Unknown`. The tolerated
response shapes are listed in `docs/limitations.md`; servers other
than OpenAI are untested.

#### `kait-ktor` (published, stable; experimental parts need opt-in)

- `install(Kait) { agent = ...; principalId = { call -> ... } }` and
  `kaitAgent(path)` serve JSON and SSE chat routes; overloads take a
  `SimpleAgent` or a typed-context agent, and
  `agentWithContext(agent) { call -> ... }` binds one at install time.
- History is namespaced under the authenticated principal; the
  client's `conversationId` is never identity, and a request without a
  principal gets 401 unless `allowAnonymous = true`.
- The JSON response carries the id of the run that answered
  (`runId`). Its `usage`, and that of the SSE `completed` event, is
  `null` when the run recorded no tokens, never zeros. SSE opens with a `: connected` comment and sends token,
  tool and completion events, heartbeat comments (default every
  15 s) and a terminal structured `error` event; it answers 200 to
  every request it accepts, and every run failure, also one before
  any model call, is that `error` event. Tool
  arguments and results stay hidden unless `exposeToolPayloads =
  true`. A client disconnect cancels the run.
- Failures map by `KAIT-E*` code to an HTTP status and a `{type,
  message, retryable, code}` body
  ([docs/ktor-errors.md](docs/ktor-errors.md)); a denied tool call is
  403. The chat request body ignores unknown fields; a malformed one
  gets a 400 that names the field and the expected shape, without the
  JSON parser's wording.
- Experimental: helpers for routes you write yourself
  (`conversationIdFor`, `writeAgentSse`, `kaitHttpError`), and
  `kaitRuns` run routes over a `RunRegistry`, scoped to the principal,
  with resume from `Last-Event-ID` or `?from=`.

#### `kait-test` (published, stable; experimental parts need opt-in)

- `FakeModel` scripts replies, streamed chunks, tool calls and errors
  for tests without a network or API key (`FakeModel.scripted`,
  `FakeModel.ofSteps` with `FakeStep`, or a request handler) and
  records every request in `requests`.
- Experimental: `ExecutionStoreContract`, a JUnit 5 test class that
  checks any `ExecutionStore` implementation; declare JUnit Jupiter
  in the tests that extend it, as `kait-test` brings no JUnit. A
  store may leave `StepRecord.Started.startedAt` null; one that fills
  it must use the clock the contract passes, at the start.

#### `kait-mcp` (experimental, unpublished)

Source only in this repository, not in the `kait` artifact. Built on
the official MCP Kotlin SDK 0.16.0. `mcpTools(client, ...)` imports an
MCP server's tools as Kait tools: a tool is read-only only when named
in `readOnly` in code, and every other tool is a write that is denied
unless `allow` approves the call; an imported write is registered
with `RepeatIsNewWrite` and sends its Kait idempotency key, in a run
its operation id, in the call's `_meta` under
`dev.ryvn.kait/idempotencyKey`, a Kait convention a server may
ignore. `Server.kaitTools(context) { }` exposes Kait tools on an MCP
server, keeping each write tool's `allow` check; one fixed context
serves every client, and an exception that is not a `KaitException`
reaches the client only as `Tool '<name>' failed.`

#### `kait-store-jdbc` (experimental, unpublished)

Source only in this repository, not in the `kait` artifact.
`JdbcConversationStore` and `JdbcExecutionStore` over plain JDBC for
SQLite and PostgreSQL (`JdbcDialect`); each exposes its table SQL as
`schema` and can create it with `createSchema()`
([docs/stores.md](docs/stores.md)). `JdbcExecutionStore` reads a
started step's `startedAt` from the steps table's existing
`updated_at` column, which it now sets from its clock, to the
millisecond; no schema change.

### Known limitations

The full list is in [docs/limitations.md](docs/limitations.md). The
main ones:

- No retrieval (RAG) and no multi-agent coordination.
- The built-in loop (`invoke`, `stream`) cannot pause for a person and
  resume later; tool approval there is a decision inside the run.
  Only a store-backed run scope can wait, with the experimental
  `callAfterApproval`.
- `kait-ktor` has no structured-output HTTP endpoint.
- Run observation (`RunRegistry`, `kaitRuns`) is in-process only;
  events are not persisted.
- `kait-mcp` and `kait-store-jdbc` are experimental and unpublished.
- A run scope has no conversation history and no checkpointer: its
  `beforeAgent` and `afterAgent` see no messages and a state they
  return is not used, and `afterModel` edits other than the last
  assistant message are not returned by the port call.
- Child run scopes key tool calls by the root scope's operation ids
  (`runId:step:index`), so two child scopes that name the same step
  and index repeat one call under one idempotency key.
- A key function's key is passed on unchanged, so one not derived
  from the write's arguments can name two different writes after a
  restart.
- `restrictTools` rules run only on calls that go through the agent
  (its loop, its run scope's tool port, `callAfterApproval`), not on
  an unmanaged port, `ManagedTool` (so not `Server.kaitTools`) or
  `Tool.admit`. `ManagedTool` gives a tool declared with
  `RepeatIsNewWrite` a new random key per call, so a retried write is
  not deduplicated. `KaitRun.callModel` skips `wrapModelCall`
  middleware. `ExecutionGuarantees` are declared by the port's
  author and checked by nothing.
- A durable run has no owner, lease or heartbeat: a Started step may
  belong to a process that is still running it. A reconciler that
  records its outcome first wins, the owner's effect can still
  happen, and the owner's record fails with KAIT-E126. Reconcile only
  runs whose owner you know is gone, or steps whose `startedAt` is
  older than a bound longer than your longest step
  ([docs/durable-steps.md](docs/durable-steps.md#reconciling-a-started-step)).
  `StepRecord.Failed` never claims the effect did not happen.
- `RepeatIsNewWrite` keys come from the run id: passing one caller
  `runId` to `stream` for two turns repeats the operation ids, so both
  turns' writes share keys, while a client retrying `invoke` gets a
  new run id and so new keys. A nested `invoke` inside `durableStep`
  keys such a write by its own random run id, which no record keeps.
  Give writes that may be repeated a key function.
- A `Tool` does not carry its context type: one built by a
  `ToolsBuilder` of another context type registers on any agent and
  fails only when called, as a `ClassCastException` error result or a
  denied allow check.
- `OpenAiChatModel` retries without the native response format only
  in `complete`; `stream` surfaces the provider's 400 instead.
- Binary compatibility between 0.x releases is not promised;
  recompile when you upgrade.
