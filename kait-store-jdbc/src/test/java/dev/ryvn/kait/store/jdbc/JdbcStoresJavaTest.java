package dev.ryvn.kait.store.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ryvn.kait.KaitConfigurationException;
import dev.ryvn.kait.WriteOutcome;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import kotlinx.coroutines.Dispatchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;

/** What a Java service does with the three stores at start-up and in operations: no coroutine, no argument that has a default. */
class JdbcStoresJavaTest {
    /** Stands in for a cipher: stored bytes are not the content, and only this reads them. */
    private static final class Mirrored implements StoredContentCodec {
        @Override
        public String getName() {
            return "mirrored";
        }

        @Override
        public byte[] encode(byte[] content, StoredPlace place) {
            var turned = new byte[content.length];
            for (int i = 0; i < content.length; i++) turned[i] = content[content.length - 1 - i];
            return turned;
        }

        @Override
        public byte[] decode(byte[] encoded, StoredPlace place) {
            return encode(encoded, place);
        }
    }

    @TempDir
    Path folder;

    private final SQLiteDataSource database = new SQLiteDataSource();

    @BeforeEach
    void open() {
        database.setUrl("jdbc:sqlite:" + folder.resolve("app.db"));
    }

    private void execute(String sql) throws SQLException {
        try (var connection = database.getConnection(); var statement = connection.createStatement()) {
            statement.executeUpdate(sql);
        }
    }

    private String first(String sql) throws SQLException {
        try (var connection = database.getConnection(); var statement = connection.createStatement(); var row = statement.executeQuery(sql)) {
            return row.next() ? row.getString(1) : null;
        }
    }

    @Test
    void eachStoreOpensWithADataSourceAndADialect() throws Exception {
        var runs = new JdbcExecutionStore(database, JdbcDialect.Sqlite);
        var conversations = new JdbcConversationStore(database, JdbcDialect.Sqlite);
        var files = new JdbcFileStore(database, JdbcDialect.Sqlite);
        for (int start = 0; start < 2; start++) {
            runs.createSchemaBlocking();
            conversations.createSchemaBlocking();
            files.createSchemaBlocking();
        }
        assertEquals("kait_", runs.getTablePrefix());
        assertEquals("kait_conversations", conversations.getTableName());
        assertEquals("kait_", files.getTablePrefix());
        assertEquals("0", first("SELECT count(*) FROM kait_conversations"));
        assertEquals("0", first("SELECT count(*) FROM kait_files"));
    }

    @Test
    void eachArgumentAfterTheseMayBeAdded() {
        assertEquals("chats", new JdbcConversationStore(database, JdbcDialect.Sqlite, "chats").getTableName());
        assertEquals(200, new JdbcConversationStore(database, JdbcDialect.Sqlite, 200).getMaxMessages());
        assertEquals(200, new JdbcConversationStore(database, JdbcDialect.Sqlite, "chats", 200).getMaxMessages());
        assertEquals(200, new JdbcConversationStore(database, JdbcDialect.Sqlite, "chats", Dispatchers.getIO(), 200).getMaxMessages());
        assertEquals("app_", new JdbcFileStore(database, JdbcDialect.Sqlite, "app_").getTablePrefix());
        assertEquals("app_", new JdbcFileStore(database, JdbcDialect.Sqlite, "app_", Clock.systemUTC()).getTablePrefix());
    }

    @Test
    void aCodecIsTheThirdArgument() throws Exception {
        var store = new JdbcExecutionStore(database, JdbcDialect.Sqlite, new Mirrored());
        store.createSchemaBlocking();
        for (int call = 0; call < 2; call++) {
            var outcome = new TransactionSteps(store).step("r1", "note", "it", connection -> "a secret answer");
            assertEquals("a secret answer", assertInstanceOf(WriteOutcome.Done.class, outcome).getValue());
        }
        var stored = first("SELECT payload FROM kait_steps");
        assertTrue(stored.startsWith("kait-codec:mirrored:"), stored);

        var plain = new TransactionSteps(new JdbcExecutionStore(database, JdbcDialect.Sqlite));
        var refused = assertThrows(KaitConfigurationException.class, () -> plain.step("r1", "note", "it", connection -> "never"));
        assertEquals("KAIT-E259", refused.getCode());
    }

