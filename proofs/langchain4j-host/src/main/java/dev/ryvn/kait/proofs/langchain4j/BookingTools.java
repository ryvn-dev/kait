package dev.ryvn.kait.proofs.langchain4j;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import java.sql.SQLException;
import javax.sql.DataSource;

/**
 * What the model can do at the desk. A cancelled booking keeps its row, so a request that comes again gets the first answer. And
 * a commit that failed may have been carried out: the tool looks at the row before it lets the exception out to the model.
 */
public class BookingTools {
    private final DataSource database;

    public BookingTools(DataSource database) {
        this.database = database;
    }

    // region tool
    @Tool("Cancels a booking.")
    public String cancel(@P(name = "booking", value = "The id of the booking.") String booking) throws SQLException {
        try (var connection = database.getConnection();
             var cancel = connection.prepareStatement("UPDATE bookings SET status = 'cancelled' WHERE id = ?")) {
            cancel.setString(1, booking);
            return cancel.executeUpdate() == 1
                ? "Booking " + booking + " is cancelled."
                : "There is no booking " + booking + ".";
        } catch (SQLException failure) {
            if (isCancelled(booking)) return "Booking " + booking + " is cancelled.";
            throw failure;
        }
    }

    private boolean isCancelled(String booking) throws SQLException {
        try (var connection = database.getConnection();
             var look = connection.prepareStatement("SELECT 1 FROM bookings WHERE id = ? AND status = 'cancelled'")) {
            look.setString(1, booking);
            return look.executeQuery().next();
        }
    }
    // endregion
}
