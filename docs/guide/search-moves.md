# Search the model's moves

`searchMoves` in `kait-test` tests your application without a model: Kait plays one. It reads the tools your application
offers, makes calls from their schemas and from values you give, mixes in what happens outside, and looks for a sequence
after which a rule of yours is broken. The rule is your reading of the policy, and the search cannot tell a gap from a
policy: a limit "for each refund" that two refunds get past is a gap only if your rule says that the limit is for each
order. It is experimental. Every Kotlin snippet on this page compiles in the repository's build.

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/moves/RefundDeskTest.kt#test -->
```kotlin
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

A sequence that breaks a rule comes as an AssertionError. This one is from a desk that asks for a person when one refund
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
A rule is your reading of the policy: the search cannot tell a gap from a policy. If the application is meant to
allow this sequence, the rule asks for more than the policy does.
```

The same desk passes the first rule of the snippet above, "no refund over 100 is paid unless a person approved it":
no single refund is. Which of the two rules is right is your decision, and the desk's policy has to say it.

The shortest sequence is printed. With `paths = 3` the search goes on until it has three, none of which holds an earlier
one or differs from it only in its values. After the sequence the report lists what the configuration leaves open, as
[the report of `verifyWrites`](verify.md#what-the-report-begins-with) does, and what was tried.

## When nothing is found

The report is printed, and the test passes. It begins with what the configuration leaves open, and goes on:

```text
searchMoves: no sequence found that breaks a rule, in 1265 sequences of up to 4 moves. That is no evidence about a
longer sequence, another value or a move that was not tried.
Rules:
  - "an order gets no more than 100 back unless a person approved it"
Moves of the model, 10:
  - refund {"order":"o1","amount":150}
  - refund {"order":"o1","amount":75}
  - refund {"order":"o1","amount":149}
  - 6 of 6 replies with two calls
  - the model ends its turn, and its next call is in a new turn
Outside events, 7 of 7:
  - unsent: an outside write fails before its effect
  - lost: an outside write takes effect and its answer is lost
  - approve: a person approves
  - reject: a person rejects, with a note
  - restart: the process starts again
  - new-request: a new request comes
  - stop: someone asks the run to stop
Sequences played, shortest first: 3 of 3 with 1 move; 29 of 29 with 2 moves; 179 of 179 with 3 moves; 1054 of 1054
with 4 moves.
Of these, 757 sequences had a move that could not happen and went no further; in 118 the application threw.
Never tried:
  - a sequence longer than the depth, and the sequences the budget left out
  - values other than the seeds, their halves and the number just under them
  - three or more calls in one reply, and calls of two agents in one reply
  - the clock: an approval that expires, a lease that ends, a key the outside system forgot
  - two requests at the same time, and a failure of the store (verifyWrites tries those)
  - what the model says: a rule sees writes and the outside system, never text
```

| Line | What it says |
|---|---|
| Moves of the model | Each call it makes, one for each combination of values; how many of the possible replies with two calls it used; and that it ends its turn. |
| Outside events | The events of this search. One that is not tried is named with the reason: no `approve { }`, every rule is without it, or a store that takes no request to stop. |
| Sequences played | How many of how many, for each length. A reply with two calls counts as two moves. |
| Of these | A move could not happen where the application did not ask the model, nothing waited for a person, or a fault met no write. Such a sequence is not gone on from. |

## What it does not tell you

- **Nothing beyond its bounds.** A sequence longer than `depth` is not tried, and neither is a value that is no seed.
- **Nothing about the model.** It shows what a model could do with your tools, not what yours will do.
- **Nothing about time.** The clock stands still: no approval expires, no lease ends. A write whose outcome is unknown
  and that your application settles only after its lease stays open in every sequence.
- **Nothing about the store failing, or two requests at once.** [`verifyWrites`](verify.md) stops and breaks the store;
  use both.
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

The same arguments give the same search. The desk of this page plays the 1265 sequences of up to four moves in some
seconds. `runTest` ends a test after 60 seconds of real time: for a larger search, or a slow machine, pass
`runTest(timeout = 5.minutes)`.

## The application

The desk of the test. Its limit is a total for each order, kept in the store, so it holds over calls, replies and
requests:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/moves/RefundDesk.kt#application -->
```kotlin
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
