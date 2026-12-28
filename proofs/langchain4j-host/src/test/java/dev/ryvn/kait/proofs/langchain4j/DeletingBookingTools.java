package dev.ryvn.kait.proofs.langchain4j;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import java.sql.SQLException;
import javax.sql.DataSource;

/** The tools as they were first written, kept so that the finding stays shown: a cancelled booking loses its row. */
class DeletingBookingTools {
    private final DataSource database;

    DeletingBookingTools(DataSource database) {
        this.database = database;
    }

    // region tool
    @Tool("Cancels a booking.")
    public String cancel(@P(name = "booking", value = "The id of the booking.") String booking) throws SQLException {
        try (var connection = database.getConnection();
             var delete = connection.prepareStatement("DELETE FROM bookings WHERE id = ?")) {
            delete.setString(1, booking);
            return delete.executeUpdate() == 1
                ? "Booking " + booking + " is cancelled."
                : "There is no booking " + booking + ".";
        }
    }
    // endregion
}
