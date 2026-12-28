# Search for a history that writes twice

`verifyWrites` in `kait-test` takes your application, stops it at every change it stores, loses and delays its outside
calls, moves the clock, has the model ask twice, and looks for a history in which a write is made twice, dropped, or
reported wrongly. It answers one question: do the writes your script asks for stay right when something fails, or when
the model asks for one of them again? It does not answer what happens when the model asks for something else, such as
one amount in two parts: for that question use [`searchMoves`](search-moves.md), which plays the model. It is
experimental. Every Kotlin snippet on this page compiles in the repository's build, and shows the imports that the ones above it do not.

Rules:

1. Build everything the application keeps in memory inside `app`. It is called again after every stop.
2. Give the agent the `store` of that block, and let its write tools call `system.act(key)` with the idempotency key the
   handler got, in place of the real system. Settle an unknown write with `system.find(key)`.
3. Script the model with `FakeModel.byRound` or `FakeModel.byPrompt`. `FakeModel.ofSteps` begins again after a restart.
4. Put one request into each `call`, with the same business id each time: a caller who got no answer asks again.
5. A `call` that returns says "done" and one that throws says "not done, or not known". `recover` throws while a write is
   open whose outcome is unknown.
6. Run it in `runTest`, where delays take no time. In `runBlocking` every retry really waits, so the search ends after 60
   seconds with pairs left over. Use `runBlocking` only for an application that needs real threads or a real database.
7. A pass says that no counterexample was found in the histories it counts. Read the list "Not searched" in its report.

## The test

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/verify/PayoutsTest.kt#test -->
```kotlin
@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.test.CrashTest
import dev.ryvn.kait.test.CountingSystem
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.test.verifyWrites
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.time.Duration.Companion.hours

@Test
fun `no payout is made twice`() = runTest {
    verifyWrites(
        createStore = { clock -> InMemoryExecutionStore(clock = clock) },
        app = { payouts() },
        keyLifetime = 24.hours, // how long the bank drops a repeated key
    ) {
        call("request") { it.request("p1") }
        call("approve") { it.approve("p1", by = "ann") }
        recover { it.recover() }
    }
}

private fun CrashTest.Process.payouts() = Payouts(store, bank(system), payingModel())

private fun bank(system: CountingSystem) = object : Bank {
    override suspend fun pay(key: String): String = system.act(key, answer = "paid")

    override suspend fun find(key: String): String? = system.find(key)
}

private fun payingModel() = FakeModel.byRound(FakeStep.toolCall("pay", """{"id":"p1"}"""), FakeStep.reply("Done."))
```

The test says how to build the application on a store, what its callers do, and what it does when it comes up. It runs
1000 histories, which is the default `budget`, in a few seconds, and says how many it left out.

## A counterexample

