package dev.ryvn.kait.store.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ryvn.kait.KaitConfigurationException;
import dev.ryvn.kait.ToolException;
import dev.ryvn.kait.WriteOutcome;
import dev.ryvn.kait.core.RecordedWrites;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;

/** A Java caller of {@link JdbcExecutionStore} and {@link TransactionSteps}: no coroutine, no serializer, checked exceptions as they are. */
class TransactionStepsJavaTest {
    @TempDir
    Path folder;

    private final SQLiteDataSource database = new SQLiteDataSource();
    private TransactionSteps steps;

    @BeforeEach
    void open() throws Exception {
        database.setUrl("jdbc:sqlite:" + folder.resolve("app.db"));
        var store = new JdbcExecutionStore(database, JdbcDialect.Sqlite);
        store.createSchemaBlocking();
        steps = new TransactionSteps(store);
        try (var connection = database.getConnection(); var statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE bookings (id TEXT PRIMARY KEY)");
            statement.executeUpdate("INSERT INTO bookings VALUES ('b1'), ('b2')");
        }
    }

    private static String delete(Connection connection, String booking) throws SQLException, ToolException {
        if (rowsDeleted(connection, booking) == 0) throw new ToolException("cancel", "There is no booking " + booking + ".");
        return booking + " is cancelled";
    }

    private static int rowsDeleted(Connection connection, String booking) throws SQLException {
        try (var delete = connection.prepareStatement("DELETE FROM bookings WHERE id = ?")) {
            delete.setString(1, booking);
            return delete.executeUpdate();
        }
    }

    private int bookings() throws SQLException {
        try (var connection = database.getConnection(); var statement = connection.createStatement()) {
            return statement.executeQuery("SELECT count(*) FROM bookings").getInt(1);
        }
    }

    private WriteOutcome<String> cancel(String booking) throws SQLException, InterruptedException {
        return steps.step("cancel-" + booking, "cancel", booking, connection -> delete(connection, booking));
    }

    private static <T> T done(WriteOutcome<T> outcome, boolean repeated) {
        if (!(outcome instanceof WriteOutcome.Done<T> done)) throw new AssertionError("not done: " + outcome);
        assertEquals(repeated, done.getRepeated());
        return done.getValue();
    }

    @Test
    void aChangeIsMadeOnceAndItsAnswerIsReadBack() throws Exception {
        assertEquals("b1 is cancelled", done(cancel("b1"), false));
        assertEquals("b1 is cancelled", done(cancel("b1"), true));
        assertEquals(1, bookings());
        assertInstanceOf(WriteOutcome.NotDone.class, steps.step("cancel-b1", "cancel", "another", connection -> delete(connection, "b2")));
        assertEquals(1, bookings());
    }

    @Test
    void aToolExceptionTakesTheChangeBackAndLeavesNoRecord() throws Exception {
        var refused = assertInstanceOf(WriteOutcome.NotDone.class, steps.step("cancel-b1", "cancel", "b1", connection -> {
            delete(connection, "b1");
            throw new ToolException("cancel", "The guest is here.");
        }));
        assertEquals("This was not done: The guest is here.", refused.getForTheModel());
        assertEquals(2, bookings());
        assertEquals("b1 is cancelled", done(cancel("b1"), false));
    }

    @Test
    void anSqlExceptionIsCaughtAsWhatItIsAndLeavesNothing() throws Exception {
        try {
            steps.step("cancel-b1", "cancel", "b1", connection -> {
                delete(connection, "b1");
                connection.createStatement().execute("DELETE FROM not_there");
                return "never";
            });
            throw new AssertionError("no exception came");
        } catch (SQLException failure) {
            assertTrue(failure.getMessage().contains("not_there"), failure.getMessage());
        }
        assertEquals(2, bookings());
        assertEquals("b1 is cancelled", done(cancel("b1"), false));
    }

    @Test
    void anAnswerOfAnotherClassIsNamedByItsClass() throws Exception {
        for (boolean repeated : new boolean[] {false, true}) {
            int rows = done(steps.step("rows", "cancel", "b1", Integer.class, connection -> rowsDeleted(connection, "b1")), repeated);
            int primitive = done(steps.step("primitive", "cancel", "b2", int.class, connection -> rowsDeleted(connection, "b2")), repeated);
            long big = done(steps.step("big", "count", "all", Long.class, connection -> 5_000_000_000L), repeated);
            boolean any = done(steps.step("any", "ask", "all", Boolean.class, connection -> true), repeated);
            assertEquals(1, rows);
            assertEquals(1, primitive);
            assertEquals(5_000_000_000L, big);
            assertTrue(any);
        }
    }

