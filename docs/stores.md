# Conversation stores

Experimental: every type on this page needs
`@OptIn(ExperimentalKaitApi::class)` and may change before 1.0.

A conversation store keeps the message history of each conversation
together with a version number. Saving is compare-and-set: a save
names the version it started from, and the store applies it only if
that is still the stored version. Two writers that started from the
same version cannot both save. The second one gets a conflict
instead of silently erasing the first one's turn.

## Which store

| Deployment | Store |
|---|---|
| Tests, examples, one process that may lose history on restart | `InMemoryConversationStore` in kait-core: at most `maxMessages` (100) per conversation and `maxConversations` (1000), least recently used evicted |
| One machine: local tools, small apps | `JdbcConversationStore(dataSource, JdbcDialect.Sqlite)` in kait-store-jdbc |
| Several application instances | `JdbcConversationStore(dataSource, JdbcDialect.PostgreSql)` in kait-store-jdbc |

kait-store-jdbc talks to `javax.sql.DataSource` only. Add the driver
yourself (`org.xerial:sqlite-jdbc` or `org.postgresql:postgresql`),
and the connection pool you already use. The module is not part of
the published alpha artifacts yet.

## Use it with an agent

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/stores/jdbc/JdbcStore.kt#sqlite -->
```kotlin
val dataSource = SQLiteDataSource().apply { url = "jdbc:sqlite:kait.db" }
val store = JdbcConversationStore(dataSource, JdbcDialect.Sqlite)
store.createSchema()

val agent = createAgent {
    model = chatModel
    checkpointer = ConversationStoreCheckpointer(store)
}
agent.invoke("Hello", conversationId = "user-42")
```

`ConversationStoreCheckpointer` plugs a store into the existing
`checkpointer` setting. It remembers the version each run loaded and
saves against that version.

## Schema

One table. `createSchema()` runs `CREATE TABLE IF NOT EXISTS`. To
manage the table with your own migration tool, take the statement
from `store.schema` instead. The default table name is
`kait_conversations`; pass `tableName` for another name or a
schema-qualified one.

SQLite:

```sql
CREATE TABLE IF NOT EXISTS kait_conversations (
    conversation_id TEXT NOT NULL PRIMARY KEY,
    version INTEGER NOT NULL,
    payload TEXT NOT NULL,
    updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
)
```

PostgreSQL:

```sql
CREATE TABLE IF NOT EXISTS kait_conversations (
    conversation_id TEXT NOT NULL PRIMARY KEY,
    version BIGINT NOT NULL,
    payload TEXT NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
)
```

`payload` is JSON, `{"format":1,"messages":[...]}`, with each
message tagged by `type`: `system`, `user`, `assistant`,
`tool_result`. Loading a row in a format this version cannot read
fails with an error that names the format; it is never guessed.

## Conflicts

- A conversation that was never saved is at version 0
  (`VersionedConversation.NO_VERSION`). Each save returns a greater
  version. Treat versions as opaque.
- `save(conversationId, messages, expectedVersion)` writes only when
  the stored version equals `expectedVersion`. In SQL that is a
  single `UPDATE ... WHERE version = ?`, or
  `INSERT ... ON CONFLICT DO NOTHING` for a new conversation, in its
  own transaction.
- Otherwise nothing is written and the save throws
  `ConversationVersionConflictException` (KAIT-E124), carrying
  `expectedVersion` and `actualVersion`.
- Kait never retries, merges, or re-runs a turn whose save
  conflicted: its tools may already have run. Load the conversation
  again and decide.
- Through an agent, the conflict surfaces as the typed
  `ConversationVersionConflictException` (KAIT-E124) itself, not
  wrapped as an uncertain checkpoint failure: nothing was saved,
  the losing turn is not in the stored history, and the turn is
  never re-run. The agent holds the version it loaded and saves
  once per successful run against that version; the default
  in-memory checkpointer is version-checked the same way.
- A save cancelled while its SQL is running may or may not have
  committed. Load again to find out.

## What Kait does not do

- Domain state. Bookings, orders and customers stay in your own
  tables; conversation history is not the source of business truth.
- Migrations. Kait gives you the DDL, not a migration framework.
- Pools, retention, deletion. Bring your own `DataSource`; delete or
  expire rows with SQL.
- Execution state. The store holds messages only, not runs in
  flight, pending approvals or tool outcomes.
