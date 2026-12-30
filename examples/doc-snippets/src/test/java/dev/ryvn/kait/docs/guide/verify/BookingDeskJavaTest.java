package dev.ryvn.kait.docs.guide.verify;

import dev.ryvn.kait.test.VerifyEffects;
import java.io.File;
import java.io.IOException;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.sqlite.SQLiteDataSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BookingDeskJavaTest {
    // region java
    @Test
    void aGuestWhoCancelsIsToldSoWhereverTheDeskStops() {
        VerifyEffects.of(process -> new BookingDesk(process.stopping(process.kept(() -> newDatabase()))))
            .call("cancel", desk -> desk.cancel("b1"))
            .call("look", desk -> desk.status("b1"))
            .run();
    }
    // endregion

    private DataSource database;

    // region rows
    @Test
    void aBookingNeverHasTwoRowsWhereverTheDeskStops() {
        VerifyEffects.of(process -> new BookingDesk(process.stopping(database = process.kept(() -> newDatabase()))))
            .call("cancel", desk -> desk.cancel("b1"))
            .invariant("a booking has at most one row", (process, desk) -> {
                try (var connection = database.getConnection(); var statement = connection.createStatement();
                        var rows = statement.executeQuery("SELECT COUNT(*) FROM bookings WHERE id = 'b1'")) {
                    rows.next();
                    assertTrue(rows.getInt(1) <= 1, "there are " + rows.getInt(1) + " rows of b1");
                }
            })
            .run();
    }
    // endregion

    /** The page's rule says at most one row, the form for an insert. This desk only updates, so its row must also stay. */
    @Test
    void theBookingIsStillThereWhereverTheDeskStops() {
        VerifyEffects.of(process -> new BookingDesk(process.stopping(database = process.kept(() -> newDatabase()))))
            .call("cancel", desk -> desk.cancel("b1"))
            .invariant("the booking is still there", (process, desk) -> {
                try (var connection = database.getConnection(); var statement = connection.createStatement();
                        var rows = statement.executeQuery("SELECT COUNT(*) FROM bookings WHERE id = 'b1'")) {
                    rows.next();
                    assertEquals(1, rows.getInt(1));
                }
            })
            .run();
    }

    // region void
    record SilentDesk(DataSource database) {
        void cancel(String id) throws SQLException {
            try (var connection = database.getConnection();
                    var update = connection.prepareStatement("UPDATE bookings SET status = 'cancelled' WHERE id = ?")) {
                update.setString(1, id);
                update.executeUpdate();
            }
        }
    }

    @Test
    void aCallOfAVoidMethodReturnsWhatTheCallerIsTold() {
        VerifyEffects.of(process -> new SilentDesk(process.stopping(process.kept(() -> newDatabase()))))
            .call("cancel", desk -> {
                desk.cancel("b1");
                return "cancelled";
            })
            .run();
    }
    // endregion

    private static DataSource newDatabase() throws IOException, SQLException {
        var file = File.createTempFile("desk", ".db");
        file.deleteOnExit();
        var database = new SQLiteDataSource();
        database.setUrl("jdbc:sqlite:" + file);
        try (var connection = database.getConnection(); var statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE bookings (id TEXT PRIMARY KEY, status TEXT NOT NULL)");
            statement.executeUpdate("INSERT INTO bookings VALUES ('b1', 'booked')");
        }
        return database;
    }
}
