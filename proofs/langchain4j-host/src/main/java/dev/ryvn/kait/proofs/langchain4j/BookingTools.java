package dev.ryvn.kait.proofs.langchain4j;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import java.sql.SQLException;
import javax.sql.DataSource;

/** What the model can do at the desk. */
public class BookingTools {
    private final DataSource database;

    public BookingTools(DataSource database) {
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
