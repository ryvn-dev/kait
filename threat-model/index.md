# Threat model

> Kait 0.4.0-alpha.2. All pages: https://ryvn-dev.github.io/kait/llms.txt

This page says what Kait protects, what it relies on you for, and where it falls short today. Read it before an agent of
yours can change something that matters. The long form, part by part, is in
[Threat model details](https://ryvn-dev.github.io/kait/threat-model-details/index.md).

## Scope

The model is the adversary Kait is built for. Its replies, and every document, tool result and user message that steers
them, can ask for any tool with any arguments. Kait stands between that request and your tool's handler. It checks the
call, asks a person when you said so, records it, runs it, and says what happened, even when a process dies, two
processes race or an answer never comes.

It does not defend against:

- Code in the same process, which can call a handler, subclass `Agent` or change the store without asking Kait.
- A store, a clock or an application that tells it something false.
- What your tools reveal. The model reads every tool result, and what it read can go into its answer or into any other
  tool you gave it.
- What a model writes into a file that something else runs or obeys: a build script, a configuration, a page of
  instructions for another agent. `fileTools` writes only what your `allowWrite` allows, and the check sees the path and
  the text, so name the paths that may be written.
- A wrong or harmful answer in text. Guardrails are yours to add.
- The network, the operating system and the dependencies under it.

Most of what this page covers beyond the plain tool loop is
experimental (`@ExperimentalKaitApi`): approvals by a person, the
execution stores, durable steps, run leases, run records and the turn
and structured-output routes.

## What the runtime guarantees

Each line is an entry of [Guarantees](https://ryvn-dev.github.io/kait/guarantees/index.md), which says
where it is enforced, which tests exercise it, which premises it rests
on and what it leaves out.

- [An unauthorised write never reaches its handler](https://ryvn-dev.github.io/kait/guarantees/index.md#an-unauthorised-write-never-reaches-its-handler)
- [A tool that needs a person never runs from invoke or stream](https://ryvn-dev.github.io/kait/guarantees/index.md#a-tool-that-needs-a-person-never-runs-from-invoke-or-stream)
- [Whether a call needs a person is asked once and kept](https://ryvn-dev.github.io/kait/guarantees/index.md#whether-a-call-needs-a-person-is-asked-once-and-kept)
- [A limit over a turn's calls counts every call that may have taken effect](https://ryvn-dev.github.io/kait/guarantees/index.md#a-limit-over-a-turns-calls-counts-every-call-that-may-have-taken-effect)
- [The limits of a turn go on after a pause or a restart](https://ryvn-dev.github.io/kait/guarantees/index.md#the-limits-of-a-turn-go-on-after-a-pause-or-a-restart)
- [A limit over every run counts a call before it runs](https://ryvn-dev.github.io/kait/guarantees/index.md#a-limit-over-every-run-counts-a-call-before-it-runs)
- [An approval authorises one operation once, for exact arguments](https://ryvn-dev.github.io/kait/guarantees/index.md#an-approval-authorises-one-operation-once-for-exact-arguments)
- [An approval with changed arguments permits only those arguments](https://ryvn-dev.github.io/kait/guarantees/index.md#an-approval-with-changed-arguments-permits-only-those-arguments)
- [The expiry sweep finishes only turns that can run no write](https://ryvn-dev.github.io/kait/guarantees/index.md#the-expiry-sweep-finishes-only-turns-that-can-run-no-write)
- [An approval reference names one approval and reveals nothing](https://ryvn-dev.github.io/kait/guarantees/index.md#an-approval-reference-names-one-approval-and-reveals-nothing)
- [No two operations share an operation id, child scopes excepted](https://ryvn-dev.github.io/kait/guarantees/index.md#no-two-operations-share-an-operation-id-child-scopes-excepted)
- [A write whose step was recorded as completed is not run again](https://ryvn-dev.github.io/kait/guarantees/index.md#a-write-whose-step-was-recorded-as-completed-is-not-run-again)
- [An unknown outcome is never run again automatically](https://ryvn-dev.github.io/kait/guarantees/index.md#an-unknown-outcome-is-never-run-again-automatically)
- [A turn does not end while a write of it has no known outcome](https://ryvn-dev.github.io/kait/guarantees/index.md#a-turn-does-not-end-while-a-write-of-it-has-no-known-outcome)
- [At most one process starts a call](https://ryvn-dev.github.io/kait/guarantees/index.md#at-most-one-process-starts-a-call)
- [A leased run's started step is never entered again](https://ryvn-dev.github.io/kait/guarantees/index.md#a-leased-runs-started-step-is-never-entered-again)
- [The owner holds a lease while it runs a call](https://ryvn-dev.github.io/kait/guarantees/index.md#the-owner-holds-a-lease-while-it-runs-a-call)
- [The lease is the handler's deadline](https://ryvn-dev.github.io/kait/guarantees/index.md#the-lease-is-the-handlers-deadline)
- [Nothing new starts once a run is cancelled](https://ryvn-dev.github.io/kait/guarantees/index.md#nothing-new-starts-once-a-run-is-cancelled)
- [A recorded result is replayed only under its own binding](https://ryvn-dev.github.io/kait/guarantees/index.md#a-recorded-result-is-replayed-only-under-its-own-binding)
- [A paused turn resumes only with the same owner, tool shape and call binding](https://ryvn-dev.github.io/kait/guarantees/index.md#a-paused-turn-resumes-only-with-the-same-owner-tool-shape-and-call-binding)
- [A resumed turn finds its child run and never repeats the child's write](https://ryvn-dev.github.io/kait/guarantees/index.md#a-resumed-turn-finds-its-child-run-and-never-repeats-the-childs-write)
- [The JSON and SSE routes never say retryable after a write ran](https://ryvn-dev.github.io/kait/guarantees/index.md#the-json-and-sse-routes-never-say-retryable-after-a-write-ran)
- [The turn routes never say retryable after a write ran](https://ryvn-dev.github.io/kait/guarantees/index.md#the-turn-routes-never-say-retryable-after-a-write-ran)
- [A timeout is reported by the bound that owns it](https://ryvn-dev.github.io/kait/guarantees/index.md#a-timeout-is-reported-by-the-bound-that-owns-it)
- [In-memory conversation store versions are never reused](https://ryvn-dev.github.io/kait/guarantees/index.md#in-memory-conversation-store-versions-are-never-reused)
- [JDBC conversation versions survive SQL deletion](https://ryvn-dev.github.io/kait/guarantees/index.md#jdbc-conversation-versions-survive-sql-deletion)
- [Direct checkpointer writers cannot overwrite each other](https://ryvn-dev.github.io/kait/guarantees/index.md#direct-checkpointer-writers-cannot-overwrite-each-other)
- [Reask keeps history order](https://ryvn-dev.github.io/kait/guarantees/index.md#reask-keeps-history-order)

## What is trusted

Kait does not check these. The right column is what can happen where one of them is wrong.

| Part | What a bug there could do |
|---|---|
| The principal and tenant your application passes | One person reads another's history, resumes their turn or decides their approval |
| Your `allow` check | A write runs that should not have. Kait enforces the answer, not its correctness |
| The folder your application gives `fileTools` | The model reads files it should not. Kait keeps it inside the folder, not away from a file in it |
| Every other program that can write in that folder | A link that it puts there while a call runs can lead the call out of the folder |
| Your choice of `readTool` or `writeTool` | A write declared as a read runs with no required check, no idempotency key and no unknown outcome |
| The store's compare-and-set | Two processes both start one call, or a stale save replaces a newer one |
| The store's clock | An approval lives longer than you set, or a lease ends while its owner still runs. On SQLite the clock is the host's |
| The systems your writes call dropping a repeated idempotency key | A retry, or a repeat after an unknown outcome, takes effect twice |
| Cancellation stopping what a handler started | The effect lands after the call was reported unknown |
| An MCP server reading the key Kait sends in `_meta` | As for any other system: a repeated call takes effect twice |
| The model provider | It sees every message, tool description, result and changed argument. The tool-call ids and finish reason it sends are used as sent |
| The JVM, the Kotlin libraries and Ktor | Anything |

## The host

Only your application can do the following:

- Authenticate, and take `principalId`, `tenantOf` and an approver's
  name from that session, never from the request.
- Write an `allow` check for every write, and a check on every read
  whose results not every user may see. Where an approval rule adds up
  amounts, let `allow` refuse one that is negative or out of range.
- Declare `requireApproval` for writes a person must see, with an `approvers` rule that refuses the requester and other
  tenants. The rule decides, and one that accepts everyone lets people approve their own requests.
- Derive idempotency keys from the business request, such as an order
  id, and call systems that drop a repeated key.
- Pass cancellation on to the remote request, or reconcile by the key
  before you act on an unknown outcome.
- Restrict and encrypt the database. Whoever can write to it can approve
  anything, and a paused turn is stored there as plain JSON unless you
  give the JDBC stores [a codec](https://ryvn-dev.github.io/kait/guide/encrypt-stored-text/index.md).
- Set TLS, rate limits, CORS and, with cookies, CSRF protection. Call
  `finishExpiredTurns` on a schedule: Kait does not sweep by itself.

## Known holes

Kait does not stop these today. [Limitations](https://ryvn-dev.github.io/kait/limitations/index.md) describes each one.

- A write tool can run more than once, and only the system it calls can
  drop the repeat: [writes that can run twice](https://ryvn-dev.github.io/kait/limitations/index.md#writes-that-can-run-twice).
- An effect can land after its call was reported unknown, and outside a
  run lease a started step does not say whether its owner is alive:
  [unknown outcomes and owners](https://ryvn-dev.github.io/kait/limitations/index.md#unknown-outcomes-and-owners).
- `Tool.admit` called directly skips `restrictTools` and middleware:
  [paused turns and approvals](https://ryvn-dev.github.io/kait/limitations/index.md#paused-turns-and-approvals).
- `callAfterApproval` without an approver rule accepts a decision by
  anyone but the requesting principal, of any tenant:
  [paused turns and approvals](https://ryvn-dev.github.io/kait/limitations/index.md#paused-turns-and-approvals).
- An approval rule that counts a turn's calls sees one tool in one turn,
  so two turns, or two tools, can each stay under the limit:
  [paused turns and approvals](https://ryvn-dev.github.io/kait/limitations/index.md#paused-turns-and-approvals).
- A paused turn's history, calls and arguments are stored unencrypted
  unless you give the JDBC stores a codec, and one that is never resumed stays until you delete it:
  [paused turns and approvals](https://ryvn-dev.github.io/kait/limitations/index.md#paused-turns-and-approvals).
- Processes on SQLite, or on a store given a `clock`, disagree about
  expiry and leases by the skew between their hosts:
  [paused turns and approvals](https://ryvn-dev.github.io/kait/limitations/index.md#paused-turns-and-approvals).
- Only the finish reason `Length` marks a reply as cut off, so calls of
  a reply cut off for another reason run when their arguments parse:
  [tools and concurrency](https://ryvn-dev.github.io/kait/limitations/index.md#tools-and-concurrency).
- A model call made through `KaitRun.callModel` skips guardrails,
  listeners and the budget middleware's check:
  [tools and concurrency](https://ryvn-dev.github.io/kait/limitations/index.md#tools-and-concurrency).
- An imported MCP write the server answers with an error counts as
  failed on the server's word, so the model may call it again, unless
  the server marks it as unknown, as a Kait server does:
  [tools and concurrency](https://ryvn-dev.github.io/kait/limitations/index.md#tools-and-concurrency).
- A run started once and watched by id is known only to its own process;
  a start anywhere else runs it again:
  [watched runs and history](https://ryvn-dev.github.io/kait/limitations/index.md#watched-runs-and-history).
- Deleting a run with SQL leaves its record's ids behind and lets the
  store use its version numbers again: [storage](https://ryvn-dev.github.io/kait/limitations/index.md#storage).
- OpenAI-compatible servers other than OpenAI and Ollama are untested:
  [endpoints](https://ryvn-dev.github.io/kait/limitations/index.md#openai-compatible-endpoints).

## Known bugs

Behaviour you might not expect, each pinned by a test whose name starts
with `current behaviour`. `./gradlew checkThreatModel` fails when such a
test is missing from this list, or when the list names a test that does
not exist.

- `ApprovalAndBudgetContractTest.kt`:
  `current behaviour - number spelling changes the canonical hash`.
  An approval for `1.0` does not permit `1`. The call asks again.
- `BuilderValidationAndTenantTest.kt`:
  `current behaviour - typed tenant context alone does not namespace conversation history`.
  Two tenants using one conversation id share its history unless the id
  names the tenant, as `conversationIdFor` does.
- `CurrentBehaviourCharacterizationTest.kt`:
  `current behaviour - a tool built for another context type registers and fails only when called`.
- `CurrentBehaviourCharacterizationTest.kt`:
  `current behaviour - a caller run id reused for a second stream turn repeats its operation ids`.
  A system that drops repeated keys then drops the second turn's write.
- `CurrentBehaviourCharacterizationTest.kt`:
  `current behaviour - a retried invoke gets a new run id and so a new NewWrite key`.
  A repeated request is a new write unless you derive the key yourself.
- `HandWrittenFanOutTest.kt`:
  `current behaviour - a hand-written first two of three picks other winners on a second entry and the bound step refuses`.
  Coroutines keep nothing: store the answers and which were kept.
- `HandWrittenFanOutTest.kt`:
  `current behaviour - a hand-written loser that writes is cancelled in its write and writes again on the next entry`.
  Let no branch that can be cancelled write; write after the answers.
- `HandWrittenPlanTest.kt`:
  `current behaviour - a hand-written plan that starts or resumes each step cannot pass a finished step`.
- `HandWrittenPlanTest.kt`:
  `current behaviour - a hand-written plan with a new run id for each entry charges twice`.
- `HandWrittenPlanTest.kt`:
  `current behaviour - a hand-written plan asked from a model again runs a stored turn under another step's name`.
- `JdbcExecutionStoreContract.kt`:
  `current behaviour - a run deleted with SQL and created again reuses its versions`.
- `ManagedStrategyOperationsTest.kt`:
  `current behaviour - a model call made directly by a strategy is not charged to withBudget`.
- `McpCallTimeoutTest.kt`:
  `current behaviour - over HTTP the CIO engine ends a call of 20 seconds at 15, unless the client has kaitMcpTimeouts`.
  The engine cannot be read from the MCP client, so nothing warns.
- `ResumedOperationIdTest.kt`:
  `current behaviour - a declared key reused for other arguments after a restart is passed on unchanged`.
- `RunObservationTest.kt`:
  `current behaviour - a second stream request re-runs the turn and only the caller key prevents a second booking`.
- `TwoProcessTest.kt`:
  `current behaviour - a process killed after a plain keyed write tool call leaves no record and a resuming process runs the tool again`.
  Put such a write inside `durableStep`.

## How it has been tested

- Each guarantee names its test classes, and `./gradlew checkGuarantees` fails when one of them did not run, failed or
  skipped a test. The PostgreSQL classes are the exception. They run only when `KAIT_TEST_POSTGRES_URL` is set, and
  without it the check lets them skip, as long as another class of the same guarantee ran.
- One store contract runs against the in-memory, SQLite and PostgreSQL
  stores.
- Races and crashes run between two real processes. One is killed at each cut of a durable step, and another resumes the
  run.
- Approval hashes and operation ids are also tested on random input from
  fixed seeds.
- Three TLA+ models of the design are checked within stated bounds ([verification](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.2/verification/README.md)). They
  describe the design. No run of the Kotlin code has been compared with them.

Some testing is not done. No outside security review is recorded in this repository, no long-running load test is part
of the build, and the build calls no real model provider.
