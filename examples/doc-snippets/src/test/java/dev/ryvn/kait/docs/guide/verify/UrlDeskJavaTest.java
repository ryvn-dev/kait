package dev.ryvn.kait.docs.guide.verify;

import dev.ryvn.kait.test.StoppingDriver;
import dev.ryvn.kait.test.VerifyEffects;
import java.io.File;
import java.io.IOException;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Collections;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UrlDeskJavaTest {
    // region java
    @Test
    void aGuestWhoCancelsIsToldSoWhereverTheDeskStops() throws Exception {
        try (var drivers = StoppingDriver.replaceDrivers()) {
            VerifyEffects.of(process -> new UrlDesk(process.kept(() -> newDatabase())))
                .call("cancel", desk -> desk.cancel("b1"))
                .run();
        }
    }
    // endregion

    /** The other form that the page names: the drivers are replaced for each test of the class. */
    @Nested
    class InAField {
        private final AutoCloseable drivers = StoppingDriver.replaceDrivers();

        @AfterEach
        void putTheDriversBack() throws Exception {
            drivers.close();
        }

        @Test
        void aDeskThatDeletesTheBookingIsFound() {
            var search = VerifyEffects.of(process -> new UrlDesk(process.kept(() -> newDatabase()), "DELETE FROM bookings WHERE id = ?"))
                .call("cancel", desk -> desk.cancel("b1"));
            var report = assertThrows(AssertionError.class, search::run).getMessage();
            assertTrue(report.contains("Found: The process stopped right after commit#1 (DELETE FROM bookings)."), report);
        }

        @Test
        void theNextTestReplacesThemAgain() {
            var registered = Collections.list(DriverManager.getDrivers());
            assertEquals(1, registered.size());
            assertInstanceOf(StoppingDriver.class, registered.get(0));
        }
    }

    private static String newDatabase() throws IOException, SQLException {
        var file = File.createTempFile("desk", ".db");
        file.deleteOnExit();
        var url = "jdbc:sqlite:" + file;
        try (var connection = DriverManager.getConnection(url); var statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE bookings (id TEXT PRIMARY KEY, status TEXT NOT NULL)");
            statement.executeUpdate("INSERT INTO bookings VALUES ('b1', 'booked')");
        }
        return url;
    }
}