It comes as an AssertionError. The first line of its message says which rule broke, whether it is a rule of Kait or one
of yours, and how to replay the history. This one is from the same application with two differences: it ran on a store of
its own that keeps no [run leases](../durable-steps.md#run-leases), and `approve` asked the bank as soon as the outcome of
a payment was unknown, did not look at `startedHere`, and took "not found" for "not paid":

```text
verifyWrites found a counterexample. Broken rule: A write stored as failed took no effect. This is a rule of Kait.
Replay it with replay = listOf("late@act#1")
Found: step "tool-call:0:0" of run "p1" is stored as failed, and "pay-p1" took effect.
What to do: The application took "not found" for "did not happen" while the first call was still in flight. Look
at startedHere of the ExecutionConflictException: when it is true, this start or resume sent the call itself, [...]
Add  replay = listOf("late@act#1")  to verifyWrites(...) and leave it there: it runs first, and the search goes on
after it.
To run it alone, change no code: KAIT_VERIFY_REPLAY="late@act#1" ./gradlew test --rerun --tests "<this test>"
The history, late@act#1:
  1. The caller calls "request".
  2. Run "p1" stores a request for a person's approval of step "tool-call:0:0".
  3. "request" returns "requested".
  4. The caller calls "approve".
  5. The person's decision, approved, is stored.
  6. The start of step "tool-call:0:0" of run "p1" is stored.
  7. The outside system gets a call with key "pay-p1". The connection breaks, the application sees an IOException, and
     the outside system goes on working [late@act#1].
  8. The application asks the outside system about key "pay-p1": not found.
  9. The end of step "tool-call:0:0" of run "p1", failed, is stored.
  [...]
  15. The write with key "pay-p1" takes effect.
```

A store with run leases, such as the two of Kait, refuses step 9 with `StepRunning` until the lease of the write is over
(`VerifyWritesTest`). What the outside system still does after that lease it cannot know, so the recovery has to
([a recovery that passes](#a-recovery-that-passes)).

Gradle prints only the class of a failed assertion unless you ask for more, and nothing of what a passing test prints:

<!-- illustrative: Gradle test options, not compiled code. -->
```kotlin
tasks.test {
    useJUnitPlatform()
    testLogging {
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStandardStreams = true
    }
}
```

## Keep a found history as a test

Leave the history in `replay` once the application is corrected. It runs first, and the search goes on after it:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/verify/PayoutsTest.kt#replay -->
```kotlin
import kotlin.test.assertTrue

verifyWrites(
    createStore = { clock -> InMemoryExecutionStore(clock = clock) },
    app = { payouts() },
    keyLifetime = 24.hours,
    replay = listOf("late@act#1"), // runs first, and the search goes on after it
) {
    call("request") { it.request("p1") }
    call("approve") { it.approve("p1", by = "ann") }
    recover { it.recover() }
    invariant("at most one payout is made") { assertTrue(system.effects.size <= 1) }
}
```

A history names its faults by the event they come at: `late@act#1` is the first outside call, `stop-after@StepStart#2` the
second start of a write, `again@approve#1` the first `approve`. It stays valid until the scenario no longer has that
event. Then the test fails and says so.

**To run one history alone**, change no code. Set the environment variable `KAIT_VERIFY_REPLAY` for one run of the test:

```bash
KAIT_VERIFY_REPLAY="late@act#1" ./gradlew test --rerun --tests "PayoutsTest"
```

Only that history runs then, whatever `replay` and `budget` say in the test, and its steps are printed even when it
passes. Several go with commas between them. The report begins with "KAIT_VERIFY_REPLAY is set, so nothing was searched".
Name the test with `--tests`, since other scenarios may not have the event. Gradle does not see that the variable changed:
without `--rerun` it takes the result of the run before for this one, so pass `--rerun` also on the first run without the
variable.

`budget = 0` in the test does the same for the histories of `replay`. The test then searches nothing until somebody takes
it out, and still passes, so do not leave it there.

## What the report begins with

The first line of a pass says what was played, and which search answers the question it leaves open. When a write was not
asked for a second time, it says so. Then comes what the configuration of your application leaves open, before the report
says what was searched. Nothing is passed for this: the search reads the configuration that the runs of the scenario
recorded in the store. These are the rows of `notEstablished` in the
[agent manifest](tools.md#error-codes-and-the-agent-manifest), a line each:

```text
The model asked as your script says, and once more for each write. Other orders of calls: searchMoves.
Not established for this application, by its configuration; the list sees names and settings, never code:
  - write-end-needs-a-person (cannotBeVerified), pay: When one of these writes is cut off, nothing here can tell
    whether it took effect. [...] A history with lost, late or stop-in-flight can show it.
  - key-lifetime (cannotBeVerified), pay: A repeat of these writes has no second effect only while the outside system
    remembers the idempotency key. [...] This test declares it with keyLifetime: 1d. [...]
  - recorded-results-are-readable (takenOver), pay: The results of approved calls stay in the execution store. [...]
  - outside-the-agent (lost): A call that goes around the agent has none of its restrictions, middleware, limits,
    steps, records and approvals, and no manifest shows it: [...]
verifyWrites: no counterexample found in 1001 histories of these kinds:
```

A row has its id, the word of its class (`takenOver`, `weaker`, `cannotBeVerified` or `lost`), the tools, middleware or
store it is about, a sentence, and the faults of the search that can show it, when there are any. A pass says nothing
about a row. With a counterexample the rows come after its history. A store that keeps no run records has no
configuration to read, and a line in place of the rows says so.

When the test passes `keyLifetime`, the row `key-lifetime` says the lifetime the test declared, since the search goes by
it. An agent that a tool hands work to, and any other agent the scenario runs, has its own rows after these, under a
line that names it by its tools.

## Keep what was searched as a file

A search covers the rules it checked, with the faults it tried, for one configuration. Later somebody takes an
`invariant` out, or removes an approval from a tool, and the test still passes. One line in the scenario keeps what the
search covered in a file, and the test fails when that no longer matches:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/verify/PayoutsTest.kt#baseline -->
```kotlin
import java.nio.file.Path

verifyWrites(
    createStore = { clock -> InMemoryExecutionStore(clock = clock) },
    app = { payouts() },
    keyLifetime = 24.hours, // how long the bank drops a repeated key
) {
    call("request") { it.request("p1") }
    call("approve") { it.approve("p1", by = "ann") }
    recover { it.recover() }
    baseline(Path.of("kait-verify.json")) // compared when the file is there; written on request
}
```

**Write it.** Run the test once with the environment variable `KAIT_VERIFY_BASELINE=write`, and commit the file. It is
written at no other time. A relative path is taken from the directory the test runs in, with Gradle the project's.

**In CI.** Nothing more is needed: with the file there, a search without a counterexample compares with it. A file that
is not there is no failure, and the report says how to write one. Set `KAIT_VERIFY_BASELINE=require` in CI to fail then
too. A test that keeps a file then also fails when it searched nothing, as with a `budget = 0` that was left in it.

The test fails when a rule, or a fault of a rule, is no longer searched, and when the configuration changed. Each
change is named by its kind and its place in the file:

```text
verifyWrites: the baseline at kait-verify.json no longer matches, in 2 places:
  execution policy: tools[pay].approval was removed; it was {"conditional":false,"counts":"call","editable":false,[...]
  no longer searched: searched["at most one payout is made"]
What to do: if a change is meant, accept it: run this test once with KAIT_VERIFY_BASELINE=write and commit
kait-verify.json. If it is not, undo it.
```

| Kind | What changed |
|---|---|
| capability boundary | a tool was added or removed, or its `writes` or `parameters` |
| execution policy | a tool's `approval`, `allow`, `idempotencyKey`, `keyLifetimeSeconds` or `retryMaxAttempts`, the `restrictions`, or a limit under `limits.declared` |
| execution model | a tool's `origin`, `delegatesTo` or `parallel`, or the `middleware` and its order |
| state ownership | anything under `stores` |
| configuration | anything else: the other `limits`, time limits, descriptions, the `model` |
| no longer searched | a rule that left the search, or a fault that is no longer tried for it |

What is no change: another order of the tools, another version of Kait, another number of histories, and a rule or a
fault that the search has in addition. The report says when the file lacks something that is searched now.

The file is JSON with a version of its own, `"kaitBaseline": 1`: the `configuration`, which is the agent's manifest as
the first run recorded it; `searched`, with `rule`, `faults`, `histories` and `seed` for each rule; and `notSearched`.
An application with several agents has the others under `otherConfigurations`, and a change there is named with its
place, such as `otherConfigurations[0].tools[look_up].description`, and with the agent that is. A file of a newer version than your
`kait-test` reads, or one that is no baseline, is refused with [KAIT-E256](../errors.md#kait-e256) and left as it is.

The file is for `verifyWrites`. [`searchMoves`](search-moves.md), which plays the model, keeps no file.

The file holds names and settings. The code inside a handler, an `allow` rule or a key function is not in it, so a
change there passes; the list "Not searched" says so each time. With `budget = 0` or `KAIT_VERIFY_REPLAY` nothing is
searched, and the file is neither compared nor written; with `KAIT_VERIFY_BASELINE=require` the test fails and says why.

## A recovery that passes

The hard part is the write whose outcome is unknown. The outside system may still be working on it, so its "not found" is
no answer until the call can no longer land
([durable steps](../durable-steps.md#when-the-other-system-has-no-record-of-it)). The exception carries the two facts you
need to decide:

- `startedHere` is true when this very `start` or `resume` sent the call. That one throws `StepOutcomeUnknown` at once,
  while the call may still be on its way. Record a payment you find; "not found" is no answer yet, and on a store with run
  leases `reconcileFailed` throws `StepRunning` until `leaseUntil`.
- `leaseUntil` is the last moment the call could be sent. A resume that finds the write already started throws
  `StepRunning` until then and `StepOutcomeUnknown` after. Add the longest time your outside system works on a request.

Look at the time before you ask the outside system. If you look at it after, a call can land between its "not found" and
your look at the clock, and you record a write that happened as failed.

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/verify/Payouts.kt#recover -->
```kotlin
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.resume

/** Runs when a process starts and on a timer. It throws while a payment is open whose outcome is unknown. */
suspend fun recover() {
    val open = store.listResumableRuns(limit = 100).filterNot { goOn(it.runId) }.map { it.runId }
    check(open.isEmpty()) { "outcome still unknown: $open" }
}

/** Resumes run [id]; false when it has a write that must stay open for now. */
private suspend fun goOn(id: String): Boolean {
    while (true) {
        try {
            agent.resume(id, owner)
            return true
        } catch (e: ExecutionConflictException) {
            if (e.reason == ExecutionConflictReason.StepRunning) return false // another process has the run or the write
            if (e.reason != ExecutionConflictReason.StepOutcomeUnknown) throw e
            val step = e.step ?: throw e
            val settled = !mayStillLand(e) // look at the time before you ask the bank
            val answer = bank.find("pay-$id")
            when {
                answer != null -> store.reconcileCompleted(id, step, answer)
                settled -> store.reconcileFailed(id, step, "not paid")
                else -> return false // "not found" is no answer yet
            }
        }
    }
}

/** Whether the payment can still be made. This bank makes one within a minute of the request, or never. */
private suspend fun mayStillLand(e: ExecutionConflictException): Boolean {
    val sentBefore = e.leaseUntil ?: return true
    return e.startedHere || store.now() < sentBefore.plusSeconds(60)
}
```

The application around it:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/verify/Payouts.kt#application -->
```kotlin
import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.pendingApprovals
import dev.ryvn.kait.start

class Payouts(private val store: ExecutionStore, private val bank: Bank, chatModel: ChatModel) {
    private val owner = TurnOwner(principal = "shop", tenant = "acme")

    private val agent = createAgent {
        model = chatModel
        executionStore = store
        tools {
            writeTool<Payout>(
                "pay",
                "Pays a payout.",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { payout, _ -> "pay-${payout.id}" },
                approval = requireApproval(
                    principal = { _, _ -> "shop" },
                    tenant = { _, _ -> "acme" },
                    domainVersion = { _, _ -> "1" },
                    approvers = { _, decidedBy -> decidedBy == "ann" },
                    expiresIn = 1.hours,
                ),
            ) { _, _, key -> bank.pay(key) } // an exception passes through: the outcome is unknown
        }
    }

    suspend fun request(id: String) {
        if (store.loadRun(id) == null) agent.start("Pay $id.", runId = id, owner = owner)
    }

    suspend fun approve(id: String, by: String): String {
        val asked = agent.pendingApprovals(id, owner)
        if (asked.isNotEmpty()) agent.resume(id, owner, *asked.map { ApprovalDecision.approve(it.approvalId, by) }.toTypedArray())
        return if (store.loadRun(id)?.steps.orEmpty().any { it is StepRecord.Completed }) "paid" else "not paid"
    }
```

## Adopting it in an existing application

The search needs three things handed in: the store, the outside system and the model. An application that builds them
itself changes in these lines, and its production code passes what it built before.

Every agent of the application uses the store it is given:

```diff
-class Payouts(private val bank: Bank, chatModel: ChatModel) {
-    private val store = JdbcExecutionStore(dataSource, JdbcDialect.PostgreSql)
+class Payouts(private val store: ExecutionStore, private val bank: Bank, chatModel: ChatModel) {
     private val agent = createAgent {
         executionStore = store
```

Put the calls that write to the outside system, and the question that settles a write, behind an interface. In the test
they are `system.act(key)` and `system.find(key)`. The key is the one the tool's handler gets:

```diff
+interface Bank {
+    suspend fun pay(key: String): String
+
+    suspend fun find(key: String): String?
+}

-class BankClient(private val http: HttpClient) {
-    suspend fun pay(key: String): String = http.post(...)
+class BankClient(private val http: HttpClient) : Bank {
+    override suspend fun pay(key: String): String = http.post(...)
```

If the real system cannot be asked by key, nothing can settle an unknown payment by itself. Leave `find` out, keep the
write open and let `recover` throw, so that a person looks.

For the model, take a `ChatModel`, so that the test can pass a `FakeModel`:

```diff
-        model = openAi("gpt-6-luna")
+        model = chatModel
```

The search runs with these three. What it can find, and whether the application passes, also depends on these:

- The run id comes from the business id. With a random one, a caller who asks again starts a second run:

    ```diff
    -agent.start("Pay $id.", runId = UUID.randomUUID().toString(), owner = owner)
    +if (store.loadRun(id) == null) agent.start("Pay $id.", runId = id, owner = owner)
    ```

- Something resumes the runs a stopped process left. Without a `recover`, a write that was started stays open, and
  the search reports it.
- The application's own tables survive a stop. Make them new in `createStore`, which runs once for each history, and
  hand them to `app` through a variable of the test. A map made in `app` is lost at every stop.
- The application's own clock is the store's. Pass `clock` of the `app` block to code that reads the time, or leases
  and expiries pass for Kait and not for the application.
- Call the application's service functions, not its routes. A `call` is what one HTTP request does, without the server.
- Real threads or a real database need `runBlocking` (rule 6). `JdbcExecutionStore` takes the clock too:
  `JdbcExecutionStore(source, JdbcDialect.Sqlite, clock = clock).also { it.createSchema() }`, over an empty database for
  each history. Without `clock` its leases and approvals never run out in the search.

## What it tries

The search first runs the scenario without a fault, which must succeed. Then it runs every history with one of these
faults, then those with two, up to `budget` histories in all:

| Fault | What happens |
|---|---|
| `stop-before`, `stop-after` | the process stops just before or right after a change is stored; a new one starts, runs `recover`, and the caller asks again |
| `store-down` | the store takes no change from here until the call ends |
| `lost` | the outside call takes effect, and its answer is lost |
| `unsent` | the outside call fails and never arrives |
| `late` | the outside call fails for the application, and takes effect up to 60 seconds later |
| `hang` | the outside call is never answered, and takes effect later; only in `runTest` |
| `stop-in-flight` | the process stops during the outside call, which takes effect later |
| `find-down` | the question to the outside system fails |
| `lease-over`, `approval-over`, `key-over` | the clock passes the lease of a started write, the expiry of an approval, or `keyLifetime` |
| `again`, `again-later` | a caller repeats an answered call, at once or a day later |
| `asked-again` | the model asks once more for a write whose result it just got, with the same arguments |

After the last call up to eight days pass, in steps. In each step `recover` runs, and callers who got an exception ask
again.

`seed` decides which pairs come first when the budget does not hold them all. The same arguments give the same search.

### When the model asks twice

A real model can ask for a write again although it has the result. With the fault `asked-again` your `FakeModel` does so:
it gets the result of a completed write, makes the same call under a new call id, and then goes on with the script.
Nothing in the test changes for this. The steps of `byRound`, `byPrompt` and `ofSteps`, and a handler, are asked as if
the second call had not been made; `FakeModel.requests` holds it. Another model double does not ask twice, and neither
does a `FakeModel` that the run asks for no reply after the write. A write that failed, or whose outcome is unknown, is
not asked for again, and neither is one whose key the outside system has forgotten by then. The write of the second call
starts at once: a process that loses the turn there, and one that goes on with it after `keyLifetime`, are not searched.

When the second call writes again, the test fails. When the key was the same both times and the test passes no
`keyLifetime`, that is no counterexample: the search cannot tell whether the outside system still drops the repeated
key. It then fails with one line, `verifyWrites cannot search: ...`, which names the tool and asks for `keyLifetime`. If
another history with as many faults breaks a rule, the report is about that one. What to do depends on the write:

| Your write | What to do |
|---|---|
| The same request is the same write, as for a payment | Give the tool an `idempotencyKey` made from the business id, and pass `keyLifetime`, how long the outside system drops a repeated key. |
| The outside system drops no repeated key | Refuse the second call in the `allow` check of the tool, or let a person decide. |
| Making it again changes nothing, as setting the same address does | Say `repeatable("change_address")` in the scenario. |

A second call that `allow` refuses, or that waits for a person, breaks no rule; one that a person approves is a write
like the others. When that person decides after `keyLifetime`, the outside system no longer knows the key.

## What it checks

- One idempotency key takes effect once. If the real system drops a repeated key for a limited time, pass that time, such
  as `keyLifetime = 24.hours`. Without it every repeated call counts. If it keeps a key for ever, pass
  `keyLifetime = Duration.INFINITE`: no history then has a `key-over`.
- The same business write is not made under two keys. When a second such write changes nothing, say
  `repeatable("change_address")` in the scenario. A history with more effects than the one without a fault breaks this
  rule in two cases:
    - A tool or durable step takes effect again with the same arguments, where the history without a fault does not ask
      for that write.
    - A call that is made again after its writes took effect writes again in another run.
- Any other additional write is counted in the report of a pass and breaks no rule. For a limit over several writes, add
  an `invariant`.
- A write stored as failed took no effect, and one stored as completed took effect.
- A started write ends as completed or failed, or is reported as unknown: the last call or `recover` throws. A conflict
  with another reason than `StepOutcomeUnknown` or `StepRunning`, such as a stale version, is no such report.
  The report of this rule names the call that threw, or the stop, the run it left and that run's stored state, and how
  often the scenario's `recover` ran afterwards, and whether it did anything. Check the scenario first: does its
  `recover` do all that the application does when it comes up, and does it reach what a call began also when that call
  threw or was cut by a stop, and so gave the scenario no answer to go by? Only when it does is the application's own
  recovery the fault.
- A call does not give the answer it gives when all is done while the end of its write is not stored. An answer given
  while a run waits for a person is not taken for "done", nor for one about a write of an earlier run that the call left
  alone. What such an answer says of the open write is for an `invariant` to check.
- A call ends although the outside system never answers.
- Your own rules hold: `invariant("at most one payout is made") { ... }`, checked at the end of every history. Put the
  numbers into the check's message, `assertTrue(paid <= 100, "$paid was paid")`. The report prints it, with the write
  that broke the rule. A limit that the application checks for each call needs such a rule, with a model scripted to
  split the amount.

No rule says that the write must happen: an approval can expire, and a call can get lost. A pass counts the histories with
fewer writes than usual and names some. Replay one to see what your caller was told, and add an `invariant` when it is
wrong.

## What it cannot show

- The search tries no more than two faults at once, and no pairs beyond the budget. The report counts what it left out.
- It does not really kill the process. The stopped code still unwinds here, so its `finally` blocks run. Keep one test
  that kills a process.
- It does not run two processes, or two calls, at the same time. One call runs after the other.
- It makes no outside call that takes effect after the lease of its write, so it does not notice a recovery that believes
  "not found" too soon after the lease. Yours has to add the time the outside system takes.
- It puts no faults into other systems. Faults come at the store and at `system`. What else survives a stop, such as the
  application's own database, is made in `createStore`, which is called once for each history, and never fails.
- It does not test the real outside system. `system` does what this page says. Whether the real one looks up a key as
  `find` does is for you to check.
- It does not show what a real model would ask for. The scripted model asks for the same calls each time, and at most
  once more for a write.
