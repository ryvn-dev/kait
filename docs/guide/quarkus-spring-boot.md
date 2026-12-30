# Test a service on Quarkus or Spring Boot

Kait works with a service on Quarkus or on Spring Boot. The test stops the service at each commit of its database, starts it
again, and reports when a caller is then told something else than without a stop. The service keeps its framework and its
code, and Kait is only in the test. It is experimental.

A framework opens the connections of your service itself, so the test has no `DataSource` to wrap. It names
`dev.ryvn.kait.test.StoppingDriver` as the JDBC driver instead. That driver passes the URL on to the driver of your database,
so the URL stays as it is. What the search does is on the page about
[stopping a service at each commit](verify.md#stop-a-service-at-each-commit).

| | Quarkus | Spring Boot |
|---|---|---|
| What names the driver | [a property of the tests](#your-service-on-quarkus) | [one argument of the start](#your-service-on-spring-boot) |
| A new process is | a new bean and new connections; Quarkus runs on | a new application context |
| The pool | off, with a high limit | may stay on |

The service in the examples cancels a booking. It deletes the row, and then answers. This one is on Spring:

<!-- snippet: examples/doc-snippets/src/test/java/dev/ryvn/kait/docs/guide/frameworks/BookingDesk.java#desk -->
```java
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

class BookingDesk {
    private final JdbcTemplate database;

    BookingDesk(JdbcTemplate database) {
        this.database = database;
    }

    @Transactional
    public String cancel(String id) {
        int cancelled = database.update("DELETE FROM bookings WHERE id = ?", id);
        return cancelled == 1 ? "Booking " + id + " is cancelled." : "There is no booking " + id + ".";
    }
}
```

The test needs `kait-test`, in the scope of the tests, and nothing else of Kait.

## Your service on Spring Boot

The test starts the application itself, without `@SpringBootTest`:

<!-- snippet: examples/doc-snippets/src/test/java/dev/ryvn/kait/docs/guide/frameworks/BookingDeskTest.java#test+end -->
```java
import dev.ryvn.kait.test.HostProcess;
import dev.ryvn.kait.test.VerifyEffects;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;

class BookingDeskTest {
    private ConfigurableApplicationContext context;

    @Test
    void aGuestWhoCancelsIsToldSoWhereverTheDeskStops() {
        VerifyEffects.of(this::start).call("cancel", desk -> desk.cancel("b1")).run();
    }

    /** A new process: the context of the last one is closed, and the application starts again on the same database. */
    BookingDesk start(HostProcess process) {
        if (context != null) context.close();
        context = open();
        process.kept(this::booked);
        return context.getBean(BookingDesk.class);
    }

    /** The rows that each history begins with. */
    String booked() throws SQLException {
        try (var connection = context.getBean(DataSource.class).getConnection(); var statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS bookings (id VARCHAR(20) PRIMARY KEY, status VARCHAR(20) NOT NULL)");
            statement.executeUpdate("DELETE FROM bookings");
            statement.executeUpdate("INSERT INTO bookings (id, status) VALUES ('b1', 'booked')");
        }
        return "booked";
    }

}
```

`open()` is one more method of this class. It starts your application, here `DeskApplication`, and names the driver for this
start only:

<!-- illustrative: Spring Boot is no dependency of this build; the test in the repository opens a context of the Spring Framework with the same argument. -->
```java
ConfigurableApplicationContext open() {
    return SpringApplication.run(DeskApplication.class,
        "--spring.datasource.driver-class-name=dev.ryvn.kait.test.StoppingDriver");
}
```

- **A restart is a new context.** The block closes the context of the last process and starts the application again, so its
  beans are new. Static fields stay.
- **The pool** may stay on when the context makes it: each context then has a new one.
- **Each history starts the application** once, and once more after each stop. A search takes that many starts.
- **What fills the database at the start** commits too, and each of these commits is a point to stop at. When your
  application has a setting such as `spring.sql.init.mode=always`, set it to `never` for this test, and fill the database in
  `kept`.

**The version of the coroutines.** Spring Boot manages the version of kotlinx-coroutines. `kait-test` needs the one that the
POM of `kait-api` names, or a newer one. When Spring Boot sets an older one, name the version yourself, in Maven:

```xml
<properties>
    <kotlin-coroutines.version>1.11.0</kotlin-coroutines.version>
</properties>
```

or in Gradle with the plugin `io.spring.dependency-management`:

```groovy
ext['kotlin-coroutines.version'] = '1.11.0'
```

## Your service on Quarkus

Three lines in the configuration of the tests, `src/test/resources/application.properties`, name the driver, turn the pool
off and raise its limit:

```properties
quarkus.datasource.jdbc.driver=dev.ryvn.kait.test.StoppingDriver
quarkus.datasource.jdbc.pooling-enabled=false
quarkus.datasource.jdbc.max-size=1000
```

The pool is off because Quarkus keeps running: a pool would hand the connection of a stopped process to the next one. With the
pool off, Quarkus opens a connection for each use and closes it after, and `max-size` is only the number of connections that
may be in use at once. The third line raises it because that count lives as long as Quarkus does. An extension may run a
statement of its own on each new connection. A stop that is played at that statement leaves the place of that connection
counted as in use, although the connection is closed. After enough such stops no place is left, and a call fails with
`Unable to acquire JDBC Connection`. Set the limit well above the number of histories that a pass reports.

The test is the one above with another `start`, which says what a new process is here:

<!-- illustrative: Quarkus is no dependency of this build. -->
```java
@QuarkusTest
class BookingDeskTest {
    @Inject
    BookingDesk desk;

    @Inject
    DataSource database;

    @Test
    void aGuestWhoCancelsIsToldSoWhereverTheDeskStops() {
        VerifyEffects.of(this::start).call("cancel", desk -> desk.cancel("b1")).run();
    }

    /** Quarkus runs on. A new process has a new bean and new connections. */
    BookingDesk start(HostProcess process) {
        Arc.container().instance(BookingDesk.class).destroy();
        process.kept(this::booked);
        return desk;
    }

    // booked() is the one above, on the injected `database`.
}
```

- **A restart is what you destroy.** Quarkus itself is not started again. Destroy each bean that keeps something in memory,
  here the desk. What you leave out outlives every stop, and so do static fields, caches and threads: the search does not find
  what only a real restart loses.
- **Returning the injected proxy is right.** The search looks at the bean behind it, and says so when it is still the same one.

## Put every row back

On both frameworks the database lives longer than one history. `kept` is called once for each history, so put the rows back
there, with every column, and delete what an earlier history added. An insert that skips a row that is there leaves the booking
cancelled for all later histories. When a commit then changes another number of rows, the search stops and shows both runs:
[each history has to begin with the same rows](verify.md#stop-a-service-at-each-commit).

A service that only adds rows does the same in both runs, also when the rows of the last history are still there. When its
answers differ, a pass shows them after `Two runs without a fault got different answers`. Read that line. An id or a time is
fine there.

## Find it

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

The booking was cancelled, the answer was lost, and the guest who asks again is told that there is no booking.

## Repair it

Keep the row, and store what was done in it. A repeat finds the row and gives the first answer, and the test passes:

<!-- snippet: examples/doc-snippets/src/test/java/dev/ryvn/kait/docs/guide/frameworks/BookingDesk.java#repair -->
```java
@Transactional
public String cancel(String id) {
    int cancelled = database.update("UPDATE bookings SET status = 'cancelled' WHERE id = ?", id);
    return cancelled == 1 ? "Booking " + id + " is cancelled." : "There is no booking " + id + ".";
}
```

[What to do](verify.md#stop-a-service-at-each-commit) has the other cases, and [keep](verify.md#keep-a-found-history-as-a-test)
makes the history a file that every later run plays first.

## When it cannot search

| The message says | On a framework it means |
|---|---|
| the service uses a connection that a pool opened before this search began | Quarkus: the pool is on. Spring Boot: the context was started outside the block. |
| there is nothing to stop at | The configuration of the test does not name the driver. |
| the database that `stopping(...)` gave saw no commit | The driver is named, and the calls changed nothing. Let one of them change a row. |
| the service does not start again after a stop | Quarkus: the same bean is behind the proxy; destroy it in the block. Spring Boot: the block returned the bean of the old context. |
| a commit did not do the same in two runs without a fault | The rows of the last history are still there. Put every row back in `kept`. |
| the scenario does not go the same way each time | Look for rows that an earlier history left, or for an answer with a time in it. |
| the service could not get a connection to its database, so its pool ran out | Quarkus: raise `quarkus.datasource.jdbc.max-size` in the configuration of the tests, as [above](#your-service-on-quarkus). Spring Boot: each context has its own pool, so look for a context of an earlier process that is still open. |

## What the repository tests

The build of Kait has neither Quarkus nor Spring Boot in it. The first two Java examples and the repair compile and run there,
on the Spring Framework, with the driver named by the same argument. For Quarkus the tests play its part: a framework that
keeps running and opens each connection with the driver of its configuration, and a proxy with a new bean behind it. The
blocks with `SpringApplication.run`, with `@QuarkusTest`, and the settings are not compiled there.
