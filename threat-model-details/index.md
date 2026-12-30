# Threat model details

> Kait 0.4.0-alpha.1. All pages: https://ryvn-dev.github.io/kait/llms.txt

This page is the long form of the [threat model](https://ryvn-dev.github.io/kait/threat-model/index.md). For each part of Kait it says what can go wrong
there, what the code does about it, and what is left to you. Where this page and [Guarantees](https://ryvn-dev.github.io/kait/guarantees/index.md) differ, the
guarantees page is the promise.

Contents: [the model](#the-model-and-what-it-reads) ·
[tools and the gate](#tools-and-the-gate) ·
[retries and timeouts](#retries-and-toolcalltimeout) ·
[approvals](#approvals-by-a-person) ·
[stores and clocks](#stores-versions-and-clocks) ·
[run leases](#run-leases) · [run records](#run-records) ·
[data at rest and in logs](#data-at-rest-and-in-logs) ·
[HTTP routes](#http-routes) ·
[structured output](#the-structured-output-route) ·
[MCP](#mcp-tools) ·
[skipped tests](#tests-that-are-skipped) ·
[not yet covered here](#not-yet-covered-here)

## The model and what it reads

Whoever writes text the model reads can steer it: a user, a web page, a
document, the result of a tool, the answer of an MCP server. Kait does
not try to detect that. It treats every tool call as a request that may
be hostile, and decides on the call, not on the text that led to it.

- A call never reaches a handler when it names a tool the request did not offer, or when its arguments are not valid
  JSON or do not decode as the tool's input. The model gets an error result.
- Scalars are read leniently. A number sent for a string field arrives as its text, and a numeric string sent for a
  number field is parsed. Check the values that matter in `allow`.
- What a read tool returns goes to the model provider and can be put
  into the answer or into another tool's arguments. A read that not
  every user may see needs its own `allow` check, which is optional for
  reads.

## Tools and the gate

One call passes these in order: the tool's own `allow` check, each `restrictTools` rule, the approval when the tool
needs a person, your `wrapToolCall` middleware, then the handler. A restriction that throws denies the call.

- Whether a tool writes is your word. A write declared with `readTool`
  gets no required check, no idempotency key, and no unknown outcome
  when it fails.
- Middleware can answer in place of the handler. It cannot run the handler twice, before the gate, or after the call
  ended (KAIT-E120), and it cannot change the outcome of a write that ran.
- `Tool.admit` is an experimental way to run one tool without an agent.
  It asks the tool's own check only.
- Code in the same process is trusted. It can call the handler itself,
  subclass `Agent` and use its protected members, or reach Kotlin
  `internal` members from Java.

## Retries and toolCallTimeout

A tool runs once unless you declare
`retry = ToolRetryPolicy.Transient(...)`. Each retry is admitted again
and passes every restriction again. A write with a retry policy needs a
key function, and all attempts send the same key.

The experimental `toolCallTimeout`, off by default, bounds each run of a handler, each retry with its own bound. A tool
declared with its own `timeout` uses that instead. Kait cancels a handler that runs over and drops whatever it returns
later. It cannot take back the effect:

- A read that ran over ends with KAIT-E113, or is retried under `Transient`.
- A write that ran over is retried with the same key only under `Transient`. Otherwise it ends unknown (KAIT-E123),
  because it may have landed, and Kait never runs it again.

A handler that blocks its thread instead of suspending cannot be cancelled at all: the call waits for it.

So a timeout on a write is safe only as far as the system behind it drops a repeated key. The model may also ask for the
write again after an unknown outcome. That is a new operation, and it has the same key only when your key function
derives it from the request. [When a write can run twice](https://ryvn-dev.github.io/kait/production/index.md#when-a-write-can-run-twice) lists the cases.

## Approvals by a person

An approval binds one call: its run, step, tool, exact arguments, principal, tenant and domain version, until it expires
on the store's time. It is checked when it is decided, and again where the handler is called.

- `requireApproval` always takes an `approvers` rule, and Kait asks it
  both times. The rule is yours: one that returns true for everyone lets
  people approve their own requests. `callAfterApproval` takes the rule
  as an option, and without it refuses only the requesting principal.
- The approver's name is what your application passes. On the `kaitTurns` routes it is the authenticated principal, and
  a name in the request body is ignored.
- An approver sees the arguments the model proposed. Whether they understand them is outside Kait. Show the business
  meaning, and use `domainVersion` so that an approval of an old price does not permit a new one.
- With `editable = true` the approver can change the arguments. The model then reads the changed ones, so they reach the
  provider.
- An `approvalRef` is a random handle, not a permission. Its holder
  still has to pass the tenant check and the rule.
- A run is addressed by an id your application chooses. The turn's owner
  is checked on every resume, and another owner is told that the run
  does not exist.

## Stores, versions and clocks

Everything Kait promises across processes rests on the store refusing a change made from a version that is no longer
current. One contract, `ExecutionStoreContract` in `kait-test`, tests the in-memory and JDBC execution stores for that.
Run it against a store of your own.

- A checkpointer that declares `LastWriterWins` cannot refuse anything:
  of two turns on one conversation, one is lost without an error.
- On PostgreSQL, expiry and leases use the server's clock. On SQLite, and for a store given a `clock`, they use the
  clock of each process's host. A wrong clock there makes approvals live longer or leases end early.
- `JdbcExecutionStore` numbers a run created again under a deleted run's
  id from 1, so a writer that still holds an old version can match it
  when the new run is not leased. A change of a leased run, as every new
  turn on this store is, also needs its live lease. Delete runs only
  when no process holds them.
- Whoever can write to the database can approve a call, finish a run or
  forge a result. Kait does not sign or check the rows.

## Run leases

`withRunLease` lets one worker at a time hold a run. A lease lasts 30
seconds on the store's time and is renewed every 10 seconds.

- Every change to a leased run is accepted only under a live lease, and the step a worker started carries its lease's
  number. A later worker never enters a step an earlier lease left started. It gets `StepOutcomeUnknown`.
- When a renewal is refused, or none succeeded for 29 seconds, the worker's block is cancelled. That stops Kotlin code
  at its next suspension point. It does not stop a request already sent, which may land after another worker took over.
- An effect with no store write before it is not guarded. Call
  `checkRunLease(runId)` right before it.
- A run created outside a lease cannot be leased, so a mixed fleet of
  old and new workers does not get these rules for old runs.
- The lease's random value never leaves the store and its holder, and no
  message or log names it.

The approval lease is a different thing. It covers one approved call, and Kait's runtime enforces it. In a leased run the
store also refuses to record that call as failed before `leaseUntil`. For any other run, code of yours that records a
failure by hand has to wait for `leaseUntil` itself.

## Run records

The built-in stores keep a record of each run, for the question "what
happened to this run?". You can hand it to someone who may not see the
conversation.

| A record holds | It never holds |
|---|---|
| kinds of events, their order and times | model text, prompts |
| versions, lease numbers, attempt counts, durations | tool names, arguments, results |
| token counts, `KAIT-E` codes, HTTP status codes | users, principals, exception messages |
| aliases such as `o1` for a call and `a1` for an approval | run, conversation, step or approval ids; the lease's random value |

- The map from aliases to real ids stays in the store, in
  `<prefix>run_record_aliases`. Reading that table gives the ids back.
- The record says whether each call was a write, and when and how often
  it ran. That can say something about a business even without names.
- A change and the store's own events about it commit together. The
  runtime's events are writes of their own, so a crash can leave a
  change without its event. A started write is read from the store's own
  step events for that reason.
- Records are not a tamper-proof audit log: whoever can write to the
  database can change them.
- Nothing deletes them. A record is full at 100,000 events. It then takes the end of a started step and the finish of
  the run, and refuses every other change that would record an event ([storage](https://ryvn-dev.github.io/kait/limitations/index.md#storage)).

## Data at rest and in logs

- A paused turn is stored as plain JSON: the user's message, the history, the step's calls with their arguments, and
  results it already has. Kait encrypts none of it unless you give the JDBC stores
  [a codec](https://ryvn-dev.github.io/kait/guide/encrypt-stored-text/index.md). It is dropped when the turn completes or fails for good. A turn
  nobody resumes stays until you delete it.
- Step records keep each write's result or failure text, and approval
  records keep who decided. Both stay with the run.
- Conversation history is stored as the checkpointer you chose stores
  it, unencrypted in the ones Kait ships unless you give
  `JdbcConversationStore` a codec.
- Kait logs through SLF4J. A failed tool call is logged with the tool's name and run id. Unless the handler threw
  `ToolException`, the exception your code threw is logged too. If your exceptions quote customer data, so does the log.
  `onToolError` replaces the default report.

## HTTP routes

- Kait authenticates nobody. `principalId` has to come from your
  session, and `tenantOf` from the same place. Whoever can set either
  can act as that person.
- The client's `conversationId` selects a conversation within the
  principal's namespace and never names one outside it.
  `allowAnonymous = true` puts every caller into one shared namespace.
- Error bodies carry a type, a safe message and a code. Provider
  answers, exception messages and stack traces stay on the server.
- Tool arguments and results are not sent over SSE unless you set
  `exposeToolPayloads`.
- After a write ran in a request, no failure of a built-in route is
  marked retryable. A route of your own has to do that itself, with
  `kaitHttpError(error, afterWrite)`.
- A client that disconnects cancels the run on the chat routes. A write
  in flight can still land.
- On the turn routes, a turn of another person or tenant, and a
  reference that does not exist, give the same 404.

## The structured output route

`kaitStructuredOutput` answers one `POST` with a value of the type the
server registered.

- The server alone picks the type. A client cannot send a schema, and
  unknown request fields are ignored.
- The value is the model's. It has the right shape. Whether it is true is yours to check before you act on it.
- When the reply stays invalid after the repairs, the body says so (`502`, KAIT-E105) without the model's text.
- The route does not pause for an approval, stream or drop a repeated request. A client that posts twice starts two
  runs, so give the agent's writes a business key.

## MCP tools

An imported tool is a write unless your code lists it in `readOnly`, and
the default check denies it. What a server says about its own tools
grants nothing.

- The server's results are text the model reads, so a hostile server can
  steer the model. Import by name with `expose`.
- An imported write carries a hash of Kait's idempotency key in `_meta`. This is a Kait convention, not part of MCP. A
  server that does not read it runs a repeated call again.
- When a server answers a write with an error, Kait records the write as failed on the server's word. It records the
  write as unknown when the result carries the mark a tool exported with `kaitTools` sends for a write that may have
  taken effect.
- A write you export with `kaitTools` under `WriteRepeat.NewWrite` takes the key a request carries. The caller chooses
  the key, Kait does not check it, and all clients of a server share one key space. So a client that sends another's
  key names the other's write. An `idempotencyKey` function you declare always wins over it.

## Tests that are skipped

Tests marked `@Ignore` never run. The [coverage ledger](https://ryvn-dev.github.io/kait/coverage-ledger/index.md#disabled-tests) names each one and what is
missing for it to pass, and `./gradlew checkDisabledTests` fails when that list and the annotations differ.

These tests depend on where they run:

- Tests whose class name starts with `Postgres` run only when `KAIT_TEST_POSTGRES_URL` is set. Most are in
  `kait-store-jdbc`. The others are `PostgresStructuredOutputRaceTest` and `PostgresIdempotencyKeyRoutesTest`
  (`kait-ktor`), `PostgresReadChildrenTest` (`kait-strategies`) and `PostgresApprovalServiceTest`
  (`examples/approval-ktor-postgres`), which its build leaves out instead of skipping.
- One test of `OpenAiWireEdgeCaseTest` (`kait-openai`), on slow calls through the default HTTP client, is skipped where
  something intercepts HTTP to the loopback address.
- `ReleaseGuardGitTest` (`gradle/release-guard`) is skipped where `git` is not on the `PATH`.
- Two tests of `PromisesTest` (`kait-test`) are skipped where `git` is not on the `PATH`.
- Two tests of `PdfLimitsTest` (`kait-rag-pdf`), on a parser that does not stop in time, are skipped on Windows, which
  has no `mkfifo`.
- One test of `ImportTest` (`kait-tools-sheets`), on an upload that is gone or may not be read, stops before its last
  check and counts as skipped where files have no POSIX permissions or the superuser runs it.
- Tests whose class name starts with `Docker`, 23 in `kait-tools-code` and one each in `examples/code-chart` and `examples/sheet-chat`, run only where
  a Docker daemon can start a container, and no gate runs them: `kait-tools-code/docker-tests.sh` does. Two of them
  need more, a `runsc` runtime and a rootless or user-namespace daemon, and one is skipped where a program in a
  container cannot open the stream that leads out of it.
- The other tests of `kait-tools-code` put a script in the place of the `docker` command and are skipped where there is
  no POSIX `/bin/sh`. `WrapperTest` is skipped where `sh`, `tar`, `timeout` or `python3` is missing, one of its tests where
  there is no `/dev/full`, and one stops before its last checks where the machine's `tar` sends entries of its own
  beside the files it was given. One test of `StartCheckTest`, on a results directory of another user, is skipped where
  the user that runs it cannot give a directory away.

## Not yet covered here

- Child agents. The guarantee is listed in the [threat model](https://ryvn-dev.github.io/kait/threat-model/index.md#what-the-runtime-guarantees). This page
  has no section on them yet.
- Pinned MCP tools.
