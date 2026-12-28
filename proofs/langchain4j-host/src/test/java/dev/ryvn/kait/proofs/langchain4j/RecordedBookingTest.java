package dev.ryvn.kait.proofs.langchain4j;

import dev.ryvn.kait.store.jdbc.JdbcDialect;
import dev.ryvn.kait.store.jdbc.JdbcExecutionStore;
import dev.ryvn.kait.test.VerifyEffects;
import java.nio.file.Path;
import java.util.function.BiFunction;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The search of {@link BookingDeskTest} for the tools that keep a record. */
class RecordedBookingTest {
    @TempDir
    Path folder;

    @Test
    void aGuestWhoCancelsIsToldSoWhereverTheServiceStops() {
        search((database, store) -> new RecordedBookingTools(store)).run();
    }

    @Test
    void aRecordInACommitOfItsOwnLeavesTheOutcomeUnknown() {
        var report = assertThrows(AssertionError.class, search(SeparatelyRecordedBookingTools::new)::run).getMessage();
        assertTrue(report.contains("Broken rule: A stop changes nothing that a caller is told."), report);
        assertTrue(report.contains("It is not known whether this was done"), report);
    }

    @Test
    void aBookingThatWasMissingCanBeCancelledOnceItIsThere() throws Exception {
        var database = BookingDeskTest.newDatabase(folder);
        var store = new JdbcExecutionStore(database, JdbcDialect.Sqlite);
        store.createSchemaBlocking();
        var tools = new RecordedBookingTools(store);
        assertEquals("This was not done: There is no booking b2.", tools.cancel("b2"));
        try (var connection = database.getConnection(); var statement = connection.createStatement()) {
            statement.executeUpdate("INSERT INTO bookings VALUES ('b2', 'Ben', 'booked')");
        }
        assertEquals("Booking b2 is cancelled.", tools.cancel("b2"));
        assertEquals("Booking b2 is cancelled.", tools.cancel("b2"));
    }

    private VerifyEffects<BookingDesk> search(BiFunction<DataSource, JdbcExecutionStore, Object> tools) {
        return VerifyEffects.of(process -> {
                DataSource database = process.stopping(process.kept(() -> BookingDeskTest.newDatabase(folder)));
                // region store
                var store = new JdbcExecutionStore(database, JdbcDialect.Sqlite, "kait_", process.getClock());
                store.createSchemaBlocking();
                // endregion
                return BookingDesk.open(new ScriptedModel(), tools.apply(database, store));
            })
            .call("cancel", desk -> desk.chat("Please cancel my booking b1."));
    }
}
