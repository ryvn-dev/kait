package dev.ryvn.kait.proofs.langchain4j;

import dev.ryvn.kait.test.VerifyEffects;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;

// region test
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
// endregion
