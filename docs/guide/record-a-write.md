# Record a write of your own code

- **A write to your own database:** use [the transaction step](#a-change-in-your-own-database).
- **A write to another system**, such as a refund at a bank: use [`recordedWrite`](#one-write) with a `find`.

The transaction step stores the change and its record in one commit. The record of `recordedWrite` is a commit of its own. Around
a change in your own database, a stop between the two can leave the outcome unknown until a person settles it.

Both keep the record in an [execution store](../stores.md). They need no agent and no model, so they fit a tool of another
framework, a request handler or a job. When the same request comes again, or a process stopped half way, the next call with the
same run id finds the record. It does not make a write again that is recorded as done, or whose outcome is not known. A write
that is known not to have happened it makes.

Both are experimental: use them with `@OptIn(ExperimentalKaitApi::class)`. [Java](#from-java) has the same two.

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

`forTheModel` is a sentence for a model. The one of `Unknown` tells it not to do the write again and to tell the user
that it is not known whether it was done and has to be checked. For a customer, write your own.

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
key, the oldest first. Java has [the same calls](#settle-a-write-from-java).

When you know that the write happened and not what the other system answered, record a sentence that says so, such as "The bank
has this refund; its receipt is not known.", and never an empty text: a model can take an empty answer for nothing done, and
ask for the write again.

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

## A change in your own database

`recordedWrite` is for another system, so a stop between the write and its record leaves a question. When the write is a row
of your own database, and the tables of a `JdbcExecutionStore` are in that database too, put both into one transaction. Then
the row is there exactly when its record is, and there is no `find` and nothing to settle:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/write/OwnTransactionTest.kt#own-transaction -->
```kotlin
suspend fun credit(order: String, cents: Long): WriteOutcome<Int> =
    store.transactionStep("credit-$order", "credit", boundTo = "$cents cents") { connection ->
        connection.prepareStatement("INSERT INTO credits (order_id, cents) VALUES (?, ?)").use {
            it.setString(1, order)
            it.setLong(2, cents)
            it.executeUpdate()
        }
    }
```

Kait opens the transaction, hands you its connection and commits. The outcomes are those above, and the run id and `boundTo`
mean the same. A block that throws takes everything back and leaves no record, so the next call runs it again.

Use `transactionStepIn` when the transaction is yours. Kait then writes the record on your connection, and never commits it or
rolls it back:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/write/OwnTransactionTest.kt#callers-transaction -->
```kotlin
fun creditInYours(order: String, cents: Long): WriteOutcome<Int> = try {
    creditOnce(order, cents)
} catch (notKnown: CreditNotKnown) {
    try {
        creditOnce(order, cents) // finds the credit when it was stored, and makes it when it was not
    } catch (_: Exception) {
        throw notKnown
    }
}

private fun creditOnce(order: String, cents: Long): WriteOutcome<Int> = dataSource.connection.use { connection ->
    connection.autoCommit = false
    val outcome = try {
        store.transactionStepIn(connection, "credit-$order", "credit", boundTo = "$cents cents") {
            insertCredit(connection, order, cents)
        }
    } catch (failure: Exception) {
        connection.rollback()
        throw failure
    }
    try {
        connection.commit()
    } catch (failure: SQLException) {
        throw CreditNotKnown(order, failure)
    }
    outcome
}

class CreditNotKnown(order: String, cause: SQLException) :
    Exception("It is not known whether the credit of order $order was stored. Send the same request again.", cause)
```

A `commit()` that throws does not say that nothing was stored: the connection can break after the database carried it out. So the
example makes the same call again, and when that fails too, it says that the outcome is not known.

In Spring the transaction of a `@Transactional` method is on the connection that `DataSourceUtils` returns:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/write/OwnTransactionTest.kt#spring -->
```kotlin
open class CreditService(private val dataSource: DataSource, private val jdbc: JdbcTemplate, private val store: JdbcExecutionStore) {
    @Transactional(rollbackFor = [Exception::class]) // without it Spring commits after a checked exception
    open fun credit(order: String, cents: Long): WriteOutcome<Int> {
        val connection = DataSourceUtils.getConnection(dataSource) // the one this transaction is on
        return store.transactionStepIn(connection, "credit-$order", "credit", boundTo = "$cents cents") {
            jdbc.update("INSERT INTO credits (order_id, cents) VALUES (?, ?)", order, cents)
        }
    }
}
```

Rules for both:

- **One database.** The connection has to lead to the database, and the schema, that hold the store's tables. Call
  `createSchema()` on the store at start-up: it is how the store knows its own tables from others with the same names. Another
  database, missing tables, a connection in auto-commit mode and a read-only one are refused with KAIT-E257, before the block
  runs.
- **Only rows in the block.** A mail or a call to a bank is not taken back by a rollback. Use `recordedWrite` for those.
- **The block can run again.** `transactionStep` repeats it, up to five times in all, when the database aborts the transaction
  because of another one. `transactionStepIn` repeats nothing: run your whole transaction again.
- **With `transactionStepIn`, roll back after any exception**, and believe `Done` only after your commit. A transaction that is
  committed although the step threw can leave the step open, and later calls answer `Unknown`. Spring commits after a checked
  exception, an `SQLException` among them, unless you say `rollbackFor`.
- **When your own `commit()` throws, the change may be stored all the same.** Do not report a failure: open a new transaction and
  make the same call again. `Done` with `repeated = true` says that it was stored. With `repeated = false` it was not, and this
  commit stores it. In Spring the exception comes out of the `@Transactional` method, so its caller makes the call again.
- **Keep it short.** A second call of the same step waits until the first transaction ends.
- **Keep the run** as long as the same request, or a turn that made the change, can come again. After `deleteFinishedRuns`
  removed it, the change is made again.

In a write tool, pass the key of the handler as the run id: `store.transactionStep(key, "credit", boundTo = ...)`. When a stop
leaves the turn's own step started, `store.loadRun(key)` says whether the change happened: as long as you keep the run, it is
there if the change was stored, and not there if it was not.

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

Two classes have the same functions for code that blocks, and a third [settles a write](#settle-a-write-from-java). No coroutine and no serializer shows, and your code may throw checked
exceptions: `SQLException` in a transaction step, any in `RecordedWrites`. The choice is the one at the top of this page.

`outcome.fold(...)` reads what comes back: it takes one function for each case, so none can be forgotten. From Java 21 a `switch`
over `WriteOutcome.Done<String> done`, `WriteOutcome.NotDone notDone` and `WriteOutcome.Unknown unknown` does the same and needs
no `default`.

**Your own database:** `TransactionSteps`. The store is in that database:

<!-- snippet: examples/doc-snippets/src/test/java/dev/ryvn/kait/docs/guide/write/CreditDeskJavaTest.java#open -->
```java
var store = new JdbcExecutionStore(dataSource, JdbcDialect.Sqlite);
store.createSchemaBlocking(); // once, when the service starts
var desk = new CreditDesk(store);
```

<!-- snippet: examples/doc-snippets/src/test/java/dev/ryvn/kait/docs/guide/write/CreditDeskJavaTest.java#java -->
```java
class CreditDesk {
    private final TransactionSteps steps;

    CreditDesk(JdbcExecutionStore store) {
        this.steps = new TransactionSteps(store);
    }

    String credit(String order, long cents) throws SQLException, InterruptedException {
        WriteOutcome<String> outcome = steps.step("credit-" + order, "credit", cents + " cents", connection -> {
            try (var insert = connection.prepareStatement("INSERT INTO credits (order_id, cents) VALUES (?, ?)")) {
                insert.setString(1, order);
                insert.setLong(2, cents);
                insert.executeUpdate();
                return "Credited " + cents + " cents.";
            }
        });
        return outcome.fold(done -> done.getValue(), notDone -> notDone.getForTheModel(), unknown -> unknown.getForTheModel());
    }
}
```

When the transaction is yours, such as that of a `@Transactional` method, call `steps.stepIn(connection, ...)`. The answer is a
string. For another one pass its class before the change, such as `Integer.class`. The [rules above](#a-change-in-your-own-database)
hold for both.

**Another system:** `RecordedWrites`.

<!-- snippet: examples/doc-snippets/src/test/java/dev/ryvn/kait/docs/guide/write/RefundService.java#java -->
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
        return outcome.fold(
            done -> "Refunded, receipt " + done.getValue() + ".", notDone -> notDone.getForTheModel(), unknown -> unknown.getForTheModel());
    }
}
```

The write comes first and the question second. Your code runs on another thread than the caller's, so an open transaction of the
caller is not there. When the timeout passes, that thread is interrupted. Answers are strings. `writes.runScope("order-42",
steps -> ...)` gives the steps of a run and throws what your code throws. `writes.finishRun("order-42")` ends the run.

A transaction step inside `runScope` takes a run id of its own, such as `"order-42-credit"`. Under the id of the scope it is
`NotDone`, and nothing ran.

### Settle a write from Java

`StoredRuns` is for the person or the job that looks after open writes. It takes any execution store and lists the writes of
agents and durable steps too:

<!-- snippet: examples/doc-snippets/src/test/java/dev/ryvn/kait/docs/guide/write/SettleAWriteJavaTest.java#settle -->
```java
@Test
void annSettlesARefundWhoseAnswerWasLost() throws Exception {
    var writes = new RecordedWrites(store);
    var runs = new StoredRuns(store);
    writes.write("refund-42", "refund", "1900 cents", key -> { throw new IOException("Connection reset"); });

    OpenWrite open = runs.openWrites().get(0); // the oldest; its key is what to ask the bank by
    assertEquals("refund-42:refund@1", open.getUnknown().getKey());
    runs.reconcileCompleted(open.getRunId(), open.getStep(), "receipt 7", "ann", "On the bank's list of today.");

    var again = writes.write("refund-42", "refund", "1900 cents", key -> "a second refund"); // does not run
    assertEquals(new WriteOutcome.Done<>("receipt 7", true), again);
    assertEquals("ann", runs.settledBy("refund-42", open.getStep()).getBy());
}
```

Each open write has its run, step and tool, and `getUnknown()` has the key, why the outcome is not known and since when. When the
write did not happen, call `runs.reconcileFailed(runId, step, reason, by, note)`: the next call then makes it again. The note may
be null. A page that gets the ids back from a form makes the step with `new StepKey("refund", 1)`.

The first answer stands. Another one is refused, and the exception says why:

<!-- snippet: examples/doc-snippets/src/test/java/dev/ryvn/kait/docs/guide/write/SettleAWriteJavaTest.java#refused -->
```java
try {
    runs.reconcileFailed("refund-42", step, "The bank has no such refund.", "bob", null);
} catch (ExecutionConflictException refused) {
    said = refused.getReason() + ", settled by " + runs.settledBy("refund-42", step).getBy();
}
```

For an operator's page, `runs.listRuns(50)` lists the runs, `runs.loadRun(runId)` returns one with its steps, and
`runs.runRecord(runId)` tells as JSON text what happened in it and what to do next. When the database fails, these calls throw
its `SQLException` or Kait's KAIT-E143 without declaring it, so catch `Exception` for that.

The answer you record is a string, as `RecordedWrites` and tools have it. Settle a durable step of Kotlin code that returns
another type from Kotlin.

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

For a [change in your own database](#a-change-in-your-own-database) pass the application the data source that
`system.database` returns. It counts a row when its transaction commits, so one that is rolled back is no write, and the
search stops the process, breaks the connection and loses the answer at that commit:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/write/OwnTransactionTest.kt#verify-own -->
```kotlin
@Test
fun `no credit is written twice`() = runBlocking {
    lateinit var file: DataSource
    verifyWrites(
        createStore = { clock ->
            file = newDatabase()
            JdbcExecutionStore(file, JdbcDialect.Sqlite, clock = clock).also { it.createSchema() }
        },
        app = {
            val counted = system.database(file, rows = "SELECT order_id FROM credits")
            Credits(counted, JdbcExecutionStore(counted, JdbcDialect.Sqlite, clock = clock))
        },
    ) {
        call("credit") { check(it.credit("42", cents = 1900) is WriteOutcome.Done) }
        call("the same request again") { check(it.credit("42", cents = 1900) is WriteOutcome.Done) }
    }
}
```
