package dev.ryvn.kait.proofs.langchain4j;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import java.sql.SQLException;
import javax.sql.DataSource;

/** The refund as it was first written, kept so that the finding stays shown: a request that comes again pays again. */
class RepeatingRefundTools {
    private final DataSource database;

    RepeatingRefundTools(DataSource database) {
        this.database = database;
    }

    // region tool
    static final String TABLE = "CREATE TABLE refunds (booking TEXT NOT NULL, cents INTEGER NOT NULL)";

    @Tool("Refunds a booking.")
    public String refund(@P(name = "booking", value = "The id of the booking.") String booking) throws SQLException {
        try (var connection = database.getConnection();
             var refund = connection.prepareStatement("INSERT INTO refunds SELECT id, cents FROM bookings WHERE id = ?")) {
            refund.setString(1, booking);
            return refund.executeUpdate() == 1
                ? "Booking " + booking + " is refunded."
                : "There is no booking " + booking + ".";
        }
    }
    // endregion
}