    @Test
    void anAnswerThatCannotBeKeptIsRefusedWithWhatToPass() throws Exception {
        var unknown = assertThrows(IllegalArgumentException.class, () ->
            steps.step("sum", "sum", "all", BigDecimal.class, connection -> BigDecimal.valueOf(rowsDeleted(connection, "b1"))));
        assertTrue(unknown.getMessage().startsWith("Answers of java.math.BigDecimal cannot be stored. Pass String.class, "), unknown.getMessage());
        var nothing = assertThrows(IllegalStateException.class, () -> steps.step("cancel-b1", "cancel", "b1", connection -> {
            delete(connection, "b1");
            return null;
        }));
        assertTrue(nothing.getMessage().startsWith("The change of step 'cancel' returned null, "), nothing.getMessage());
        assertEquals(2, bookings());
        assertEquals("b1 is cancelled", done(cancel("b1"), false));
    }

    /** What {@code @Transactional} does, by hand. */
    private int cancelInMine(String booking, boolean thenFails) throws SQLException, ToolException {
        try (var connection = database.getConnection()) {
            connection.setAutoCommit(false);
            try {
                var caller = Thread.currentThread();
                var outcome = steps.stepIn(connection, "cancel-" + booking, "cancel", booking, Integer.class, open -> {
                    assertEquals(caller, Thread.currentThread());
                    return rowsDeleted(open, booking);
                });
                if (thenFails) throw new SQLException("a later statement failed");
                connection.commit();
                return ((WriteOutcome.Done<Integer>) outcome).getValue();
            } catch (SQLException | ToolException | RuntimeException failure) {
                connection.rollback();
                throw failure;
            }
        }
    }

    @Test
    void aChangeInTheCallersTransactionIsStoredByItsCommitOrNotAtAll() throws Exception {
        assertThrows(SQLException.class, () -> cancelInMine("b1", true));
        assertEquals(2, bookings());
        assertEquals(1, cancelInMine("b1", false));
        assertEquals(1, cancelInMine("b1", false));
        assertEquals(1, bookings());
    }

    @Test
    void aToolExceptionPassesTheCallersTransactionSoThatItIsRolledBack() throws Exception {
        try (var connection = database.getConnection()) {
            connection.setAutoCommit(false);
            var refused = assertThrows(ToolException.class, () -> steps.stepIn(connection, "cancel-b9", "cancel", "b9", open -> delete(open, "b9")));
            assertEquals("KAIT-E104: There is no booking b9.", refused.getMessage());
            connection.rollback();
        }
        try (var connection = database.getConnection()) {
            var autoCommit = assertThrows(
                KaitConfigurationException.class, () -> steps.stepIn(connection, "cancel-b1", "cancel", "b1", open -> delete(open, "b1")));
            assertEquals("KAIT-E257", autoCommit.getCode());
        }
        assertEquals(2, bookings());
    }

    @Test
    void aStepUnderTheRunIdOfTheScopeAroundItIsRefusedAndSaysSo() throws Exception {
        var store = new JdbcExecutionStore(database, JdbcDialect.Sqlite);
        var writes = new RecordedWrites(store);
        var inScope = new TransactionSteps(store);
        List<WriteOutcome<String>> outcomes = new ArrayList<>();
        writes.runScope("cancel-b1", scope -> outcomes.add(inScope.step("cancel-b1", "cancel", "b1", open -> delete(open, "b1"))));
        writes.runScope("cancel-b1", scope -> {
            try (var connection = database.getConnection()) {
                connection.setAutoCommit(false);
                outcomes.add(inScope.stepIn(connection, "cancel-b1", "cancel", "b1", open -> delete(open, "b1")));
                connection.rollback();
            }
            return null;
        });
        for (var outcome : outcomes) {
            var refused = assertInstanceOf(WriteOutcome.NotDone.class, outcome);
            assertTrue(refused.getReason().startsWith("Run 'cancel-b1' is open around this call"), refused.getReason());
        }
        assertEquals(2, outcomes.size());
        assertEquals(2, bookings());
        assertEquals("b1 is cancelled", writes.runScope("order-1", scope -> done(cancel("b1"), false)));
        assertEquals("b1 is cancelled", done(cancel("b1"), true));
    }

    @Test
    void anInterruptedCallerFindsOutWithTheNextCall() throws Exception {
        var caller = Thread.currentThread();
        assertThrows(InterruptedException.class, () -> steps.step("cancel-b1", "cancel", "b1", connection -> {
            caller.interrupt();
            return delete(connection, "b1");
        }));
        assertFalse(Thread.interrupted());
        assertEquals("b1 is cancelled", ((WriteOutcome.Done<String>) cancel("b1")).getValue());
        assertEquals(1, bookings());
    }

    @Test
    void aStoreOpensWithTheArgumentsItNeeds() throws Exception {
        for (var store : new JdbcExecutionStore[] {
            new JdbcExecutionStore(database, JdbcDialect.Sqlite, "other_"),
            new JdbcExecutionStore(database, JdbcDialect.Sqlite, "timed_", Clock.systemUTC()),
        }) {
            store.createSchemaBlocking();
            store.createSchemaBlocking();
            assertEquals("made", done(new TransactionSteps(store).step("r1", "make", "it", connection -> "made"), false));
        }
        database.setUrl("jdbc:sqlite:" + folder.resolve("no-folder/app.db"));
        assertThrows(SQLException.class, new JdbcExecutionStore(database, JdbcDialect.Sqlite)::createSchemaBlocking);
    }
}
