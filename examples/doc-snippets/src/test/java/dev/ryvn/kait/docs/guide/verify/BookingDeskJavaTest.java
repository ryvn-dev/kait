package dev.ryvn.kait.docs.guide.verify;

import dev.ryvn.kait.test.VerifyEffects;
import java.io.File;
import java.io.IOException;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.sqlite.SQLiteDataSource;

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
