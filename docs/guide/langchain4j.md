# Search a service on LangChain4j

Kait works with a service on LangChain4j. The test stops the service at each commit of its database, starts it again, and
reports when a caller is then told something else than without a stop. The service keeps its framework and its code, and Kait
is only in the test. It is experimental.

The sample is a booking desk in Java on LangChain4j 1.25.1, with one tool that writes. It is ours, and written to have the
mistake that this page finds. It has three steps: find it, repair it, keep it. All of it is in
[`proofs/langchain4j-host`](../../proofs/langchain4j-host/README.md), and runs without a key and without a network.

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
        var reply = last instanceof ToolExecutionResultMessage result
            ? AiMessage.from(result.text())
            : AiMessage.from(ToolExecutionRequest.builder().id("1").name("cancel").arguments("{\"booking\": \"b1\"}").build());
        return ChatResponse.builder().aiMessage(reply).build();
    }
}
```

The test fails, and the report says what a guest goes through:

```text
verifyEffects found a counterexample. Broken rule: A stop changes nothing that a caller is told. [...]
Found: The process stopped right after commit#1. After that "cancel" was told "There is no booking b1.". Without a stop it
is told "Booking b1 is cancelled.".
[...]
The history, stop-after@commit#1:
  1. The caller calls "cancel".
  2. The database carries out commit#1.
  3. The process stops right after commit#1 [stop-after@commit#1].
  4. A new process starts.
  5. The caller calls "cancel" again.
  6. The database carries out commit#2.
  7. "cancel" returns "There is no booking b1.".
```

The booking was cancelled, and the guest who asks again hears that there never was one.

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
    }
}
```

**Delete the row and record it.** When the row has to go, store a record of the cancellation by the same commit. The tables of
a `JdbcExecutionStore` are in the service's own database, and a repeat gets the recorded answer:

<!-- snippet: proofs/langchain4j-host/src/main/java/dev/ryvn/kait/proofs/langchain4j/RecordedBookingTools.java#tool -->
```java
@Tool("Cancels a booking.")
public String cancel(@P(name = "booking", value = "The id of the booking.") String booking) throws SQLException {
    try (var connection = database.getConnection()) {
        connection.setAutoCommit(false);
        try {
            var outcome = TransactionStepKt.transactionStepIn(
                store, connection, "cancel-" + booking, "cancel", booking,
                BuiltinSerializersKt.serializer(StringCompanionObject.INSTANCE),
                open -> delete(open, booking));
            connection.commit();
            if (outcome instanceof WriteOutcome.Done<String> done) return done.getValue();
            if (outcome instanceof WriteOutcome.NotDone notDone) return notDone.getForTheModel();
            return ((WriteOutcome.Unknown) outcome).getForTheModel();
        } catch (NoSuchElementException noBooking) {
            connection.rollback(); // and no record, so the id can be cancelled once there is such a booking
            return noBooking.getMessage();
        } catch (Exception failure) {
            connection.rollback();
            throw failure;
        }
    }
}

private static String delete(Connection connection, String booking) {
    try (var delete = connection.prepareStatement("DELETE FROM bookings WHERE id = ?")) {
        delete.setString(1, booking);
        if (delete.executeUpdate() == 0) throw new NoSuchElementException("There is no booking " + booking + ".");
        return "Booking " + booking + " is cancelled.";
    } catch (SQLException failure) {
        throw new IllegalStateException(failure); // a lambda for Kotlin may not throw a checked exception
    }
}
```

`createSchema()` is a suspending function of Kotlin, so Java opens the store like this, once at start-up. In production the clock is `null`:

<!-- snippet: proofs/langchain4j-host/src/test/java/dev/ryvn/kait/proofs/langchain4j/RecordedBookingTest.java#store -->
```java
var store = new JdbcExecutionStore(database, JdbcDialect.Sqlite, "kait_", process.getClock(), Dispatchers.getIO());
BuildersKt.runBlocking(EmptyCoroutineContext.INSTANCE, (scope, next) -> store.createSchema(next));
```

| | Keep the row | Record it |
|---|---|---|
| Lines of the tool, 10 before | 10 | 31 |
| Kait in the service | no | `kait-store-jdbc` |
| The database | one more column | the tables of the store, made by `createSchema()` at start-up |
| What it asks of you later | every other query has to leave cancelled bookings out | keep the records as long as the same request can come again; an id that is booked again needs another run id |

Here the first is the better one. The second is for a change that leaves nothing behind to look at.

`RecordedWrites` is for a write to another system, such as a payment. Around this deletion it has a commit of its own, and
after a stop between the two the desk can only say that the outcome is not known, so the search fails. See
[a change in your own database](record-a-write.md#a-change-in-your-own-database).

## Keep it

With `keep(...)` the search writes what it found into a folder of your repository. Commit it with the repair:

```text
src/test/resources/kait/cancel-booking/
  histories/a6be24b3.txt   the history above, played first in every run
  promises.txt             the rules and faults that were searched
```

When somebody deletes the row again, the test fails on that history before it searches anything. It also fails when a rule
or a fault is no longer searched. [Keep a found history as a test](verify.md#keep-a-found-history-as-a-test) has the rest, also
what happens where `CI` is set.

## A stop inside a tool

By default LangChain4j gives the model the message of an exception that a tool threw, so that the model can react to it. The
stop of the search is such an exception. The model of the stopped service reads "The process stopped before a commit", and
`chat` returns that text as an answer.

The search does not take it for one. It knows that it stopped the process, so nobody was told that text, and the guest asks
the new process again. `StopInAToolTest` in the sample shows both: the text is returned, and the search passes.

## What it does not show

- The script asks for one cancellation. What a real model asks for is not searched.
- The desk has no chat memory. When yours keeps one in the database, give it the same `DataSource`: its commits are then
  points to stop at too. One that is only in memory is lost at a stop, as it is in production.
- A payment or a mail is no commit. Wrap that call: [a write that leaves the database](verify.md#a-write-that-leaves-the-database).
- The first line of a pass names what was not played. [Stop a service at each commit](verify.md#stop-a-service-at-each-commit)
  explains it.
