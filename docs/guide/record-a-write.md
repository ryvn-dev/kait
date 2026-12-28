# Record a write of your own code

`recordedWrite` puts one write to another system, such as a refund, on record in an [execution store](../stores.md). It
needs no agent and no model, so it fits a tool of another framework, a request handler or a job. When the same request
comes again, or a process stopped half way, the next call finds the record and does not make the write again.

It is experimental: use it with `@OptIn(ExperimentalKaitApi::class)`.

## One write

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/write/RecordAWriteTest.kt#write -->
```kotlin
suspend fun refund(order: String, cents: Long): WriteOutcome<String> =
    store.recordedWrite("refund-$order", "refund", boundTo = "$cents cents", find = { key -> payments.find(key) }) { key ->
        payments.refund(order, cents, idempotencyKey = key)
    }
```

You say four things:

- **The run id**, `"refund-$order"`: the id of the business operation. Do not take the id of a request, of a tool call or
  of an invocation. Those are new each time, and under a new id the write is made again.
- **The name of the work**, `"refund"`. One run holds one write: another write of the same order gets its own run id.
- **What it is about**, `boundTo`. A call with the same run id and another amount is refused, and nothing runs.
- **How to ask for it**, `find`: what the other system says of the write with that idempotency key, or null when it knows
  none. You can leave it out. A person then has to settle a write that was cut off.

The block makes the write with the key it gets. Send that key: it is the same in every process.

## What comes back

The outcome is a value, so the text of an exception does not reach a model or a customer by accident:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/write/RecordAWriteTest.kt#answer -->
```kotlin
suspend fun answer(order: String, cents: Long): String = when (val outcome = refund(order, cents)) {
    is WriteOutcome.Done -> "Refunded, receipt ${outcome.value}."
    is WriteOutcome.NotDone -> outcome.forTheModel
    is WriteOutcome.Unknown -> outcome.forTheModel
}
```

`forTheModel` is a sentence for a model. The one of `Unknown` tells it not to do the write again and to say that it is not
confirmed yet. For a customer, write your own.

| Outcome | When | The next call with the same ids |
|---|---|---|
| `Done` | the block returned, or `find` knew the write; `repeated` says that an earlier call made it | returns the stored answer |
| `NotDone` | the block threw `ToolException`, which says that nothing took effect | makes the write again, under a new key |
| `NotDone` | the ids were used for other content or other work; `reason` names it | is refused again |
| `Unknown` | the block threw anything else or did not answer in time, or its process stopped | asks `find`, and does not make the write |

Throw `ToolException` in the block only when you know that nothing happened, such as after a refusal of the other system.
A connection that breaks says nothing about that, so let its exception pass.

`Unknown` says `why`: no `find` was given (`NoCheck`), it knew nothing (`NothingFound`), it failed (`CheckFailed`, with the
message), or another call is at the write now (`StillRunning`, with the end of its lease in `leaseUntil`). `since` is when
the write began, and `key` is what to ask the other system by. "Nothing found" does not become `NotDone` by itself, because
the request can still be on its way.

A cancelled call throws its cancellation, and a store that fails before the write began throws its error. The block may take
two minutes, or the `timeout` you pass.

## Settle an unknown write

Kait logs an unknown write at WARN with its run id and key. When `find` cannot answer, a person looks it up and your code
records the answer:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/write/RecordAWriteTest.kt#settle -->
```kotlin
suspend fun settle(order: String, receipt: String?, by: String) {
    val step = store.loadRun("refund-$order")?.outcomeUnknown?.singleOrNull()?.step ?: return
    if (receipt != null) store.reconcileCompleted("refund-$order", step, receipt, by = by)
    else store.reconcileFailed("refund-$order", step, "The bank has no such refund.", by = by)
}
```

`by` and an optional `note` stay with the step and the time, and `settledBy` of the step reads them back. They are stored as
given, so put no secret there. `store.openWrites()` lists every write of the store that waits for such an answer, with its
key, the oldest first.

