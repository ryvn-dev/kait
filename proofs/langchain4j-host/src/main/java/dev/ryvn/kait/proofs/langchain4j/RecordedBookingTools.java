package dev.ryvn.kait.proofs.langchain4j;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.ryvn.kait.WriteOutcome;
import dev.ryvn.kait.store.jdbc.JdbcExecutionStore;
import dev.ryvn.kait.store.jdbc.TransactionStepKt;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.NoSuchElementException;
import javax.sql.DataSource;
import kotlin.jvm.internal.StringCompanionObject;
import kotlinx.serialization.builtins.BuiltinSerializersKt;

/** The other repair: the row is still deleted, and a record of the cancellation is stored by the same commit. */
public class RecordedBookingTools {
    private final DataSource database;
    private final JdbcExecutionStore store;

    public RecordedBookingTools(DataSource database, JdbcExecutionStore store) {
        this.database = database;
        this.store = store;
    }

    // region tool
    @Tool("Cancels a booking.")
    public String cancel(@P(name = "booking", value = "The id of the booking.") String booking) throws SQLException {
        try (var connection = database.getConnection()) {
            connection.setAutoCommit(false);
            try {
                var outcome = TransactionStepKt.transactionStepIn(
                    store, connection, "cancel-" + booking, "cancel", booking,
                    BuiltinSerializersKt.serializer(StringCompanionObject.INSTANCE),
                    open -> delete(open, booking));
                connection.commit();
                if (outcome instanceof WriteOutcome.Done<String> done) return done.getValue();
                if (outcome instanceof WriteOutcome.NotDone notDone) return notDone.getForTheModel();
                return ((WriteOutcome.Unknown) outcome).getForTheModel();
            } catch (NoSuchElementException noBooking) {
                connection.rollback(); // and no record, so the id can be cancelled once there is such a booking
                return noBooking.getMessage();
            } catch (Exception failure) {
                connection.rollback();
                throw failure;
            }
        }
    }

    private static String delete(Connection connection, String booking) {
        try (var delete = connection.prepareStatement("DELETE FROM bookings WHERE id = ?")) {
            delete.setString(1, booking);
            if (delete.executeUpdate() == 0) throw new NoSuchElementException("There is no booking " + booking + ".");
            return "Booking " + booking + " is cancelled.";
        } catch (SQLException failure) {
            throw new IllegalStateException(failure); // a lambda for Kotlin may not throw a checked exception
        }
    }
    // endregion
}
