package dev.ryvn.kait.docs.guide.write;

import dev.ryvn.kait.WriteOutcome;
import dev.ryvn.kait.store.jdbc.JdbcDialect;
import dev.ryvn.kait.store.jdbc.JdbcExecutionStore;
import dev.ryvn.kait.store.jdbc.TransactionSteps;
import java.nio.file.Path;
import java.sql.SQLException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

// region java
class CreditDesk {
    private final TransactionSteps steps;

    CreditDesk(JdbcExecutionStore store) {
        this.steps = new TransactionSteps(store);
    }

    String credit(String order, long cents) throws SQLException, InterruptedException {
        WriteOutcome<String> outcome = steps.step("credit-" + order, "credit", cents + " cents", connection -> {
            try (var insert = connection.prepareStatement("INSERT INTO credits (order_id, cents) VALUES (?, ?)")) {
                insert.setString(1, order);
                insert.setLong(2, cents);
                insert.executeUpdate();
                return "Credited " + cents + " cents.";
            }
        });
        if (outcome instanceof WriteOutcome.Done<String> done) return done.getValue();
        if (outcome instanceof WriteOutcome.NotDone notDone) return notDone.getForTheModel();
        return ((WriteOutcome.Unknown) outcome).getForTheModel();
    }
}
// endregion

class CreditDeskJavaTest {
    @TempDir
    Path folder;

    @Test
    void aRequestThatComesAgainAddsNoSecondCredit() throws Exception {
        var dataSource = new SQLiteDataSource();
        dataSource.setUrl("jdbc:sqlite:" + folder.resolve("app.db"));
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE credits (order_id TEXT NOT NULL, cents INTEGER NOT NULL)");
        }
        // region open
        var store = new JdbcExecutionStore(dataSource, JdbcDialect.Sqlite);
        store.createSchemaBlocking(); // once, when the service starts
        var desk = new CreditDesk(store);
        // endregion

        assertEquals("Credited 1900 cents.", desk.credit("42", 1900));
        assertEquals("Credited 1900 cents.", desk.credit("42", 1900));
        assertEquals("This was not done. An earlier request with the same id was for something else.", desk.credit("42", 2900));
        try (var connection = dataSource.getConnection();
             var statement = connection.createStatement();
             var credits = statement.executeQuery("SELECT count(*), sum(cents) FROM credits")) {
            assertEquals(1, credits.getInt(1));
            assertEquals(1900, credits.getLong(2));
        }
    }
}
