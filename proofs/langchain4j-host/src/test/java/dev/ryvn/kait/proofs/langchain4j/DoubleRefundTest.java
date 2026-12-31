package dev.ryvn.kait.proofs.langchain4j;

import dev.ryvn.kait.test.VerifyEffects;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.function.Function;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A tool that pays money back: the search of the repaired one, and what it reports for the one that was written first. */
class DoubleRefundTest {
    @TempDir
    Path folder;

    // region test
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
    // endregion

    @Test
    void aGuestWhoAsksAgainAfterAStopIsRefundedTwice() {
        var report = reportOf(searchOf(RepeatingRefundTools.TABLE, RepeatingRefundTools::new)
            .invariant("a booking is refunded at most once", (process, desk) -> atMostOneRefund()));
        assertTrue(report.startsWith("verifyEffects found a counterexample. Broken rule: A commit that reports a failure misleads no caller."), report);
        assertTrue(report.contains("Broken rule: a booking is refunded at most once. This is your rule."), report);
        assertTrue(report.contains("There are 2 refunds of b1"), report);
        assertTrue(report.contains("Told at last: \"refund\" was told \"Booking b1 is refunded.\"."), report);
        assertTrue(report.contains(TWICE), report);
    }

    @Test
    void eachKeptHistoryFailsWhenTheFaultsComeBack() throws IOException {
        var kept = Path.of("src/test/resources/kait/refund-booking");
        var copy = Files.createDirectories(folder.resolve("refund-booking/histories")).getParent(); // a folder belongs to one test
        for (var file : List.of("promises.txt", "histories/1faf4a1c.txt", "histories/685bcc6e.txt")) Files.copy(kept.resolve(file), copy.resolve(file));
        var report = reportOf(searchOf(RepeatingRefundTools.TABLE, RepeatingRefundTools::new)
            .invariant("a booking is refunded at most once", (process, desk) -> atMostOneRefund())
            .keep(copy));
        assertTrue(report.lines().findFirst().orElseThrow().endsWith("This is your rule. Its history is in " + copy.resolve("histories/1faf4a1c.txt")), report);
        assertTrue(report.contains(TWICE), report);
        assertTrue(report.contains("Broken rule: A commit that reports a failure misleads no caller. This is a rule of Kait. Its history is in "
            + copy.resolve("histories/685bcc6e.txt")), report);
        assertTrue(report.contains("Played first: 2 kept histories, of which 2 break a rule. Nothing else was searched."), report);
    }

    @Test
    void aRefundThatNeverArrivedBreaksARuleThatWantsExactlyOne() {
        var report = reportOf(searchOf(RefundTools.TABLE, RefundTools::new)
            .invariant("a booking is refunded once", (process, desk) -> assertEquals(1, refunds())));
        assertTrue(report.contains("Broken rule: a booking is refunded once. This is your rule."), report);
        assertTrue(report.contains("arrived. Expected: <1> but was: <0>."), report);
        assertTrue(report.contains("The history, unsent@commit#1:"), report);
        assertTrue(report.contains("Told at last: \"refund\" was told \"The connection to the database broke during the commit.\"."), report);
    }

    private static final String TWICE = """
        The history, stop-after@commit#1:
          1. The caller calls "refund".
          2. The database carries out commit#1 (INSERT INTO refunds).
          3. The process stops right after commit#1 [stop-after@commit#1].
          4. A new process starts.
          5. The caller calls "refund" again.
          6. The database carries out commit#2 (INSERT INTO refunds).
          7. "refund" returns "Booking b1 is refunded.".
        """;

    private VerifyEffects<BookingDesk> searchOf(String table, Function<DataSource, Object> tools) {
        return VerifyEffects.of(process -> {
                database = process.kept(() -> newDatabase(table));
                return BookingDesk.open(new ScriptedModel(), tools.apply(process.stopping(database)));
            })
            .call("refund", desk -> desk.chat("Please refund my booking b1."));
    }

    private static String reportOf(VerifyEffects<BookingDesk> search) {
        return assertThrows(AssertionError.class, search::run).getMessage();
    }

    private DataSource newDatabase(String refunds) throws IOException, SQLException {
        var database = new SQLiteDataSource();
        database.setUrl("jdbc:sqlite:" + Files.createTempFile(folder, "refunds", ".db"));
        try (var connection = database.getConnection(); var statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE bookings (id TEXT PRIMARY KEY, cents INTEGER NOT NULL)");
            statement.executeUpdate("INSERT INTO bookings VALUES ('b1', 5000)");
            statement.executeUpdate(refunds);
        }
        return database;
    }
}
