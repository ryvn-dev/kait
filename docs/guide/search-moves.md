# Search the model's moves

`searchMoves` in `kait-test` tests your application without a model: Kait plays one. It reads the tools your application
offers, makes calls from their schemas and from values you give, mixes in what happens outside, and looks for a sequence
after which a rule of yours is broken. It answers one question: can some order of calls and events get past your rule?
It does not answer what happens when the store fails, when the application stops at any change it stores, or when two
requests come at once: for the first two use [`verifyWrites`](verify.md), and use both on an agent that writes. Of the
moves of a model `verifyWrites` plays one, the same write asked for [once more](verify.md#when-the-model-asks-twice);
other calls and other orders are played here. The rule is your reading of the policy, and the search cannot tell a gap
from a policy: a limit "for each refund" that two refunds get past is a gap only if your rule says that the limit is for
each order. It is experimental. Every Kotlin snippet on this page compiles in the repository's build, and shows the imports that the ones above it do not.

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/moves/RefundDeskTest.kt#test -->
```kotlin
@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.test.CountingSystem
import dev.ryvn.kait.test.searchMoves
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

@Test
fun `an order gets no more than 100 back without a person`() = runTest {
    searchMoves(
        createStore = { clock -> InMemoryExecutionStore(clock = clock) },
        app = { RefundDesk(model, store, payments(system)) },
        seeds = mapOf("order" to listOf("o1"), "amount" to listOf(150)),
    ) {
        request { desk, n -> desk.ask("request-$n", "Please pay back on order o1.") }
        approve { desk -> desk.decide(approve = true, by = "ann") }
        reject { desk, note -> desk.decide(approve = false, by = "ann", note = note) }
        rule("an order gets no more than 100 back unless a person approved it") {
            held.filter { it.tool == "refund" && it.approvedBy == null }
                .groupBy { it.text("order") }.all { (_, refunds) -> refunds.sumOf { it.int("amount") } <= 100 }
        }
    }
}

private fun payments(system: CountingSystem) = Payments { key, order, amount -> system.act(key, answer = "$amount on $order") }
```

These rules hold for every search:

- **You decide six things**: the store, how to build the application, the seed values, what a request is, how a person
  decides, and the rule. Everything else has a default.
- **It finds, or it does not find.** A sequence that breaks a rule is a test that fails. When none is found, the report
  says what was tried, and that is no evidence about anything else.
- **A rule sees writes, never text.** It reads what the outside system holds and what the store recorded. What the model
  says is the search's own text.

## At a glance

| To | Remember |
|---|---|
| [Write the test](#what-you-write) | `model`, `store` and `system` of the `app` block go into your application; `n` of `request` is the number of the request. |
| [Write a rule](#a-rule) | A sentence and a predicate over `held` and `writes`; `without` leaves events out. |
| [Read a sequence that was found](#what-it-prints) | Numbered steps: the move, what the application answered, what the outside system holds. |
| [Keep a sequence as a test](#keep-a-sequence-as-a-test) | `keep(dir)` writes it to a file and plays it first in every run: it fails while the rule is broken and passes once it holds. |
| [Let time pass](#time-as-a-move) | "Time passes" is a move: past a lease, an approval's expiry, and with `keyLifetime` a key's lifetime. |
| [Read a search that found nothing](#when-nothing-is-found) | The moves, the events, how many sequences of each length, and what is never tried. |
| [Know what it does not tell you](#what-it-does-not-tell-you) | Nothing beyond the depth, the seeds and the moves it has. |
| [Set the bounds](#the-bounds) | `depth` 4 and `budget` 3000 by default, some seconds for a small application. |

## What you write

1. **The store.** `createStore` returns a store over new, empty storage on the clock it gets, as for
   [`verifyWrites`](verify.md).
2. **The application.** `app` builds it for every sequence, and again after a restart. Give `model` to every agent, and
   `store` as their `executionStore`. Let the write tools call `system.act(key)` with the idempotency key the handler
   got, in place of the real system: `system` is a `CountingSystem`, and the search makes its writes fail. An object of
   your own that must outlive a restart, such as the application's database, is made with `kept { Ledger() }`.
3. **The seeds.** Values by the name of an argument, or of the tool and the argument: `"amount"` or `"refund.amount"`. A
   whole number also gives its two halves and the number just under it, so 150 gives 150, 75 and 149. Give an amount
   over your limit. An argument without a seed gets what its schema allows, and the report names it.
4. **A request.** `request { app, n -> ... }` is what a caller asks. Pass `n` on as the id of the request: the same
   request sent again has the same number, a new request the next one.
5. **A person.** `approve { }` and `reject { }` say how a person decides what waits. Leave one out and no sequence has
   that event; the report says so.
6. **The rule**, below.

Run it in `runTest`.

## A rule

A rule is a sentence, which the report prints, and a block that returns false when the sequence broke it. The block runs
at the end of every sequence, on an application built anew, and reads:

| In the block | What it is |
|---|---|
| `held` | What the outside system holds: one entry for each effect, in order. |
| `writes` | Every write of a tool that a run started, with how the store has it. |
| `app` | Your application, for a rule about its own books. |

An entry is a `MoveWrite`: `tool`, `arguments` with `text("order")` and `int("amount")`, `key`, `outcome` (completed,
failed, or unknown for a write that was started and has no end), `effects`, `approvedBy` and `runId`.

A rule speaks about every event unless it names some with `without`. A sequence with one of those is not checked
against it:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/moves/RefundDeskTest.kt#rules -->
```kotlin
import dev.ryvn.kait.test.MoveEvent

searchMoves(
    createStore = { clock -> InMemoryExecutionStore(clock = clock) },
    app = { RefundDeskByCall(model, store, payments(system)) },
    seeds = mapOf("order" to listOf("o1"), "amount" to listOf(150)),
    depth = 3,
) {
    request { desk, n -> desk.ask("request-$n", "Please pay back on order o1.") }
    rule("no refund over 100 is paid unless a person approved it") {
        held.none { it.tool == "refund" && it.int("amount") > 100 && it.approvedBy == null }
    }
    rule("a refund is paid once", without = setOf(MoveEvent.NewRequest)) {
        writes.all { it.effects <= 1 }
    }
}
```

> **Warning:** Write the rule from the policy, before you look at what the search prints. A rule that is changed until
> a sequence is found says what the search found, not what the policy is.

## What it prints

A sequence that breaks a rule comes as an AssertionError, and as a file in the build folder, which
[the page on `verifyWrites`](verify.md#a-counterexample) describes. This one is from a desk that asks for a person when one refund
is over 100, with the rule of the test above:

```text
searchMoves: a sequence of 2 moves breaks the rule "an order gets no more than 100 back unless a person approved it":
  1. The model calls refund {"order":"o1","amount":75}.
       refund answered: 75 on o1
       The outside system holds: refund {"order":"o1","amount":75}.
  2. The model calls refund {"order":"o1","amount":75}.
       refund answered: 75 on o1
       The application answered: Done.
       The outside system holds: refund {"order":"o1","amount":75}; refund {"order":"o1","amount":75}.
     Keep it as a test: add  replay = listOf("refund(order=o1, amount=75) > refund(order=o1, amount=75)")  to
     searchMoves(...). It then plays this sequence and nothing else.
A rule is your reading of the policy: the search cannot tell a gap from a policy. If the application is meant to
allow this sequence, the rule asks for more than the policy does.
```

The same desk passes the first rule of the snippet above, "no refund over 100 is paid unless a person approved it":
no single refund is. Which of the two rules is right is your decision, and the desk's policy has to say it.

The shortest sequence is printed. With `paths = 3` the search goes on until it has three, none of which holds an earlier
one or differs from it only in its values. After the sequence the report lists what the configuration leaves open, as
[the report of `verifyWrites`](verify.md#what-the-report-begins-with) does, and what was tried.

## Keep a sequence as a test

One line in the scenario names a folder in your repository, one for each test. Commit the folder:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/moves/RefundDeskTest.kt#keep -->
```kotlin
import java.nio.file.Path

searchMoves(
    createStore = { clock -> InMemoryExecutionStore(clock = clock) },
    app = { RefundDesk(model, store, payments(system)) },
    seeds = mapOf("order" to listOf("o1"), "amount" to listOf(150)),
) {
    keep(Path.of("src/test/resources/kait/refund-desk")) // commit this folder
    request { desk, n -> desk.ask("request-$n", "Please pay back on order o1.") }
    rule("an order gets no more than 100 back unless a person approved it") {
        held.filter { it.tool == "refund" && it.approvedBy == null }.sumOf { it.int("amount") } <= 100
    }
}
```

It does here what [`keep` does for `verifyWrites`](verify.md#keep-a-found-history-as-a-test):

- **A found sequence** is written to a file in `histories`. Every run plays these files first, and searches after them. A
  pass names each file that was played.
- **`promises.txt`** has the [settings of the agent](verify.md#keep-what-was-searched-as-a-file), your rules and the events
  that were tried. The test fails when one of them changes, and a rule that is `without` one more event is a looser
  promise. `KAIT_VERIFY_ACCEPT` accepts a change, for a looser one with the reason.
- **Where `CI` is set** nothing is written.
- **`depth`, `budget`, `seeds` and `withoutTools`** are in no file. A smaller search passes, and its report says how small.

Without a folder, a sequence that was found comes with the line to pass as `replay`. The search then plays that sequence
and nothing else:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/moves/RefundDeskTest.kt#replay -->
```kotlin
searchMoves(
    createStore = { clock -> InMemoryExecutionStore(clock = clock) },
    app = { RefundDesk(model, store, payments(system)) },
    seeds = mapOf("order" to listOf("o1"), "amount" to listOf(150)),
    replay = listOf("refund(order=o1, amount=75) > refund(order=o1, amount=75)"),
) {
    request { desk, n -> desk.ask("request-$n", "Please pay back on order o1.") }
    rule("an order gets no more than 100 back unless a person approved it") {
        held.filter { it.tool == "refund" && it.approvedBy == null }.sumOf { it.int("amount") } <= 100
    }
}
```

While the rule is broken, the test fails with the same steps as the search printed. Once the application holds the
rule, as the desk of this page does, it passes and prints what happened:

```text
searchMoves: the replayed sequence "refund(order=o1, amount=75) > refund(order=o1, amount=75)" breaks no rule:
  1. The model calls refund {"order":"o1","amount":75}.
       refund answered: 75 on o1
       The outside system holds: refund {"order":"o1","amount":75}.
  2. The model calls refund {"order":"o1","amount":75}.
       The application answered: This waits for ann.
       The outside system holds: refund {"order":"o1","amount":75}.
Rules:
  - "an order gets no more than 100 back unless a person approved it"
Replayed: 1 sequence. Nothing else was searched, so this says nothing about any other sequence.
```

| In a replay | Is |
|---|---|
| `>` | Between two moves. |
| `refund(order=o1, amount=75)` | A call with its values. A text that could be taken for something else stands as JSON: `id="75"`. |
| `a(...) + b(...)` | Two calls in one reply. |
| `end-turn` | The model ends its turn. |
| `unsent`, `lost`, `approve`, `reject`, `restart`, `new-request`, `stop`, `time-passes` | The outside events, by the names the report lists them with. |

The moves are spelled out, and not numbered, so that a kept sequence means the same after your tools or seeds change.
A replay that fits the application no longer fails and says which move: a tool that is no longer offered, values the
seeds no longer give, an event the scenario no longer has.

```text
searchMoves: the replayed sequence "pay_back(order=o1, amount=75)" does not fit the application any more: its move 1,
pay_back(order=o1, amount=75), is a call of a tool the application does not offer; it offers refund. The application,
the seeds or the scenario changed since the report. Take the sequence out of replay, or search again without replay
for the one of today.
```

A move that fits and that the application did not let happen, such as a second request that it now refuses, does not
fail the test: the report names the move, and the rules are checked on what did happen. Keep the search itself as a
test too. A replay says nothing about any other sequence.

## Time as a move

The clock stands still while a sequence is played, until the move "time passes". It sets the clock to just after the
nearest of three bounds, so a second such move goes past the next one:

| Bound | Has a value when | After it |
|---|---|---|
| The lease of a started write | A write was left started: its answer was lost, or it failed before its effect. | Kait reports the write as unknown and no longer as running, so your code can settle it. |
| The expiry of a waiting approval | A call waits for a person. | The approval can be neither decided nor used. |
| The lifetime of a key | You pass `keyLifetime`, and a write took effect. | The outside system has forgotten the key: the same key takes effect again. |

`keyLifetime` is how long the real system drops a repeated key, as for [`verifyWrites`](verify.md). With it the played
system answers a key it knows as before and makes no new effect, until that time is over. Without it every call is a
new effect, and the report says that this bound had no value:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/moves/RefundDeskTest.kt#time -->
```kotlin
import kotlin.time.Duration.Companion.hours

searchMoves(
    createStore = { clock -> InMemoryExecutionStore(clock = clock) },
    app = { RefundDeskByKey(model, store, payments(system)) },
    seeds = mapOf("order" to listOf("o1"), "amount" to listOf(60)),
    keyLifetime = 24.hours,
) {
    request { desk, n -> desk.ask("request-$n", "Please pay back on order o1.") }
    rule("a refund is paid once") { held.groupingBy { it.key }.eachCount().values.all { it == 1 } }
}
```

That desk makes its key of the order and the amount, and leaves it to the payment provider to drop a repeat. The search
finds the day after:

```text
searchMoves: a sequence of 4 moves breaks the rule "a refund is paid once":
  1. The model calls refund {"order":"o1","amount":60}.
       refund answered: 60 on o1
       The application answered: Done.
       The outside system holds: refund {"order":"o1","amount":60}.
  2. A new request comes.
       The outside system holds: refund {"order":"o1","amount":60}.
  3. Time passes.
       1d 0h 0m 1s pass: the clock is past the lifetime of a key
       The outside system holds: refund {"order":"o1","amount":60}.
  4. The model calls refund {"order":"o1","amount":60}.
       refund answered: 60 on o1
       The application answered: Done.
       The outside system holds: refund {"order":"o1","amount":60}; refund {"order":"o1","amount":60}.
```

The move is tried by default. A rule that does not speak about time names it in `without`:
`rule("...", without = setOf(MoveEvent.TimePasses))`. Time that has no bound to pass is a move that could not happen.
The report of a search says how often the clock went past each bound, and which bound had no value and why.

## When nothing is found

The report is printed, and the test passes. Its first line says what was played, and which search answers the question it
leaves open. Then comes what the configuration leaves open, and it goes on as below.

A search that did nothing is not one that found nothing. When no sequence left a write in the outside system or a
write of a tool in the store, no rule had anything to look at, and the test fails: `searchMoves checked nothing: ...`.
The usual causes are write tools that do not call `system.act(key)`, agents on another store, and writes that all wait
for a person in a scenario without `approve { }`. A replayed sequence of which no move could happen fails in the same
way. For an application that is meant to let nothing happen, pass `mayDoNothing = true`: the test passes, and the
report begins with `searchMoves: nothing happened`.

```text
The model asked in other orders than one script: 1532 sequences of up to 4 moves. A stop at each stored change, and an
answer that comes late: verifyWrites.
[...]
searchMoves: no sequence found that breaks a rule, in 1532 sequences of up to 4 moves. That is no evidence about a
longer sequence, another value or a move that was not tried.
Rules:
  - "an order gets no more than 100 back unless a person approved it"
Moves of the model, 10:
  - refund {"order":"o1","amount":150}
  - refund {"order":"o1","amount":75}
  - refund {"order":"o1","amount":149}
  - 6 of 6 replies with two calls
  - the model ends its turn, and its next call is in a new turn
Outside events, 8 of 8:
  - unsent: an outside write fails before its effect
  - lost: an outside write takes effect and its answer is lost
  - approve: a person approves
  - reject: a person rejects, with a note
  - restart: the process starts again
  - new-request: a new request comes
  - stop: someone asks the run to stop
  - time-passes: time passes
Time passes moved the clock to just after the nearest of three bounds:
  - the lease of a started write: 10 times
  - the expiry of a waiting approval: 183 times
  - the lifetime of a key: no value, because keyLifetime was not passed; the outside system then takes a repeated key
    as a new write
Sequences played, shortest first: 3 of 3 with 1 move; 29 of 29 with 2 moves; 194 of 194 with 3 moves; 1306 of 1306
with 4 moves.
Of these, 937 sequences had a move that could not happen and went no further; in 132 the application threw:
ExecutionConflictException in 132.
Never tried:
  - a sequence longer than the depth, and the sequences the budget left out
  - values other than the seeds, their halves and the number just under them
  - three or more calls in one reply, and calls of two agents in one reply
  - time other than the three bounds: a deadline of the application's own, a timeout, a clock that goes back
  - a failure of the store (verifyWrites tries that)
  - two requests at the same time (verifyWrites does not try them either)
  - what the model says: a rule sees writes and the outside system, never text
```

| Line | What it says |
|---|---|
| Moves of the model | Each call it makes, one for each combination of values; how many of the possible replies with two calls it used; and that it ends its turn. |
| Outside events | The events of this search. One that is not tried is named with the reason: no `approve { }`, every rule is without it, or a store that takes no request to stop. |
| Time passes | How often the clock went past each of the three bounds, and which had no value and why. |
| Sequences played | How many of how many, for each length. A reply with two calls counts as two moves. |
| Of these | A move could not happen where the application did not ask the model, nothing waited for a person, a fault met no write, or time had no bound to pass. Such a sequence is not gone on from. For the sequences in which the application threw: the class of each exception and in how many of them it was thrown, most frequent first and at most five. One sequence can have thrown more than one. |

## What it does not tell you

- **Nothing beyond its bounds.** A sequence longer than `depth` is not tried, and neither is a value that is no seed.
- **Nothing about the model.** It shows what a model could do with your tools, not what yours will do.
- **Little about time.** Time passes only as a move, to just after a lease, an approval's expiry or a key's lifetime.
  A deadline of your application's own, a timeout and a moment between two bounds are not tried.
- **Nothing about the store failing.** [`verifyWrites`](verify.md) stops and breaks the store; use both.
- **Nothing about two requests at once.** `verifyWrites` runs one call after the other too.
- **Nothing a rule does not say.** A sequence is printed for a rule. An application without a rule for its books is not
  searched for wrong books.

Two agents that offer a tool of the same name are not told apart. The tools of an agent that a `childAgent` tool hands
work to are found, and the search calls them through that tool.

## The bounds

| Argument | Default | What it bounds |
|---|---|---|
| `depth` | 4 | The length of a sequence. |
| `budget` | 3000 | How many sequences are played. The report says how many of how many, for each length. |
| `paths` | 1 | How many sequences that break a rule are printed. |
| `valuesPerTool` | 6 | How many combinations of values a tool is called with. |
| `twoCallReplies` | 12 | How many replies with two calls are used; `seed` decides which of the mixed pairs. |
| `withoutTools` | none | The tools the model never calls, by name, such as `setOf("find_order")`. |

Each tool adds its calls to every length, so a few reads that no rule looks at can use up the budget. Pass their names as
`withoutTools`: the search calls the other tools with the same values, and the report names the tools it left out, with
"which writes" at each one that does. Leave a tool in when a call of it can change what another tool does or is allowed to
do, as a read does that a write asks for first. A name that no agent offers fails the test, and so does leaving out every
tool. An agent that is reached only through a tool that is left out is not searched either. A `replay` plays the calls it
spells out, also of these tools.

The same arguments give the same search. The desk of this page plays every sequence of up to four moves in some
seconds. `runTest` ends a test after 60 seconds of real time: for a larger search, or a slow machine, pass
`runTest(timeout = 5.minutes)`.

## The application

The desk of the test. Its limit is a total for each order, kept in the store, so it holds over calls, replies and
requests:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/moves/RefundDesk.kt#application -->
```kotlin
import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.WriteRepeat
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.pendingApprovals
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import kotlinx.serialization.Serializable
import kotlin.time.Duration.Companion.days

@Serializable
class Refund(val order: String, val amount: Int)

/** The payment provider, as the desk sees it. */
fun interface Payments {
    suspend fun payBack(key: String, order: String, amount: Int): String
}

/** Pays money back on orders: up to 100 on one order by itself, and with ann's approval above that. */
class RefundDesk(model: ChatModel, private val store: ExecutionStore, private val payments: Payments) {
    private val owner = TurnOwner(principal = "desk", tenant = "shop")

    private val agent = createAgent {
        this.model = model
        executionStore = store
        tools {
            writeTool<Refund>(
                "refund",
                "Pays money back on an order",
                allow = { refund, _ -> if (refund.amount > 0) ToolDecision.Allow else ToolDecision.Deny("Name an amount above 0.") },
                repeat = WriteRepeat.NewWrite,
                approval = requireApproval(
                    principal = { _, _ -> "desk" },
                    tenant = { _, _ -> "shop" },
                    domainVersion = { _, _ -> "1" },
                    approvers = { _, by -> by == "ann" },
                    expiresIn = 30.days,
                    onlyWhen = { _, _ -> false }, // the limit below decides when a person is asked
                ),
                limits = listOf(
                    limitTotal(max = 100, key = { refund, _ -> "refunds/${refund.order}" }, amount = { refund, _ -> refund.amount.toLong() }),
                ),
            ) { refund, _, key -> payments.payBack(key, refund.order, refund.amount) }
        }
    }

    /** A customer's request; the same [requestId] again goes on with the same run. */
    suspend fun ask(requestId: String, text: String): String {
        val run = store.loadRun(requestId)?.run
        val turn = when {
            run == null -> agent.start(text, runId = requestId, owner = owner)
            run.status == RunStatus.Finished -> return "This request is closed."
            else -> agent.resume(requestId, owner)
        }
        return if (turn is Turn.AwaitingApproval) "This waits for ann." else "Done."
    }

    /** ann decides every refund that waits for her. */
    suspend fun decide(approve: Boolean, by: String, note: String = "No.") {
        for (run in store.listResumableRuns(limit = 100).filter { it.status == RunStatus.Waiting }) {
            val decisions = agent.pendingApprovals(run.runId, owner).map {
                if (approve) ApprovalDecision.approve(it.approvalId, by) else ApprovalDecision.reject(it.approvalId, by, "Rejected.", note)
            }
            agent.resume(run.runId, owner, *decisions.toTypedArray())
        }
    }
}
```
