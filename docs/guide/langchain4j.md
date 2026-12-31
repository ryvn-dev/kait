# Search a service on LangChain4j

Kait works with a service on LangChain4j. The test stops the service at each commit of its database, starts it again, and
reports when a caller is then told something else than without a stop. With a rule of yours over the rows it also reports a
write that was made twice, such as a refund, with the steps that lead to it. The service keeps its framework and its code, and
Kait is only in the test. It is experimental.

The sample is a booking desk in Java on LangChain4j 1.25.1. It is ours, and written to have the two mistakes that this page
finds. Each has three steps: find it, repair it, keep it.

| The tool | After a stop | Where |
|---|---|---|
| cancels a booking | the guest is told that there is no such booking | [Find it](#find-it) |
| pays a booking back | the guest is paid twice | [A refund made twice](#a-refund-made-twice) |

All of it is in [`proofs/langchain4j-host`](../../proofs/langchain4j-host/README.md), and runs without a key and without a
network.

## Find it

The tool deletes the booking and says so:

<!-- snippet: proofs/langchain4j-host/src/test/java/dev/ryvn/kait/proofs/langchain4j/DeletingBookingTools.java#tool -->
```java
@Tool("Cancels a booking.")
public String cancel(@P(name = "booking", value = "The id of the booking.") String booking) throws SQLException {
    try (var connection = database.getConnection();
         var delete = connection.prepareStatement("DELETE FROM bookings WHERE id = ?")) {
        delete.setString(1, booking);
        return delete.executeUpdate() == 1
            ? "Booking " + booking + " is cancelled."
            : "There is no booking " + booking + ".";
    }
}
```

The desk is an AI service with that tool: `AiServices.builder(BookingDesk.class).chatModel(model).tools(tools).build()`. The
test needs `kait-test`, in the scope of the tests, and nothing else of Kait:

<!-- snippet: proofs/langchain4j-host/src/test/java/dev/ryvn/kait/proofs/langchain4j/BookingDeskTest.java#test -->
```java
class BookingDeskTest {
    @TempDir
    Path folder;

    @Test
    void aGuestWhoCancelsIsToldSoWhereverTheServiceStops() {
        VerifyEffects.of(process -> BookingDesk.open(new ScriptedModel(), new BookingTools(process.stopping(process.kept(() -> newDatabase(folder))))))
            .call("cancel", desk -> desk.chat("Please cancel my booking b1."))
            .keep(Path.of("src/test/resources/kait/cancel-booking")) // commit this folder
            .run();
    }

    static DataSource newDatabase(Path folder) throws IOException, SQLException {
        var database = new SQLiteDataSource();
        database.setUrl("jdbc:sqlite:" + Files.createTempFile(folder, "desk", ".db"));
        try (var connection = database.getConnection(); var statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE bookings (id TEXT PRIMARY KEY, guest TEXT NOT NULL, status TEXT NOT NULL)");
            statement.executeUpdate("INSERT INTO bookings VALUES ('b1', 'Ada', 'booked')");
        }
        return database;
    }
}
```

- `process.stopping(...)` wraps the `DataSource` that the tools get. The search stops the service at the commits through it.
- `process.kept(...)` makes the database once for each history, so it is still there when the service starts again.
- The lambda of `VerifyEffects.of` builds the whole service. It is called again after every stop.
- `keep(...)` is [the third step](#keep-it). Leave it out at first if you like.

A script takes the place of the model, so that every run is the same. This one decides by the last message alone and keeps no
count, because it is built again after a stop:

<!-- snippet: proofs/langchain4j-host/src/test/java/dev/ryvn/kait/proofs/langchain4j/ScriptedModel.java#model -->
```java
class ScriptedModel implements ChatModel {
    @Override
    public ChatResponse doChat(ChatRequest request) {
        var last = request.messages().get(request.messages().size() - 1);
        var tool = request.toolSpecifications().get(0).name(); // the desk has one
        var reply = last instanceof ToolExecutionResultMessage result
            ? AiMessage.from(result.text())
            : AiMessage.from(ToolExecutionRequest.builder().id("1").name(tool).arguments("{\"booking\": \"b1\"}").build());
        return ChatResponse.builder().aiMessage(reply).build();
    }
}
```

The test fails, and the report says what a guest goes through:

```text
verifyEffects found a counterexample. Broken rule: A stop changes nothing that a caller is told. [...]
Found: The process stopped right after commit#1 (DELETE FROM bookings). After that "cancel" was told "There is no booking
b1.". Without a stop it is told "Booking b1 is cancelled.".
[...]
The history, stop-after@commit#1:
  1. The caller calls "cancel".
  2. The database carries out commit#1 (DELETE FROM bookings).
  3. The process stops right after commit#1 [stop-after@commit#1].
  4. A new process starts.
  5. The caller calls "cancel" again.
  6. The database carries out commit#2 (DELETE FROM bookings: 0 rows).
  7. "cancel" returns "There is no booking b1.".
```

The booking was cancelled, and the guest who asks again hears that there never was one. Beside each commit stands what it did:
the second one deleted nothing, as the row was gone.

## Repair it

There are two ways, and the same call passes the same search with each.

**Keep the row.** The table gets a `status`, and the tool sets it. A repeat finds the row and gives the first answer:

<!-- snippet: proofs/langchain4j-host/src/main/java/dev/ryvn/kait/proofs/langchain4j/BookingTools.java#tool -->
```java
@Tool("Cancels a booking.")
public String cancel(@P(name = "booking", value = "The id of the booking.") String booking) throws SQLException {
    try (var connection = database.getConnection();
         var cancel = connection.prepareStatement("UPDATE bookings SET status = 'cancelled' WHERE id = ?")) {
        cancel.setString(1, booking);
        return cancel.executeUpdate() == 1
            ? "Booking " + booking + " is cancelled."
            : "There is no booking " + booking + ".";
    } catch (SQLException failure) {
        if (isCancelled(booking)) return "Booking " + booking + " is cancelled.";
        throw failure;
    }
}

private boolean isCancelled(String booking) throws SQLException {
    try (var connection = database.getConnection();
         var look = connection.prepareStatement("SELECT 1 FROM bookings WHERE id = ? AND status = 'cancelled'")) {
        look.setString(1, booking);
        return look.executeQuery().next();
    }
}
```

The `catch` is for a commit that fails: the database may have carried it out before the connection broke, and the driver does not
say which. LangChain4j gives the model the message of the exception, so without the second look the guest is told that it failed,
although the booking is cancelled. The search finds that as `lost@commit#1`: [a commit that fails](verify.md#a-commit-that-fails).

**Delete the row and record it.** When the row has to go, store a record of the cancellation by the same commit. The row is in
your own database, so this takes a transaction step. `RecordedWrites` is for a write to another system, such as a payment: around
this deletion its record is a commit of its own, and a stop between the two can leave the outcome unknown until a person settles it.

The tables of a `JdbcExecutionStore` are in the service's own database, and `steps` is a `new TransactionSteps(store)`. A repeat
gets the recorded answer:

<!-- snippet: proofs/langchain4j-host/src/main/java/dev/ryvn/kait/proofs/langchain4j/RecordedBookingTools.java#tool -->
```java
@Tool("Cancels a booking.")
public String cancel(@P(name = "booking", value = "The id of the booking.") String booking) throws SQLException, InterruptedException {
    var outcome = steps.step("cancel-" + booking, "cancel", booking, connection -> delete(connection, booking));
    return outcome.fold(done -> done.getValue(), notDone -> notDone.getForTheModel(), unknown -> unknown.getForTheModel());
}

private static String delete(Connection connection, String booking) throws SQLException, ToolException {
    try (var delete = connection.prepareStatement("DELETE FROM bookings WHERE id = ?")) {
        delete.setString(1, booking);
        if (delete.executeUpdate() == 0) throw new ToolException("cancel", "There is no booking " + booking + ".");
        return "Booking " + booking + " is cancelled.";
    }
}
```

Kait opens the transaction, hands you its connection and commits. When the commit fails it reads its record again before it says so. A `ToolException` takes everything back and leaves no record, so
the id can be cancelled once there is such a booking. The model is told "This was not done: There is no booking b1.".

The store is opened once, when the service starts. The test gives it the clock of the search. In production leave out the last
two arguments: `new JdbcExecutionStore(database, JdbcDialect.Sqlite)`.

<!-- snippet: proofs/langchain4j-host/src/test/java/dev/ryvn/kait/proofs/langchain4j/RecordedBookingTest.java#store -->
```java
var store = new JdbcExecutionStore(database, JdbcDialect.Sqlite, "kait_", process.getClock());
store.createSchemaBlocking();
```

| | Keep the row | Record it |
|---|---|---|
| Lines of the tool, 10 before | 20 | 12 |
| Kait in the service | no | `kait-store-jdbc` |
| The database | one more column | the tables of the store, made by `createSchemaBlocking()` at start-up |
| What it asks of you later | every other query has to leave cancelled bookings out | keep the records as long as the same request can come again; an id that is booked again needs another run id |

Here the first is the better one. The second is for a change that leaves nothing behind to look at. `RecordedBookingTest` in the
sample shows that it passes, and that the same search fails with `RecordedWrites` around the deletion.
[Record a write of your own code](record-a-write.md) has the rules of both.

## Keep it

With `keep(...)` the search writes what it found into a folder of your repository. Commit it with the repair:

```text
src/test/resources/kait/cancel-booking/
  histories/43e76b14.txt   the history above, played first in every run
  promises.txt             the rules and faults that were searched
```

When somebody deletes the row again, the test fails on that history before it searches anything. It also fails when a rule
or a fault is no longer searched. [Keep a found history as a test](verify.md#keep-a-found-history-as-a-test) has the rest, also
what happens where `CI` is set.

## A refund made twice

The same search shows you a refund that is paid twice, and how it comes to that. The desk is the one above. In place of the
cancellation it has a tool that pays a booking back, as a row in the desk's own database:

<!-- snippet: proofs/langchain4j-host/src/test/java/dev/ryvn/kait/proofs/langchain4j/RepeatingRefundTools.java#tool -->
```java
static final String TABLE = "CREATE TABLE refunds (booking TEXT NOT NULL, cents INTEGER NOT NULL)";

@Tool("Refunds a booking.")
public String refund(@P(name = "booking", value = "The id of the booking.") String booking) throws SQLException {
    try (var connection = database.getConnection();
         var refund = connection.prepareStatement("INSERT INTO refunds SELECT id, cents FROM bookings WHERE id = ?")) {
        refund.setString(1, booking);
        return refund.executeUpdate() == 1
            ? "Booking " + booking + " is refunded."
            : "There is no booking " + booking + ".";
    }
}
```

A guest who asks again is paid again, and is told the same as the first time. So no answer gives the second refund away, and
the test needs a rule of yours over the rows:

<!-- snippet: proofs/langchain4j-host/src/test/java/dev/ryvn/kait/proofs/langchain4j/DoubleRefundTest.java#test -->
```java
private DataSource database;

@Test
void aBookingIsNeverRefundedTwiceWhereverTheServiceStops() {
    VerifyEffects.of(process -> {
            database = process.kept(() -> newDatabase(RefundTools.TABLE));
            return BookingDesk.open(new ScriptedModel(), new RefundTools(process.stopping(database)));
        })
        .call("refund", desk -> desk.chat("Please refund my booking b1."))
        .invariant("a booking is refunded at most once", (process, desk) -> atMostOneRefund())
        .keep(Path.of("src/test/resources/kait/refund-booking")) // commit this folder
        .run();
}

private void atMostOneRefund() throws SQLException {
    assertTrue(refunds() <= 1, "there are " + refunds() + " refunds of b1");
}

private int refunds() throws SQLException {
    try (var connection = database.getConnection(); var statement = connection.createStatement();
         var rows = statement.executeQuery("SELECT COUNT(*) FROM refunds WHERE booking = 'b1'")) {
        rows.next();
        return rows.getInt(1);
    }
}
```

- `invariant(...)` is the rule. It runs at the end of each history. `atMostOneRefund` reads the rows over a connection of its
  own, which no stop touches.
- **Say "at most once".** When a commit never arrives, there is no refund, and the guest is told that it failed. A rule that
  wants exactly one refund breaks there, with the repaired tool too.
- `newDatabase(...)` makes a file as above, with the booking b1, its price in `cents`, and the table of the tool.

The test fails, and the report has two findings. The first is the failed commit that [Repair it](#repair-it) explains. Below
it stands the refund:

```text
Broken rule: a booking is refunded at most once. This is your rule. Replay it with .replay("stop-after@commit#1")
Found: The process stopped right after commit#1 (INSERT INTO refunds). There are 2 refunds of b1 [...]
Told at last: "refund" was told "Booking b1 is refunded.".
What the repeat of "refund" changed: commit#2 (INSERT INTO refunds: 1 row). Committed before the repeat too: INSERT
INTO refunds.
[...]
The history, stop-after@commit#1:
  1. The caller calls "refund".
  2. The database carries out commit#1 (INSERT INTO refunds).
  3. The process stops right after commit#1 [stop-after@commit#1].
  4. A new process starts.
  5. The caller calls "refund" again.
  6. The database carries out commit#2 (INSERT INTO refunds).
  7. "refund" returns "Booking b1 is refunded.".
```

**Repair it.** Make the booking the key of its refund. The database then takes no second row, and the tool answers from the
one that is there. The `catch` is the one of the cancellation, for the first finding:

<!-- snippet: proofs/langchain4j-host/src/main/java/dev/ryvn/kait/proofs/langchain4j/RefundTools.java#tool -->
```java
static final String TABLE = "CREATE TABLE refunds (booking TEXT PRIMARY KEY, cents INTEGER NOT NULL)";

@Tool("Refunds a booking.")
public String refund(@P(name = "booking", value = "The id of the booking.") String booking) throws SQLException {
    try (var connection = database.getConnection();
         var refund = connection.prepareStatement(
             "INSERT INTO refunds SELECT id, cents FROM bookings WHERE id = ? ON CONFLICT (booking) DO NOTHING")) {
        refund.setString(1, booking);
        return refund.executeUpdate() == 1 || isRefunded(booking)
            ? "Booking " + booking + " is refunded."
            : "There is no booking " + booking + ".";
    } catch (SQLException failure) {
        if (isRefunded(booking)) return "Booking " + booking + " is refunded.";
        throw failure;
    }
}

private boolean isRefunded(String booking) throws SQLException {
    try (var connection = database.getConnection();
         var look = connection.prepareStatement("SELECT 1 FROM refunds WHERE booking = ?")) {
        look.setString(1, booking);
        return look.executeQuery().next();
    }
}
```

A table that you have already gets a unique index on `booking`. Where a booking may be paid back in parts, the key is the id of
the request, which has to be the same when the request comes again. A key of the booking and the amount is not enough there: it
also refuses an intended second refund of the same amount.

**Keep it.** A run keeps the history that its report begins with. So the first run keeps the failed commit. Repair that and run
again: now the report begins with the refund, and that is kept too.

```text
src/test/resources/kait/refund-booking/
  histories/685bcc6e.txt   the commit that failed
  histories/1faf4a1c.txt   the refund made twice, the history above
  promises.txt             the rules and faults that were searched, with your rule
```

When the first tool comes back, the test fails before it searches anything. Every kept history is played, and the report names
each that breaks a rule. Here both do: the report begins with the refund made twice, and the failed commit stands below it under
"Also broken", with its rule, its file and the command that runs it alone.

## A stop inside a tool

By default LangChain4j gives the model the message of an exception that a tool threw, so that the model can react to it. The
stop of the search is such an exception. The model of the stopped service reads "The process stopped before a commit", and
`chat` returns that text as an answer.

The search does not take it for one. It knows that it stopped the process, so nobody was told that text, and the guest asks
the new process again. `StopInAToolTest` in the sample shows both: the text is returned, and the search passes.

## What it does not show

- The script asks for one cancellation, or one refund. What a real model asks for is not searched.
- Two requests at the same moment are not played.
- The desk has no chat memory. When yours keeps one in the database, give it the same `DataSource`: its commits are then
  points to stop at too. One that is only in memory is lost at a stop, as it is in production.
- Here the test hands the tools their `DataSource`. When Quarkus or Spring Boot opens the connections, see
  [a service on Quarkus or Spring Boot](quarkus-spring-boot.md). When the tools call `DriverManager` themselves, see
  [a service that calls DriverManager](verify.md#a-service-that-calls-drivermanager).
- A call to a payment provider or a mail is no commit. Wrap that call: [a write that leaves the database](verify.md#a-write-that-leaves-the-database).
- The first line of a pass names what was not played. [Stop a service at each commit](verify.md#stop-a-service-at-each-commit)
  explains it.