    @Test
    void aCodecStandsBehindEveryOtherArgument() {
        var codec = new Mirrored();
        assertEquals("app_", new JdbcExecutionStore(database, JdbcDialect.Sqlite, "app_", codec).getTablePrefix());
        assertEquals("app_", new JdbcExecutionStore(database, JdbcDialect.Sqlite, "app_", Clock.systemUTC(), codec).getTablePrefix());
        assertEquals("kait_conversations", new JdbcConversationStore(database, JdbcDialect.Sqlite, codec).getTableName());
        assertEquals("chats", new JdbcConversationStore(database, JdbcDialect.Sqlite, "chats", codec).getTableName());
        assertEquals("kait_", new JdbcFileStore(database, JdbcDialect.Sqlite, codec).getTablePrefix());
        assertEquals("app_", new JdbcFileStore(database, JdbcDialect.Sqlite, "app_", codec).getTablePrefix());
        assertEquals("app_", new JdbcFileStore(database, JdbcDialect.Sqlite, "app_", Clock.systemUTC(), codec).getTablePrefix());
    }

    @Test
    void finishedRunsAreDeletedAndCounted() throws Exception {
        var store = new JdbcExecutionStore(database, JdbcDialect.Sqlite);
        store.createSchemaBlocking();
        var steps = new TransactionSteps(store);
        for (var run : new String[] {"r1", "r2", "r3"}) steps.step(run, "note", "it", connection -> "noted");
        assertEquals(0, store.deleteFinishedRunsBlocking(Instant.now().minusSeconds(3600), 100));
        assertEquals(2, store.deleteFinishedRunsBlocking(Instant.now().plusSeconds(60), 2));
        assertEquals(1, store.deleteFinishedRunsBlocking(Instant.now().plusSeconds(60), 2));
        assertEquals("0", first("SELECT count(*) FROM kait_runs"));
    }

    @Test
    void tablesOfAnEarlierVersionAreMoved() throws Exception {
        var conversations = new JdbcConversationStore(database, JdbcDialect.Sqlite);
        conversations.createSchemaBlocking();
        execute("INSERT INTO kait_conversations (conversation_id, version, payload) VALUES ('c1', 4, '[]')");
        execute("DROP TABLE kait_conversations_hwm");
        execute("UPDATE kait_conversations_schema SET version = 1");
        assertEquals("KAIT-E217", assertThrows(KaitConfigurationException.class, conversations::createSchemaBlocking).getCode());
        conversations.migrateSchemaBlocking();
        conversations.createSchemaBlocking();
        assertEquals("4", first("SELECT high FROM kait_conversations_hwm WHERE conversation_id = 'c1'"));

        var runs = new JdbcExecutionStore(database, JdbcDialect.Sqlite);
        assertEquals("KAIT-E217", assertThrows(KaitConfigurationException.class, runs::migrateSchemaBlocking).getCode());
        runs.createSchemaBlocking();
        runs.migrateSchemaBlocking();
    }

    @Test
    void aConversationIsDeletedAndItsLastVersionStays() throws Exception {
        var store = new JdbcConversationStore(database, JdbcDialect.Sqlite);
        store.createSchemaBlocking();
        execute("INSERT INTO kait_conversations (conversation_id, version, payload) VALUES ('c1', 4, '[]')");
        execute("INSERT INTO kait_conversations_hwm (conversation_id, high) VALUES ('c1', 4)");
        store.deleteConversationBlocking("c1");
        store.deleteConversationBlocking("c1");
        assertEquals("0", first("SELECT count(*) FROM kait_conversations"));
        assertEquals("4", first("SELECT high FROM kait_conversations_hwm"));
    }

    @Test
    void aDatabaseThatCannotBeReachedIsAnSqlExceptionToCatch() {
        database.setUrl("jdbc:sqlite:" + folder.resolve("no-folder/app.db"));
        var store = new JdbcExecutionStore(database, JdbcDialect.Sqlite);
        assertThrows(SQLException.class, () -> store.deleteFinishedRunsBlocking(Instant.now(), 1));
        try {
            store.migrateSchemaBlocking();
            throw new AssertionError("no exception came");
        } catch (SQLException | InterruptedException expected) {
            assertInstanceOf(SQLException.class, expected);
        }
    }
}
