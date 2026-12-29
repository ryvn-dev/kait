package dev.ryvn.kait.docs.guide.frameworks;

import dev.ryvn.kait.test.HostProcess;
import dev.ryvn.kait.test.VerifyEffects;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;

// region test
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
    // endregion

    private final Path file = newFile();
    boolean repaired = true;
    String driver = "dev.ryvn.kait.test.StoppingDriver";

    ConfigurableApplicationContext open() {
        return DeskApplication.run(
            "--spring.datasource.driver-class-name=" + driver,
            "--spring.datasource.url=jdbc:sqlite:" + file,
            "--" + DeskApplication.REPAIRED + "=" + repaired);
    }

    private static Path newFile() {
        try {
            var file = Files.createTempFile("desk", ".db");
            file.toFile().deleteOnExit();
            return file;
        } catch (IOException failure) {
            throw new IllegalStateException(failure);
        }
    }
// region end
}
// endregion
