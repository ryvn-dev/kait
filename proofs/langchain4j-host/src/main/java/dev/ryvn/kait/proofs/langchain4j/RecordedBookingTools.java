package dev.ryvn.kait.proofs.langchain4j;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.ryvn.kait.ToolException;
import dev.ryvn.kait.WriteOutcome;
import dev.ryvn.kait.store.jdbc.JdbcExecutionStore;
import dev.ryvn.kait.store.jdbc.TransactionSteps;
import java.sql.Connection;
import java.sql.SQLException;

/** The other repair: the row is still deleted, and a record of the cancellation is stored by the same commit. */
public class RecordedBookingTools {
    private final TransactionSteps steps;

    public RecordedBookingTools(JdbcExecutionStore store) {
        this.steps = new TransactionSteps(store);
    }

    // region tool
    @Tool("Cancels a booking.")
    public String cancel(@P(name = "booking", value = "The id of the booking.") String booking) throws SQLException, InterruptedException {
        var outcome = steps.step("cancel-" + booking, "cancel", booking, connection -> delete(connection, booking));
        if (outcome instanceof WriteOutcome.Done<String> done) return done.getValue();
        if (outcome instanceof WriteOutcome.NotDone notDone) return notDone.getForTheModel();
        return ((WriteOutcome.Unknown) outcome).getForTheModel();
    }

    private static String delete(Connection connection, String booking) throws SQLException, ToolException {
        try (var delete = connection.prepareStatement("DELETE FROM bookings WHERE id = ?")) {
            delete.setString(1, booking);
            if (delete.executeUpdate() == 0) throw new ToolException("cancel", "There is no booking " + booking + ".");
            return "Booking " + booking + " is cancelled.";
        }
    }
    // endregion
}
