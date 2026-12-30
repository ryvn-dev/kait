package dev.ryvn.kait.proofs.langchain4j;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import java.sql.SQLException;
import javax.sql.DataSource;

/**
 * The tool that pays a booking back. The booking is the key of its refund, so a request that comes again finds the first row and
 * adds none. And as in {@link BookingTools}, the tool looks at the row before it says that a commit failed.
 */
public class RefundTools {
    private final DataSource database;

    public RefundTools(DataSource database) {
        this.database = database;
    }

    // region tool
    static final String TABLE = "CREATE TABLE refunds (booking TEXT PRIMARY KEY, cents INTEGER NOT NULL)";

    @Tool("Refunds a booking.")
    public String refund(@P(name = "booking", value = "The id of the booking.") String booking) throws SQLException {
        try (var connection = database.getConnection();
             var refund = connection.prepareStatement(
                 "INSERT INTO refunds SELECT id, cents FROM bookings WHERE id = ? ON CONFLICT (booking) DO NOTHING")) {
            refund.setString(1, booking);
            return refund.executeUpdate() == 1 || isRefunded(booking)
                ? "Booking " + booking + " is refunded."
                : "There is no booking " + booking + ".";
        } catch (SQLException failure) {
            if (isRefunded(booking)) return "Booking " + booking + " is refunded.";
            throw failure;
        }
    }

    private boolean isRefunded(String booking) throws SQLException {
        try (var connection = database.getConnection();
             var look = connection.prepareStatement("SELECT 1 FROM refunds WHERE booking = ?")) {
            look.setString(1, booking);
            return look.executeQuery().next();
        }
    }
    // endregion
}