After `reconcileCompleted` a call returns that answer. After `reconcileFailed` a call makes the write again, so record it only
when the request can no longer arrive ([Reconciling a started step](../durable-steps.md#reconciling-a-started-step)).

No request may come back for a write whose process stopped. So have a job call the function again, at start-up and on a timer,
with the refunds that your own table has as asked for and not confirmed. It returns those that a person has to settle:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/write/RecordAWriteTest.kt#recover -->
```kotlin
suspend fun recover(open: List<Refund>): List<WriteOutcome.Unknown> =
    open.mapNotNull { refund(it.order, it.cents) as? WriteOutcome.Unknown }
```

The runs of writes that are not done yet are also in `store.listResumableRuns(...)`, among the other open runs of that store.

Keep finished runs as long as the same request can come again. Once `deleteFinishedRuns` removed a run, a repeated request
finds no record, and its write is made again.

## Several steps in one run

When one operation makes more than one write, open a run scope on the store. It has `durableStep`, `readStep` and
`withDeadline` as a run scope of an agent does, and no model and no tools:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/write/RecordAWriteTest.kt#steps -->
```kotlin
suspend fun fulfil(store: ExecutionStore, warehouse: Warehouse, order: String): String {
    val parcel = store.runScope("order-$order") {
        val reservation = durableStep<String>("reserve", 1, boundTo = order) { warehouse.reserve(order) }
        durableStep<String>("ship", 1, boundTo = reservation) { warehouse.ship(reservation) }
    }
    store.finishRun("order-$order") // no step follows, so the store may prune the run
    return parcel
}
```

These steps throw where `recordedWrite` returns a value: KAIT-E123 when the outcome is unknown, and KAIT-E126 when a step was
left started. [Durable steps](../durable-steps.md) has all their rules. On a store with
[run leases](../durable-steps.md#run-leases) the scope takes the lease of its run, so one worker at a time is in it.

## From Java

`RecordedWrites` has the same functions for code that blocks. No coroutine shows, and your code may throw checked exceptions:

```java
class RefundService {
    private final RecordedWrites writes;
    private final PaymentClient payments;

    RefundService(ExecutionStore store, PaymentClient payments) {
        this.writes = new RecordedWrites(store);
        this.payments = payments;
    }

    String refund(String order, long cents) throws InterruptedException {
        WriteOutcome<String> outcome = writes.write(
            "refund-" + order, "refund", cents + " cents",
            key -> payments.refund(order, cents, key), // makes the write
            key -> payments.find(key)); // asks for it later, null when the provider knows none
        if (outcome instanceof WriteOutcome.Done<String> done) return "Refunded, receipt " + done.getValue() + ".";
        if (outcome instanceof WriteOutcome.NotDone notDone) return notDone.getForTheModel();
        return ((WriteOutcome.Unknown) outcome).getForTheModel();
    }
}
```

The write comes first and the question second. Your code runs on another thread than the caller's, so an open transaction of the
caller is not there. When the timeout passes, that thread is interrupted. Answers are strings. `writes.runScope("order-42",
steps -> ...)` gives the steps of a run, and `writes.finishRun("order-42")` ends it.

## Search it for a history that writes twice

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/write/RecordAWriteTest.kt#verify -->
```kotlin
@Test
fun `no refund is made twice`() = runTest {
    verifyWrites(
        createStore = { clock -> InMemoryExecutionStore(clock = clock) },
        app = { RefundDesk(store, payments(system)) },
        keyLifetime = 24.hours, // how long the bank drops a repeated key
    ) {
        call("refund") { it.refund("42", cents = 1900).orThrow() }
        call("the same request again") { it.refund("42", cents = 1900).orThrow() }
        recover { desk -> desk.recover(listOf(Refund("42", 1900))).forEach { error("not known: ${it.why}") } }
    }
}

private fun WriteOutcome<String>.orThrow(): String = when (this) {
    is WriteOutcome.Done -> value
    is WriteOutcome.NotDone -> error(reason)
    is WriteOutcome.Unknown -> error("not known: $why")
}
```

[`verifyWrites`](verify.md) stops the application before and after each stored change, loses answers and repeats requests. A
`find` that answers wrongly is one of the mistakes it finds. An outcome that is not known has to be reported, so the test
throws on it.
