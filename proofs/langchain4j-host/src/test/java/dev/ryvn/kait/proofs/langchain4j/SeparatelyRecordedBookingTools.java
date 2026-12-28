package dev.ryvn.kait.proofs.langchain4j;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.ryvn.kait.ExecutionStore;
import dev.ryvn.kait.ToolException;
import dev.ryvn.kait.WriteOutcome;
import dev.ryvn.kait.core.RecordedWrites;
import java.sql.SQLException;
import javax.sql.DataSource;

/**
 * The deleting tool with {@link RecordedWrites} around it. The row and the record are two commits, so after a stop between them
 * nobody can say that a booking which is still there was not about to be deleted: the answer stays "not known".
 */
class SeparatelyRecordedBookingTools {
    private final DataSource database;
    private final RecordedWrites writes;

    SeparatelyRecordedBookingTools(DataSource database, ExecutionStore store) {
        this.database = database;
        this.writes = new RecordedWrites(store);
    }

    @Tool("Cancels a booking.")
    public String cancel(@P(name = "booking", value = "The id of the booking.") String booking) throws InterruptedException {
        WriteOutcome<String> outcome = writes.write(
            "cancel-" + booking, "cancel", booking,
            key -> delete(booking),
            key -> exists(booking) ? null : "Booking " + booking + " is cancelled.");
        if (outcome instanceof WriteOutcome.Done<String> done) return done.getValue();
        if (outcome instanceof WriteOutcome.NotDone notDone) return notDone.getForTheModel();
        return ((WriteOutcome.Unknown) outcome).getForTheModel();
    }

    private String delete(String booking) throws SQLException, ToolException {
        try (var connection = database.getConnection();
             var delete = connection.prepareStatement("DELETE FROM bookings WHERE id = ?")) {
            delete.setString(1, booking);
            if (delete.executeUpdate() == 0) throw new ToolException("cancel", "There is no booking " + booking + ".", null);
            return "Booking " + booking + " is cancelled.";
        }
    }

    private boolean exists(String booking) throws SQLException {
        try (var connection = database.getConnection();
             var select = connection.prepareStatement("SELECT 1 FROM bookings WHERE id = ?")) {
            select.setString(1, booking);
            return select.executeQuery().next();
        }
    }
}
