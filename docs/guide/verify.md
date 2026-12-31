# Search for a history that writes twice

`verifyWrites` in `kait-test` takes your application, stops it at each change it stores, as far as the budget goes, loses
and delays its outside calls, moves the clock, has the model ask twice, and looks for a history in which a write is made
twice, left open, or reported wrongly. It answers one question: do the writes your script asks for stay right when something fails, or when
the model asks for one of them again? It does not answer what happens when the model asks for something else, such as
one amount in two parts: for that question use [`searchMoves`](search-moves.md), which plays the model. It is
experimental. Every Kotlin snippet on this page compiles in the repository's build, and shows the imports that the ones above it do not.

A service without an agent of Kait, with a database of its own or calls to other systems, has a smaller search that needs no
store, `verifyEffects`: see [stop a service at each commit](#stop-a-service-at-each-commit).

Rules:

1. Build everything the application keeps in memory inside `app`. It is called again after every stop.
2. Give the agent the `store` of that block, and let its write tools call `system.act(key)` with the idempotency key the
   handler got, in place of the real system. Settle an unknown write with `system.find(key)`.
   A write into the application's own database is counted by its commit, through `system.database(...)`
   ([an example](record-a-write.md#search-it-for-a-history-that-writes-twice)).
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
To run it alone, change no code: KAIT_VERIFY_REPLAY="late@act#1" ./gradlew test --rerun --tests "PayoutsTest.no
payout is made twice"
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

When the history breaks more rules than one, the report lists the others above the steps, and under them the rules that
other histories break, each with its replay and its own shortest history. One that has the cause of a finding above it says so
under "What to do", and needs no repair of its own.

**A rule of yours can break in more ways than one.** A rule that wants exactly one refund finds none in one history and two in
another. The report tells the ways apart by the message of the failed check, and each has a finding of its own with its
shortest history: "This is your rule, broken in another way." It shows three ways of a rule, and a line names the histories of
the others. A rule of Kait has one finding. Histories with two faults are searched until the first that breaks a rule, so a
finding there has one way too.

A store with run leases, such as the two of Kait, refuses step 9 with `StepRunning` until the lease of the write is over
(`VerifyWritesTest`). What the outside system still does after that lease it cannot know, so the recovery has to
([a recovery that passes](#a-recovery-that-passes)).

**Where to read it.** Gradle prints only the class of a failed assertion unless you ask for more, and nothing of what a
passing test prints. So the class says what happened, and the report is also a file in the build folder:

```text
BookingDeskTest > a guest who cancels is told so wherever the desk stops() FAILED
    dev.ryvn.kait.test.RuleBrokenByCounterexampleError at BookingDeskTest.kt:18
```

| Build | The file |
|---|---|
| Gradle | `build/kait/counterexamples/<test class>.<test>.txt` |
| Maven | `target/kait/counterexamples/<test class>.<test>.txt` |

- **The first line** of the file is the broken rule, and the whole report comes after it.
- **The name** has a `-` for each space or other sign, and a long one is cut and ends in a few characters of its hash.
- **The next run** of the test deletes the file before it searches, so it says what the last run of that test found.
- **Where `CI` is set** no file is written, and none where the search finds no build folder. When the file cannot be written,
  the test fails with the whole report all the same, and its last line says why there is no file.
- **`RuleBrokenByCounterexampleError`** is an AssertionError; catch it as that. A search that could not be made, or a promise
  that changed, comes as a plain AssertionError.

To have the report on the console too, ask Gradle for it:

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

One line in the scenario names a folder in your repository, one for each test. Commit the folder:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/verify/PayoutsTest.kt#keep -->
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
    keep(Path.of("src/test/resources/kait/payouts")) // commit this folder
}
```

The history that a report begins with is then written to a file of its own, and the report names it. The other histories of the
report are not kept: once the first is repaired, the next run finds what is left and keeps that. Every run plays the kept
files first and searches after them. While kept histories break a rule, the run ends after them and searches nothing. Its report
begins with the first of them and names each other one under "Also broken", with its rule, its file and the command that runs
it alone. So the test fails until the application is repaired, and fails again when the fault comes back. Once it is repaired,
the pass names each kept file that was played, with what the callers are told now. A search compares answers, and does not
know which one is right: a test of its own has to say that.

```text
The kept history was played first and breaks no rule of this search any more: 43e76b14.txt (stop-after@commit#1):
"cancel" was told "cancelled". That is what the callers are told now; whether it is right, the search does not know.
```

The file of a kept history:

```text
# A history that broke a rule, kept by verifyWrites. Commit this file: the test plays it first in every run, before it
# searches.
# Broken rule: A write stored as failed took no effect
verifyWrites  late@act#1

The history, late@act#1:
  1. The caller calls "request".
  [...]
```

| In the folder | Written | Where `CI` is set |
|---|---|---|
| `histories/<name>.txt`, one for each history that a report began with | when a search finds one | is played, never written; the report prints the line to keep |
| `promises.txt`, [what was searched, and the settings of the agent](#keep-what-was-searched-as-a-file) | by the first search without a counterexample, and when you accept a change | is compared, never written; the test fails when it is missing |

- **Build services** set the environment variable `CI`. Where it is set, to anything but `false` or `0`, no file is written.
- **Two branches** that find different histories add different files, and two that find the same one add the same file: the
  name of a file comes from its content. Such branches merge without a conflict.
- **A file by hand** works too, under any name that ends in `.txt`. The first line that does not begin with `#` counts:
  `verifyWrites`, then the history. The rest of the file is for its reader.
- **A history that cannot begin** any more, because the scenario no longer has its event, fails the test. The message names
  the file, the event and the events there are. Delete the file when that change was meant; the review sees it.
- **Under `src/test/resources`** Gradle sees that a kept file changed, and runs the test again. For another place, name the
  folder in the build: `tasks.test { inputs.dir("kait") }`.
- **One folder for each test.** Two different tests that name one folder in the same test run are refused with
  [KAIT-E258](../errors.md#kait-e258), and so is a folder that belongs to `searchMoves`. When they run in two processes,
  nothing sees both, and the second fails because its promises differ.

Without a folder, leave the history in `replay`. It runs first too, and the search goes on after it:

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

With several histories there, the report names each that breaks a rule, as it does for the kept files. All are played, unless one
shows that [the test cannot search](#when-it-cannot-search) before any had something to report: that ends the run.

A history names its faults by the event they come at: `late@act#1` is the first outside call, `stop-after@StepStart#2` the
second start of a write, `again@approve#1` the first `approve`. It stays valid until the scenario no longer has that
event. Then the test fails and says so. When only the second of two faults is not reached, the rest of the history runs and
the test can pass: read "Never reached" in its report.

**To run one history alone**, change no code. Set the environment variable `KAIT_VERIFY_REPLAY` for one run of the test:

```bash
KAIT_VERIFY_REPLAY="late@act#1" ./gradlew test --rerun --tests "PayoutsTest" # with Gradle
KAIT_VERIFY_REPLAY="late@act#1" ./mvnw test -Dtest="PayoutsTest"              # with Maven
```

The report prints this command with the name of the test, for the build it finds in the folder the test runs in.

Only that history runs then, whatever `replay`, `budget` and the kept files say, and its steps are printed even when it
passes. Several go with commas between them, as in `replay`. The report begins with "KAIT_VERIFY_REPLAY is set, so nothing was
searched". Name the test with `--tests`, since other scenarios may not have the event. Gradle does not see that the
variable changed: without `--rerun` it takes the result of the run before for this one, so pass `--rerun` also on the first run
without the variable.

`budget = 0` in the test does the same for the kept histories and those of `replay`. The test then searches nothing until
somebody takes it out, and still passes, so do not leave it there. With `keep` it fails where `CI` is set.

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
`invariant` out, or removes an approval from a tool, and the test still passes. `promises.txt` in the folder of
[`keep`](#keep-a-found-history-as-a-test) has a line for each of these, and the test fails when one changes:

```text
kait-promises 2
[...]
agent payouts  limit maxSteps  8/turn
[...]
agent payouts  tool pay  allow  yes
agent payouts  tool pay  approval  always
agent payouts  tool pay  idempotency-key  yes
[...]
fault  late  searched
[...]
rule  "The same business write is not made under two keys"  searched
```

The first search without a counterexample writes the file. From then on nothing in it changes by itself. Say somebody adds
`onlyWhen` to the approval of `pay`, so that a small payout needs no person. No payout is made twice, and the test fails:

```text
verifyWrites: a promise of this application got looser: a person has to approve "pay" only in some calls now.
  looser: a person has to approve "pay" only in some calls now
    line 27 of src/test/resources/kait/payouts/promises.txt:
    agent payouts  tool pay  approval  always -> conditional
What to do: undo the change of the code, unless somebody decided it. Then accept it with the reason, which the file
keeps for the review:
  KAIT_VERIFY_ACCEPT="<who decided this, and why>" ./gradlew test --rerun --tests "PayoutsTest.no payout is made twice"
That writes src/test/resources/kait/payouts/promises.txt; commit it with the change of the code.
```

When the change also breaks a rule, the counterexample comes first, and its report names the changed promise below it.

**Accept a change** by running this one test with `KAIT_VERIFY_ACCEPT`, and commit the file with the change of the code. For
a promise that gets looser the value is the reason. `yes` or a blank is refused, and the reason stays in the file, so the
review reads it:

```text
accepted 2026-12-28 looser  agent payouts  tool pay  approval  always -> conditional
  because "Finance decided it: a payout under 20 euros needs no person."
```

| The change | Is | To accept it |
|---|---|---|
| An approval, an `allow` rule, an idempotency key, a limit or a restriction that is gone or weaker | looser | a reason |
| More retries, a new tool that writes, a tool that no longer says that it writes | looser | a reason |
| A rule or a fault that is gone; a write that is now `repeatable`; a call that now has a `sameAnswer` | looser | a reason |
| The file of a kept history that is not there | looser | restore the file, such as from git, and there is nothing to accept; a reason when somebody decided that it goes |
| The reverse of one of these, for a setting of an agent | tighter | `yes` |
| Any other setting: a description, a schema, the model, the order of the middleware | other | `yes` |
| A rule, a fault or a kept history that is new | no failure; the report names it | `yes` adds the line |

What is no change: another order of the tools, another version of Kait, another number of histories, another name of the
folder. A setting that a newer Kait adds to the manifest is one, and is accepted with `yes` where it is not looser.

- **A line that no run has**, such as a setting with a typing error, fails the test and is named with its number.
- **Your own comments**, lines that begin with `#`, stay above the line they stand above when the file is written again.
- **A merge** takes the lines of both sides. Two lines that say different things about one fact are refused with their
  numbers, and so is a file with the marks of an unfinished merge ([KAIT-E258](../errors.md#kait-e258)).
- **Set the variable for one test**, with `--tests`. Every other test with `keep` that runs then accepts its changes too.
- **The file holds names and settings.** The code inside a handler, an `allow` rule or a key function is not in it, nor are
  `budget`, `seed` and `keyLifetime`. A person who edits a line by hand accepts it without a reason; the review sees the
  line, and the test does not.
- **Nothing searched, nothing compared**: with `budget = 0` or `KAIT_VERIFY_REPLAY` the report says so, and where `CI` is set
  the test fails.

### Check the agent of production

The search runs the agent that the test builds. `checkPromises` compares an agent with the same file and searches nothing,
so it can take the one that your application builds for production:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/verify/PayoutsTest.kt#check-promises -->
```kotlin
import dev.ryvn.kait.openai.openAi
import dev.ryvn.kait.test.checkPromises

@Test
fun `the payouts of production keep the promises that were searched`() {
    val production = Payouts(InMemoryExecutionStore(), bank(CountingSystem()), openAi("gpt-6-luna"))
    checkPromises(Path.of("src/test/resources/kait/payouts"), production.agent)
}
```

It does not compare the stores and the model, which a test replaces. Pass every agent that the search ran, in the order in
which their runs start. For an application without a search it writes and keeps the settings alone.

### The baseline file of 0.3

`baseline(file)` is deprecated; use `keep(dir)`. It still works, and a file that 0.3 wrote is still read. To change over,
add `keep(dir)` beside it, run the test once, commit the folder, and take `baseline` and its file out.

**Write it.** `baseline(Path.of("kait-verify.json"))` in the scenario names the file. Run the test once with the environment
variable `KAIT_VERIFY_BASELINE=write`, and commit the file. It is written at no other time. A relative path is taken from
the directory the test runs in, with Gradle the project's.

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

The baseline is for `verifyWrites` alone; [`searchMoves`](search-moves.md) has `keep` too.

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

    val agent = createAgent {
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

## Stop a service at each commit

`verifyEffects` is the same search for a service with a database of its own, or one that calls other systems, on any
framework. It needs no store and reads no record: it goes by what takes effect and what callers are told. The test hands
the service `stopping(...)` around its `DataSource`; the service's own code does not change and has no line of Kait:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/verify/BookingDesk.kt#desk -->
```kotlin
import javax.sql.DataSource

class BookingDesk(private val database: DataSource) {
    fun cancel(id: String): String = database.connection.use { connection ->
        connection.autoCommit = false
        val status = connection.statusOf(id) ?: throw NoSuchElementException("there is no booking $id")
        if (status != "cancelled") connection.cancel(id)
        connection.commit()
        "cancelled"
    }

    fun status(id: String): String = database.connection.use { it.statusOf(id) } ?: "unknown"
}
```

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/verify/BookingDeskTest.kt#test -->
```kotlin
import dev.ryvn.kait.test.verifyEffects
import org.sqlite.SQLiteDataSource
import java.io.File

class BookingDeskTest {
    @Test
    fun `a guest who cancels is told so wherever the desk stops`() = runTest {
        verifyEffects(app = { BookingDesk(stopping(kept { newDatabase() })) }) {
            call("cancel") { it.cancel("b1") }
            call("look") { it.status("b1") }
        }
    }

    private fun newDatabase(): DataSource {
        val file = File.createTempFile("desk", ".db").apply { deleteOnExit() }
        val database = SQLiteDataSource().apply { url = "jdbc:sqlite:$file" }
        database.connection.use { connection ->
            connection.createStatement().use {
                it.executeUpdate("CREATE TABLE bookings (id TEXT PRIMARY KEY, status TEXT NOT NULL)")
                it.executeUpdate("INSERT INTO bookings VALUES ('b1', 'booked')")
            }
        }
        return database
    }
}
```

The search stops the process just before each commit, right after it, and after each `call` that was answered. Then it
builds the service again on the same database, and a caller who got no answer asks again. After a stop the database holds
what was committed and nothing else: what was open is rolled back, and the stopped code gets an `SQLException` from every
connection it still has, as after a lost connection. So a pool and a transaction manager clean up as they do then, and the
next process finds no transaction of the last one on its thread. A framework that catches this exception, wraps it, or
makes a text for a model of it changes nothing: the search knows that it stopped the process, and nobody is told what the
stopped process says.

It also breaks the connection at each commit while the process goes on, once after the database has carried the commit out
and once before the commit arrives. See [a commit that fails](#a-commit-that-fails).

**When a framework opens the connections**, the test has no `DataSource` to wrap. It names `StoppingDriver` as the JDBC driver
in the configuration of the test instead: [a service on Quarkus or Spring Boot](quarkus-spring-boot.md).

**When your own code calls `DriverManager`**, the test registers `StoppingDriver` there:
[a service that calls DriverManager](#a-service-that-calls-drivermanager).

**What it finds.** The first answer of a call has to be the one it gives without a fault. Four faults it shows:

| The service | The history | The caller is told |
|---|---|---|
| deletes the booking and then answers | `stop-after@commit#1` | "there is no booking b1", although it was cancelled |
| commits the status "cancelling" before the work, and takes it back in a `catch` | `stop-after@commit#1` | "is already being cancelled", for ever |
| keeps in memory which bookings are cancelled | `stop-after-answer@cancel#1` | first "cancelled", then "booked" |
| says in a `catch` that it did not work | `lost@commit#1` | "b1 is not cancelled", although it is |

The report for the first of them:

```text
verifyEffects found a counterexample. Broken rule: A stop changes nothing that a caller is told. This is a rule of
Kait. Replay it with replay = listOf("stop-after@commit#1")
Found: The process stopped right after commit#1 (DELETE FROM bookings). After that "cancel" was refused to the end,
8 days later, with NoSuchElementException: there is no booking b1. Without a stop it is told "cancelled".
Told at last: "cancel" was refused with NoSuchElementException: there is no booking b1.
What the 7 repeats of "cancel" changed: no row, as far as the statements show: commit#2 (DELETE FROM bookings:
0 rows), [...]
What to do: What the call did was committed before its answer got out, and the repeat does not know that it was
done. Store what was done where the repeat finds it, such as a status in place of a deleted row, [...]
[...]
The history, stop-after@commit#1:
  1. The caller calls "cancel".
  2. The database carries out commit#1 (DELETE FROM bookings).
  3. The process stops right after commit#1 [stop-after@commit#1].
  4. A new process starts.
  5. The caller calls "cancel" again.
  6. The database carries out commit#2 (DELETE FROM bookings: 0 rows).
  7. "cancel" throws NoSuchElementException: there is no booking b1.
  [...]
  14. 10m, then 1h, then 1d, then 7d pass, and each time the same happens.
```

**What the repeat changed** names each commit of the call as it was made again, with its rows, as far as the statements show.
Changes that the call had committed before the stop too are named after them: what is there twice may have been done twice.

**What to do** depends on what was committed when the process stopped, and the report says which of these it was:

| Committed | The repeat | What to do |
|---|---|---|
| all that the call does | does not know that it was done | Look for the row that the call wrote before writing again, and answer from it: by the id of the request when the call takes one, else by the values of the row, which a unique constraint can hold. When the call deletes, store what was done, such as a status, in the same transaction. |
| the first of two commits in one call | does the first part again | Make all changes of the call in one transaction, with one commit. The repeat then finds all of the work or none of it. |
| only a part, such as a mark that the work has begun | is turned away, and the work is never done | The same: one transaction. When something outside the database comes between the two, let the start of the application or a time limit take the mark back. |
| nothing | went another way all the same | Look for what outlived the stop: a static field, a file, another system. |

Under a rule of your own the report says the first or the second of these when the repeat made a change again that the call had
committed before.

**What counts as a commit:** `commit()`; a statement or a batch in auto-commit mode, unless it only reads; `setAutoCommit(true)`
after a statement; and `COMMIT` as a statement. The commits are counted, and beside its number each has what it did, by the
verb and the table: `commit#3 (INSERT INTO bookings, UPDATE rooms)`. No value of a statement is printed. A transaction that
wrote nothing is `(only reads)`, and a change that met no row says `: 0 rows`. For a service with two databases give each a
name, `stopping(kept { newDatabase() }, rows = null, name = "payments")`, and it is `commit#3 in payments (...)`. Without names
the report takes both for one, and may tell you to put two commits into one transaction that no transaction can hold.

What a framework defines on each connection that it opens, such as with `CREATE EXTENSION IF NOT EXISTS vector`, is no commit of a
call. Once a connection of the history, or one that `kept { }` used, has begun with it, it gets no number and no fault. The list
"Not searched" names what was left out. A commit that may have changed a row always counts.

**Your own rules** over the rows go into `invariant`. It runs at the end of every history on the service that runs then, so
what it keeps only in memory counts too. To count a row for each write in `system.effects`, name the query that returns
its key: `stopping(kept { newDatabase() }, rows = "SELECT id FROM refunds")`. Then a row that is there twice breaks a rule of Kait.

A write that is made twice and answers the same both times breaks no rule of Kait: the caller is told the same. A second row
of an insert is such a write. It needs a rule of yours over the rows, or `rows`. Say "at most one" in it: when the commit of an
insert never arrives there is no row, and the caller is told that it failed, so a rule that wants exactly one breaks there in a
service that is right. In Java the rule gets the process and the service, and may throw:

<!-- snippet: examples/doc-snippets/src/test/java/dev/ryvn/kait/docs/guide/verify/BookingDeskJavaTest.java#rows -->
```java
@Test
void aBookingNeverHasTwoRowsWhereverTheDeskStops() {
    VerifyEffects.of(process -> new BookingDesk(process.stopping(database = process.kept(() -> newDatabase()))))
        .call("cancel", desk -> desk.cancel("b1"))
        .invariant("a booking has at most one row", (process, desk) -> {
            try (var connection = database.getConnection(); var statement = connection.createStatement();
                    var rows = statement.executeQuery("SELECT COUNT(*) FROM bookings WHERE id = 'b1'")) {
                rows.next();
                assertTrue(rows.getInt(1) <= 1, "there are " + rows.getInt(1) + " rows of b1");
            }
        })
        .run();
}
```

`database` is a field of the test. The rule reads over a connection of its own, which no stop touches. Put what it found into the
message: the report tells [the ways in which a rule breaks](#a-counterexample) apart by it.

**How it starts again.** Without more, the block `app` is called again. When a start after a stop is another thing than the
first one, such as closing the context of a framework and opening a new one, say it in the scenario with `restart { ... }`.
It returns the new service, and calls `stopping(kept { ... })` again as `app` does. What neither block builds has outlived
the stop. The first line of a pass says so, and what was not played:

```text
verifyEffects, effects only: no record of the service was read. Stopped before and after each commit (1), and after each
answer (2), then started again; callers without an answer asked again. Lost the answer of each commit (1), and each
commit (1) before it arrived. Not played: a commit that the database refuses; a write outside the database, which
actBlocking(...) would wrap; a caller who has an answer and asks again; two callers at once. Not rebuilt by app { }:
static fields, files, threads and other systems.
Without a fault the commits were: commit#1 (UPDATE bookings).
```

The second line names what each commit did, for the first eight, and says how many more there were. Read it. When a commit
that should change a row `(only reads)` or says `: 0 rows`, no stop came between a change and its answer, and the pass says
little. Most often the row was already changed when the history began.

An answer that is another one in each run, such as one with a time in it, is not compared. That line names the call, and a line
of its own shows the two answers: see that it is an id or a time, and not a desk that found its work done.

**Each history has to begin with the same rows.** The scenario runs twice without a fault, and the search compares what each
commit of the two did: the verb and the table of each change, and how many rows it touched. When a commit differs it cannot
search, and it shows both:

```text
verifyEffects cannot search: commit#1 did not do the same in two runs without a fault, so a run with a stop has
nothing to be compared with.
The first commit that differs:
  first run:   commit#1 (DELETE FROM bookings: 1 row)
  second run:  commit#1 (DELETE FROM bookings: 0 rows)
[...]
```

Most often one database then serves every history, and the second run met the rows as the first one left them. Make the
database new for each history, as `kept { newDatabase() }` does above. Where a framework has one database for all of them, put
every row back to its start inside `kept { }`: delete it and insert it again. A seed with `ON CONFLICT DO NOTHING` passes over
the row that an earlier history changed.

A service in which the time decides how many rows a change touches, such as an update of what is older than now, needs a clock
that the test sets.

A pass begins with `verifyEffects: this pass may say little` when no call changed a row, and none reached a wrapped call or
ran an agent of Kait. An earlier run of the test may have left the row changed.

When the driver gives no number of rows, as for `DELETE ... RETURNING` or a stored procedure, only the verb and the name are
compared, and a line of the pass names that change.

**Another answer that is as true.** A desk may tell a guest who asks again "Booking b1 was already cancelled." The search
cannot know that this is true, so it reports it, and under the history stands the line that accepts it. Put that line into
the scenario only when both answers are true. The report leaves it out when it knows better: when the work was not done, when
the call only deletes, which leaves nothing to know it by, or when the answer passes on what the database said as it refused
the repeat:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/verify/BookingDeskTest.kt#same-answer -->
```kotlin
verifyEffects(app = { FrankDesk(stopping(kept { newDatabase() })) }) {
    call("cancel") { it.cancel("b1") }
    sameAnswer("cancel") { _, repeat -> repeat == "Booking b1 was already cancelled." }
}
```

It gets the answer without a fault and the one after it, when they are not equal. Name the answer you accept: `{ _, _ -> true }`
also accepts "there is no booking b1". A call that is refused to the end, and a write made twice, stay findings. A pass says
which calls got another answer that you accepted.

`verifyWrites` takes `stopping(...)` in its app block too, for an application with an agent on a store of Kait and a
database of its own.

### A commit that fails

When a link drops or a database fails over during a commit, the driver throws, and the service cannot tell from that
whether the commit was carried out. The search plays both, and the process goes on:

| The history | The database | The service |
|---|---|---|
| `lost@commit#1` | has carried the commit out | gets an `SQLException` with the state `08006` from the commit |
| `unsent@commit#1` | never got it, and rolls it back | gets the same exception |

The connection is of no use after it, also for a rollback, and a new one works. This is how the driver of PostgreSQL
behaves. A commit that changed no row has nothing to lose, so it only fails to arrive.

The usual mistake is a `catch` that takes the exception for a "no". It tells the guest that nothing happened, or pays back
what was paid, and the guest asks for it a second time:

```text
Found: The answer to commit#1 (UPDATE bookings) was lost. After that "cancel" was told "That did not work. b1 is not
cancelled.". Without a fault it is told "cancelled".
What to do: A commit that fails may have been carried out all the same, and the driver does not say which. Read your
own row, or the mark that the work was done, again on a new connection before anyone is told that it failed, and before
anything is taken back or made again.
```

Read the row again, then answer from it:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/verify/LookingDesk.kt#desk -->
```kotlin
class LookingDesk(private val database: DataSource) {
    private val desk = BookingDesk(database)

    fun cancel(id: String): String = try {
        desk.cancel(id)
    } catch (failure: SQLException) {
        // The commit may have gone through all the same: the row knows.
        if (desk.status(id) == "cancelled") "cancelled" else throw failure
    }
}
```

`transactionStep` of `kait-store-jdbc` does this for you: it reads its record again before it says that a step failed.

Without the `catch` the exception reaches the caller, who asks again and gets the usual answer. A framework that hands the
message of an exception to a model, as LangChain4j does by default, makes an answer of it. Look at the row inside the tool there.

- **What a caller may be told.** After a lost answer: the usual answer, or an exception when the next try gets the usual
  answer. After a commit that did not arrive the call may say that it failed, because it did, and the answers that follow
  are not compared. A service that hides this failure is found by a later call that reads the change. Without such a call
  the pass says how many histories hid one. When the connection breaks twice in one call, nobody could look, and the answer
  is not compared either.
- **An honest "I do not know"** is reported too, as the search cannot read it. When it says no more than that, accept it
  with `sameAnswer`.
- **There is no switch for these two.** A driver of a database in the same process may never lose an answer, and the one you
  use in production can.

### A write that leaves the database

A payment or a mail is no commit. Wrap that one call in `system.actBlocking(key) { ... }`, or in `system.act(key) { ... }`
when it suspends. It returns what the call returns. A service that takes its client as an interface does not change
either, as the wrapped line stands in the test. One that makes its client itself has to take it as a parameter first:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/verify/RefundDesk.kt#desk -->
```kotlin
/** What the desk needs of its payment provider; in production this is a client of it. */
fun interface Payments {
    fun refund(order: String, cents: Int, key: String): String
}

class RefundDesk(private val database: DataSource, private val payments: Payments) {
    fun refund(order: String, cents: Int): String = database.connection.use { connection ->
        connection.receiptOf(order) ?: payments.refund(order, cents, key = "refund-$order").also { connection.note(order, it) }
    }
}
```

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/verify/RefundDeskTest.kt#test -->
```kotlin
import dev.ryvn.kait.test.HostProcess

class RefundDeskTest {
    @Test
    fun `no order is refunded twice`() = runTest {
        verifyEffects(app = { refundDesk() }, keyLifetime = 24.hours) { // how long the provider drops a repeated key
            call("refund") { it.refund("o1", cents = 5000) }
        }
    }

    private fun HostProcess.refundDesk(): RefundDesk {
        val payments = Payments { order, cents, key -> system.actBlocking(key) { "receipt for $cents cents of $order" } }
        return RefundDesk(stopping(kept { newDatabase() }), payments)
    }

    private fun newDatabase(): DataSource {
        val file = File.createTempFile("refunds", ".db").apply { deleteOnExit() }
        val database = SQLiteDataSource().apply { url = "jdbc:sqlite:$file" }
        database.connection.use { connection ->
            connection.createStatement().use { it.executeUpdate("CREATE TABLE refunds (order_id TEXT PRIMARY KEY, receipt TEXT NOT NULL)") }
        }
        return database
    }
}
```

The block in this test stands in for the provider, so a real client that the service gets is not wrapped, and the search
sees nothing of what it sends. Wrap the client you hand the service, behind the interface it takes; it is then called in every
history, so point it at a test system:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/verify/RefundDeskTest.kt#real-client -->
```kotlin
val client = PaymentClient("https://sandbox.payments.example")
val payments = Payments { order, cents, key -> system.actBlocking(key) { client.refund(order, cents, key) } }
```

The search now stops the process before and after the wrapped call too, and lets the call take effect while its caller
gets an `IOException` in place of the answer. Without `keyLifetime` every call counts, and it finds the stop between the
refund and the row that notes it:

```text
The history, stop-after@act#1:
  1. The caller calls "refund".
  2. The outside system gets a call with key "refund-o1".
  3. The write with key "refund-o1" takes effect.
  4. The process stops right after that call, before it does anything with the answer [stop-after@act#1].
  5. A new process starts.
  6. The caller calls "refund" again.
  7. The outside system gets a call with key "refund-o1".
  8. The write with key "refund-o1" takes effect, for the second time.
```

- **The key** is the idempotency key that the call sends. When it sends none, pass what the call does, such as
  `"refund o1 50"`, and leave `keyLifetime` out: nothing drops the second call then.
- **After a lost answer** the caller may be told anything that is true: that it could not be done, or that nobody knows. No
  rule compares the answer. A call that only throws to the end, although its write took effect, is a finding.
- **A block that throws** made no effect, as when the provider refuses.

### A service that calls DriverManager

Some services have only a URL and open each connection with `DriverManager.getConnection(url)`. There is no `DataSource` to wrap
and no configuration that names a driver. Search such a service while `StoppingDriver.replaceDrivers()` is open. The service and
its URL stay as they are. `UrlDesk` is such a service, and here `newDatabase()` returns the URL of a new database:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/verify/UrlDeskTest.kt#test -->
```kotlin
import dev.ryvn.kait.test.StoppingDriver
import dev.ryvn.kait.test.verifyEffects

@Test
fun `a guest who cancels is told so wherever the desk stops`() = runTest {
    StoppingDriver.replaceDrivers().use {
        verifyEffects(app = { UrlDesk(kept { newDatabase() }) }) {
            call("cancel") { it.cancel("b1") }
        }
    }
}
```

In Java it goes into a `try`:

<!-- snippet: examples/doc-snippets/src/test/java/dev/ryvn/kait/docs/guide/verify/UrlDeskJavaTest.java#java -->
```java
import dev.ryvn.kait.test.StoppingDriver;
import dev.ryvn.kait.test.VerifyEffects;

@Test
void aGuestWhoCancelsIsToldSoWhereverTheDeskStops() throws Exception {
    try (var drivers = StoppingDriver.replaceDrivers()) {
        VerifyEffects.of(process -> new UrlDesk(process.kept(() -> newDatabase())))
            .call("cancel", desk -> desk.cancel("b1"))
            .run();
    }
}
```

`replaceDrivers()` takes every driver out of `DriverManager` and registers one `StoppingDriver`, which asks the former ones for
the connections. Closing it, as `use` and `try` do also when the test fails, puts the former drivers back in their order. For
several such tests in a class, keep what it returns in a field and close it after each test. Do not call `stopping(...)` as
well: each connection that `DriverManager` opens during the search belongs to the process that runs then. The process stops at the
commits through it, and the connection breaks at them. What `kept { }` commits is no point to stop at.

- **No other driver of the database may be registered** while it is open, such as by a line `DriverManager.registerDriver(...)` in
  the service. `DriverManager` asks its drivers in turn. One that comes first opens connections that the search does not see. One
  that comes after gives a connection to a service that has stopped, as `DriverManager` goes on to the next driver when one throws.
  The search fails and names one that comes after. With one in front it finds no commit to stop at.
- **Close it only when the search has ended**, as both blocks above do. From then on the former drivers open the connections, and a
  search that still runs does not see them.
- **No other test may open connections meanwhile.** All tests of a JVM share one `DriverManager`. For the same reason a second
  `replaceDrivers()` is refused until the first is closed.
- **A connection from before the search**, such as one in a static field, is not watched. Let the service open it inside `app { }`.

### From Java

`VerifyEffects` is the same search with lambdas of Java. It blocks the thread of the test, and each lambda may throw a checked
exception:

<!-- snippet: examples/doc-snippets/src/test/java/dev/ryvn/kait/docs/guide/verify/BookingDeskJavaTest.java#java -->
```java
import dev.ryvn.kait.test.VerifyEffects;
import org.junit.jupiter.api.Test;

@Test
void aGuestWhoCancelsIsToldSoWhereverTheDeskStops() {
    VerifyEffects.of(process -> new BookingDesk(process.stopping(process.kept(() -> newDatabase()))))
        .call("cancel", desk -> desk.cancel("b1"))
        .call("look", desk -> desk.status("b1"))
        .run();
}
```

`restart`, `invariant`, `recover`, `sameAnswer`, `keep`, `keyLifetime`, `replay` and `budget` are methods of it as well.
A call returns what the caller is told, and the search compares it as text. A method that returns nothing has no answer of
its own, so the lambda says one:

<!-- snippet: examples/doc-snippets/src/test/java/dev/ryvn/kait/docs/guide/verify/BookingDeskJavaTest.java#void -->
```java
import java.sql.SQLException;
import javax.sql.DataSource;

record SilentDesk(DataSource database) {
    void cancel(String id) throws SQLException {
        try (var connection = database.getConnection();
                var update = connection.prepareStatement("UPDATE bookings SET status = 'cancelled' WHERE id = ?")) {
            update.setString(1, id);
            update.executeUpdate();
        }
    }
}

@Test
void aCallOfAVoidMethodReturnsWhatTheCallerIsTold() {
    VerifyEffects.of(process -> new SilentDesk(process.stopping(process.kept(() -> newDatabase()))))
        .call("cancel", desk -> {
            desk.cancel("b1");
            return "cancelled";
        })
        .run();
}
```

A lambda with a block has to return something. `return null;` stands for a call without an answer.
`process.getSystem().actBlocking("refund o1 50", () -> payments.refund("o1", 50))` wraps a call that leaves the
database. The report is the same, and what it asks you to add is Java, such as `.replay("stop-after@commit#1")`.

### When it cannot search

The test fails with `verifyEffects cannot search: ...` when a pass would say nothing. The usual reasons:

| The message says | What to do |
|---|---|
| there is nothing to stop at | Hand the service its database through `stopping(...)`, or wrap the call that leaves it in `actBlocking(...)`. When the service opens its own connections, replace the drivers: [a service that calls DriverManager](#a-service-that-calls-drivermanager). |
| the database that `stopping(...)` gave saw no commit | The service uses another `DataSource`. Give it what `stopping(...)` returns, in a framework in place of the `DataSource` bean, or below its pool as the JDBC driver where JTA commits below that bean. |
| the service does not start again after a stop | Build the service inside `app { }`, or say in `restart { }` how it starts again. A proxy of a container may be the same each time, when the object behind it is new. |
| a call throws without any fault | The report has the exception with its message, the first line of your code in its stack, its cause, and the steps before it. |
| a commit did not do the same in two runs without a fault | The report has the two commits side by side. Put every row back to its start inside `kept { }`, or give each history its own database. |
| the scenario does not go the same way each time | The report has the first answer and the first step that differ, side by side. Look for a random choice, or for something that an earlier history left behind: an open transaction, a static field, work that goes on after an answer. |
| the service could not get a connection to its database, so its pool ran out | The pool of a framework that keeps running lived through the stops. Let `kept { }` take its connection from the `DataSource` of the service: [on Quarkus](quarkus-spring-boot.md#your-service-on-quarkus). If it does, raise the limit of the pool in the configuration of the test, or start the framework in `app { }`. If none of this helps, look in the history that the report shows for a connection that the service does not give back after a failure. |
| after a stop the application still uses the database of the process that stopped | Call `stopping(...)` in each of `app { }` and `restart { }`, and build on its result all that uses the database. |

An `OutOfMemoryError`, a `LinkageError` and any other error after which the JVM may not go on end the test as they are. Every
other error that a call throws, such as that of `TODO()`, counts as an exception does.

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
| `stop-before`, `stop-after` at `commit` | the same at each commit through [`stopping`](#stop-a-service-at-each-commit) |
| `lost`, `unsent` at `commit` | the connection breaks at that commit, which is stored or never arrives, and [the process goes on](#a-commit-that-fails) |
| `stop-before`, `stop-after` at `act` | the same at each call in [`act(key) { }` or `actBlocking(key) { }`](#a-write-that-leaves-the-database) |
| `stop-after-answer` | the process stops after a call was answered, and starts again before the next; only with `stopping` or in `verifyEffects` |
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

`verifyEffects` plays `stop-before`, `stop-after`, `stop-after-answer`, `lost`, and `unsent` at a commit, and none of the
others. A call in `act(key) { }` or `actBlocking(key) { }` gets the stops and `lost` in `verifyWrites` too;
`act(key, answer)` gets them all.

After the last call up to eight days pass, in steps. In each step `recover` runs, and callers who got an exception ask
again.

`seed` decides which pairs come first when the budget does not hold them all. The same arguments give the same search.

### When the model asks twice

A real model can ask for a write again although it has the result. With the fault `asked-again` your `FakeModel` does so:
it gets the result of a completed write, makes the same call under a new call id, and then goes on with the script.
Nothing in the test changes for this. The steps of `byRound`, `byPrompt` and `ofSteps`, and a handler, are asked as if
the second call had not been made; `FakeModel.requests` holds it. Another model double does not ask twice, and neither
does a `FakeModel` that the run asks for no reply after the write. A write that failed, or whose outcome is unknown, is
not asked for again, and neither is one whose key the outside system has forgotten by then. So the search does not play a user
who reads "not known" and insists on the write in a later turn
([what happens then](../production.md#when-a-write-can-run-twice)). The write of the second call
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
- With [`stopping`](#stop-a-service-at-each-commit), a stop changes nothing that a caller is told: the first answer of each
  call is the one it gives without a stop. A call that is still refused after the eight days breaks this too. The rule
  holds in histories where stops at commits and after answers are all that went wrong.
- With `stopping`, [a commit that reports a failure](#a-commit-that-fails) misleads no caller. This is the same rule for
  histories in which the connection broke at a commit.
- In `verifyEffects`, a call that is refused to the end after a wrapped call lost its answer took no effect. Of the rules
  above it checks the first two and the two about a stop and a failed commit; the others read the record of a write.
- Your own rules hold: `invariant("at most one payout is made") { ... }`, checked at the end of every history. Put the
  numbers into the check's message, `assertTrue(paid <= 100, "$paid was paid")`. The report prints it, with the write
  that broke the rule. A limit that the application checks for each call needs such a rule, with a model scripted to
  split the amount.

No rule says that the write must happen: an approval can expire, and a call can get lost. A pass counts the histories with
fewer writes than usual and names some. Replay one to see what your caller was told, and add an `invariant` when it is
wrong.

## What it cannot show

- The search tries no more than two faults at once, and no pairs beyond the budget. The report counts what it left out.
- It does not really kill the process. The stopped code still unwinds here, so its `finally` and `catch` blocks run. They
  no longer reach the database or a wrapped call. Keep one test that kills a process.
- When the process stops on another thread than the one of the call, such as that of a server, nobody may answer the client
  in the call. After a second the search interrupts it. A client that no interrupt reaches, such as one that reads from a
  plain socket, waits until its own time limit, and the report says how long. Give it a short one.
- It does not run two processes, or two calls, at the same time. One call runs after the other.
- It makes no outside call that takes effect after the lease of its write, so it does not notice a recovery that believes
  "not found" too soon after the lease. Yours has to add the time the outside system takes.
- It puts no faults into other systems. Faults come at the store, at `system`, and at the commits of a database that the
  application got from `system.database(...)` or `stopping(...)`. What else survives a stop is made in `createStore`, which
  is called once for each history, and never fails.
- Through `stopping(...)` a connection breaks only at a commit, and a new one works at once: no statement before it fails, no
  database stays away, and none refuses a commit because of a conflict or a constraint. `system.database(...)` plays its
  faults only at commits that add a counted row.
- A batch in auto-commit mode counts as one commit, and a driver can commit parts of it. A `SELECT` that calls a function
  which writes is taken for a read. A commit on the driver's own connection, got with `unwrap`, is not seen, and neither is
  a second database that was not wrapped.
- `verifyEffects` sees a write that leaves the database only where it is wrapped. What stopped code still does to an object
  of `kept { }` that is no database, such as a list in memory, is not held back.
- It does not test the real outside system. `system` does what this page says. Whether the real one looks up a key as
  `find` does is for you to check.
- It does not show what a real model would ask for. The scripted model asks for the same calls each time, and at most
  once more for a write.
