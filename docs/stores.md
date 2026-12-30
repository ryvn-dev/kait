# Conversation and execution stores

Experimental: every type on this page needs
`@OptIn(ExperimentalKaitApi::class)` and may change before 1.0.

Each snippet on this page shows the imports that the ones above it do not. A later program may repeat them, so that
it can be copied alone.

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

These are the only two databases: there is no dialect for any other.

kait-store-jdbc talks to `javax.sql.DataSource` only. Its POM names
no JDBC driver: add the one you run (`org.xerial:sqlite-jdbc` or
`org.postgresql:postgresql`) and the connection pool you already use.

The module is on Maven Central from 0.2.0-alpha.2. Give every Kait
module the same version:

<!-- illustrative: Gradle dependency block; versions come from the release, not from a compiled source. -->
```kotlin
dependencies {
    implementation("io.github.ryvn-dev:kait:0.4.0-alpha.1")
    implementation("io.github.ryvn-dev:kait-store-jdbc:0.4.0-alpha.1")
    runtimeOnly("org.postgresql:postgresql:42.7.15") // or org.xerial:sqlite-jdbc:3.55.0.0
}
```

### Connections and timeouts

A store takes one connection per transaction and gives it back, so in
a service pass a pooled `DataSource`: `PGSimpleDataSource` opens a new
connection each time. A JDBC call blocks a thread, and cancelling a
coroutine does not interrupt it, so the timeouts of the pool and the
driver are the ones that end a call to a database that stopped
answering. Kait does not set them. Set these for PostgreSQL:

| Setting | Default | Set it to |
|---|---|---|
| Pool wait for a connection (HikariCP `connectionTimeout`) | 30 s | below 10 s, so a run lease is renewed or lost in time ([Run leases](#run-leases)) |
| Pool size (HikariCP `maximumPoolSize`) | 10 | the number of store calls you want in the database at once, below the server's `max_connections` over all instances |
| Connection age (HikariCP `maxLifetime`) | 30 min | shorter than any limit of the database, proxy or load balancer in between |
| `connectTimeout` of the driver, in seconds | 10 | keep it |
| `socketTimeout` of the driver, in seconds | 0, no limit | longer than your slowest statement, such as 30; with 0 a dead connection holds its thread for as long as the operating system lets it |
| `tcpKeepAlive` of the driver | false | true, when a firewall drops idle connections |

Each save writes the conversation's whole history as one row, so a long
conversation makes every turn write more. Pass `maxMessages` to
`JdbcConversationStore` to keep only the newest messages, as the
in-memory store does; the older ones are then deleted from the
database. By default it keeps them all.

A database that fails a call, with a lost connection, a pool that
gives none in time or a full disk, ends that call. Every call of
`JdbcExecutionStore` that reads or changes one run then throws
`StoreConnectionException` (KAIT-E143), whose cause is the driver's
exception; a transaction the database aborted for contention is run
again instead ([Execution store](#execution-store)). The runtime
repeats three calls, 3 tries in all, because repeating them changes
nothing: `completeStep`, `failStep` and `appendRunEvent`
([durable steps](durable-steps.md#when-the-block-throws)). With a
pool, each try gets a connection the pool has checked. A turn whose
store failed keeps its state, so `resume` it with its run id once the
database answers.

The driver's own `SQLException` comes from the calls over many runs
(`listResumableRuns`, `listRuns`, `listApprovals`, `approvalByReference`,
`deleteFinishedRuns`), from `now`, `withRunLease`, `createSchema` and
`migrateSchema`, and from every call of `JdbcConversationStore`.

On SQLite the timeout that matters is the busy timeout, `busy_timeout` or
`SQLiteDataSource.setBusyTimeout`: how long a write waits for another
connection's lock before the store counts it as contention.

## Use it with an agent

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/stores/jdbc/JdbcStore.kt#sqlite -->
```kotlin
@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.ConversationStoreCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.store.jdbc.JdbcConversationStore
import dev.ryvn.kait.store.jdbc.JdbcDialect
import org.sqlite.SQLiteDataSource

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
`checkpointer` setting. Its `versioning` is
`CheckpointVersioning.CompareAndSet(store)`, so the agent loads the
version with the history and saves against that version; a wrapper
that forwards `versioning` keeps that. Your own `Checkpointer` over a
store can report `CompareAndSet(yourStore)` the same way, or declare
`CheckpointVersioning.LastWriterWins`, and then a concurrent turn can
be lost.

Called directly, outside an agent run, `ConversationStoreCheckpointer`
checks versions per writer, and the writer is the calling coroutine:
a save expects the version that coroutine last loaded or saved, so two
coroutines that loaded the same version cannot both save, and a save
from a coroutine that loaded nothing expects a conversation that does
not exist yet. To load in one coroutine and save in another, hold the
version yourself: `store.load(id)` returns it, and
`store.save(id, messages, version)` checks it.

## Schema

Three tables: the conversations; a high-water table,
`<tableName>_hwm`, that keeps the last version the store gave each
conversation id; and a schema marker, `<tableName>_schema`. The
default table name is `kait_conversations`; pass `tableName` for
another name or a schema-qualified one. On PostgreSQL its last part can
have at most 56 characters, so that the marker's name fits PostgreSQL's
63 bytes. Call `createSchema()` at start-up. On a new database it
creates the three tables and the marker row in one transaction; on one
that has them it creates nothing and checks them. To manage the tables
with your own migration tool, take the statements from `store.schema`,
and still call `createSchema()`. See [Schema checks](#schema-checks)
for what it refuses.

SQLite:

```sql
CREATE TABLE IF NOT EXISTS kait_conversations (
    conversation_id TEXT NOT NULL PRIMARY KEY,
    version INTEGER NOT NULL,
    payload TEXT NOT NULL,
    updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS kait_conversations_hwm (
    conversation_id TEXT NOT NULL PRIMARY KEY,
    high INTEGER NOT NULL CHECK (high >= 0)
);

CREATE TABLE IF NOT EXISTS kait_conversations_schema (
    name TEXT NOT NULL PRIMARY KEY,
    version INTEGER NOT NULL
);

INSERT INTO kait_conversations_schema (name, version) VALUES ('conversation', 2) ON CONFLICT (name) DO NOTHING;
```

PostgreSQL:

```sql
CREATE TABLE IF NOT EXISTS kait_conversations (
    conversation_id TEXT NOT NULL PRIMARY KEY,
    version BIGINT NOT NULL,
    payload TEXT NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS kait_conversations_hwm (
    conversation_id TEXT NOT NULL PRIMARY KEY,
    high BIGINT NOT NULL CHECK (high >= 0)
);

CREATE TABLE IF NOT EXISTS kait_conversations_schema (
    name TEXT NOT NULL PRIMARY KEY,
    version INTEGER NOT NULL
);

INSERT INTO kait_conversations_schema (name, version) VALUES ('conversation', 2) ON CONFLICT (name) DO NOTHING;
```

`payload` is JSON, `{"format":1,"messages":[...]}`, with each
message tagged by `type`: `system`, `user`, `assistant`,
`tool_result`. Loading a row in a format this version cannot read
fails with an error that names the format; it is never guessed.

The high-water table keeps every conversation id the store has saved,
also after its conversation row is deleted, with no expiry: that row is
what keeps a deleted conversation's versions from coming back (see
[Conflicts](#conflicts)). If your conversation ids say something about
a person, such as an email address, use opaque ids instead, for example
a random UUID that your own table maps to the user.

### Moving version 1 tables

Tables written before the high-water table are schema version 1, and
`createSchema()` refuses them with KAIT-E217, which names
`JdbcConversationStore.migrateSchema()`. Version 1 kept nothing of
deleted conversations, so a conversation deleted and created again
before the move can be at a version a caller loaded from its earlier
rows, and no migration can tell. Before the move:

1. Stop every writer of the old version, and drain the versions
   callers still hold: open requests, paused turns, anything that will
   save against a version it loaded before the move. If you cannot
   drain them, find an upper bound for the versions of each conversation
   id that was deleted and created again (from an audit log, say), and
   raise its rows to it right after the move, with the writers still
   stopped (below). If you have neither, do not move: start new tables
   under another `tableName` instead.
2. Call `migrateSchema()` once, from one process. In one transaction it
   locks the tables, creates the high-water table, copies each stored
   version into it, checks that every conversation arrived with its
   version, and moves the marker to 2. Payloads, timestamps and
   versions stay as they were. Any failure rolls the transaction back
   and leaves version 1. On tables already at version 2 it only checks
   them, so calling it again changes nothing.
3. Start the new version. There is no rolling upgrade: a version 1
   writer still running writes conversations without high-water rows.

It runs these statements, with its checks between them. SQLite (the
first statement takes the database's write lock):

```sql
UPDATE kait_conversations_schema SET version = version WHERE name = 'conversation';

CREATE TABLE kait_conversations_hwm (
    conversation_id TEXT NOT NULL PRIMARY KEY,
    high INTEGER NOT NULL CHECK (high >= 0)
);

INSERT INTO kait_conversations_hwm (conversation_id, high) SELECT conversation_id, version FROM kait_conversations;

UPDATE kait_conversations_schema SET version = 2 WHERE name = 'conversation' AND version = 1;
```

PostgreSQL:

```sql
LOCK TABLE kait_conversations, kait_conversations_schema IN ACCESS EXCLUSIVE MODE;

CREATE TABLE kait_conversations_hwm (
    conversation_id TEXT NOT NULL PRIMARY KEY,
    high BIGINT NOT NULL CHECK (high >= 0)
);

INSERT INTO kait_conversations_hwm (conversation_id, high) SELECT conversation_id, version FROM kait_conversations;

UPDATE kait_conversations_schema SET version = 2 WHERE name = 'conversation' AND version = 1;
```

To raise a conversation id to an audited bound, here 9, with the
writers still stopped: `UPDATE kait_conversations SET version = 9 WHERE
conversation_id = 'desk' AND version < 9`, then the same for its
high-water row, or `INSERT INTO kait_conversations_hwm (conversation_id,
high) VALUES ('desk', 9)` when the conversation is not stored. Every
version a caller held for it then conflicts. To go back to version 1,
stop the writers, restore a backup of all three tables taken together,
and have callers load again.

## Conflicts

- A conversation that was never saved is at version 0
  (`VersionedConversation.NO_VERSION`). Each save returns a greater
  version. Treat versions as opaque.
- `InMemoryConversationStore` takes versions from one counter per
  store and never hands one out twice, also after eviction: a writer
  holding a version of an evicted conversation conflicts when the
  conversation is created again. `JdbcConversationStore` never hands
  out a version twice for one conversation id either: each save writes
  one more than the id's row in the high-water table, which outlives
  the conversation's row. A conversation saved at versions 1 and 2,
  deleted with SQL and created again is at version 3, and a writer
  holding 1 or 2 conflicts. A save that fails or is cut before its
  commit leaves both tables as they were.
- `save(conversationId, messages, expectedVersion)` writes only when
  the stored version equals `expectedVersion`. In SQL that is one
  transaction: `INSERT ... ON CONFLICT DO NOTHING` of the id's
  high-water row at 0 and, on PostgreSQL, `SELECT ... FOR UPDATE` of
  it, which makes every other save of that id wait until this one
  ends (on SQLite the insert takes the database's write lock); a read
  of the stored version, compared with `expectedVersion`; an `UPDATE`
  of the high-water row to one more; and `UPDATE ... WHERE version =
  ?`, or `INSERT ... ON CONFLICT DO NOTHING` for a new conversation,
  of the conversation row. A row deleted with SQL after the read
  leaves the last statement nothing to change, and the save conflicts
  at version 0.
- Otherwise nothing is written and the save throws
  `ConversationVersionConflictException` (KAIT-E124), carrying
  `expectedVersion` and `actualVersion`.
- A high-water row that does not match its conversation (negative,
  below or above the stored version, as only an edit outside the store
  leaves it) or that has reached the largest version throws
  `KaitConfigurationException` KAIT-E227, and nothing is saved.
- Kait never retries, merges, or re-runs a turn whose save
  conflicted: its tools may already have run. Load the conversation
  again and decide.
- The database can abort a save because of another transaction
  instead of making it wait: PostgreSQL under repeatable read or
  serializable (SQLState `40001`, or `40P01` for a deadlock), and
  SQLite when another connection keeps the database locked past the
  busy timeout (`SQLITE_BUSY`, `SQLITE_LOCKED`). The store then rolls
  back and runs its own statements again, at most five tries in all,
  after waits that start at 25 to 50 ms and double (jittered, under a
  second together), each abort logged at WARN; no Kait or application
  code runs in between, and a cancellation ends the wait. A try
  after the winner committed fails the version check, so the loser
  gets the same `ConversationVersionConflictException` as under read
  committed. If every try is aborted, the save throws that exception
  too, and nothing was written. The store contract runs on PostgreSQL
  under read committed, repeatable read and serializable
  (`PostgresConversationStoreContractTest`,
  `PostgresRepeatableReadConversationStoreContractTest`,
  `PostgresSerializableConversationStoreContractTest`), a held
  SQLite lock is tested in `SqliteLockContentionTest`, and deletes,
  cuts, cancellation and contention around the high-water row in
  `SqliteConversationVersionsTest` and
  `PostgresConversationVersionsTest`.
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
  `createSchema()` refuses tables of another shape instead of changing
  them; `migrateSchema()` moves conversation tables of version 1 and
  execution tables of version 3 to 6 ([Schema checks](#schema-checks)).
- Rolling upgrades across every schema change. Only `createSchema()` and
  `migrateSchema()` read the schema version, not each read or write, so
  a process of an earlier version that still runs after the move goes on
  writing rows of the earlier shape. This version reads such rows of
  0.2.0-alpha.2, so its running processes may go on; stop those of any
  earlier version before the move. The order of the steps, and the one
  after which going back needs the backup:
  [Upgrading JDBC tables](compatibility.md#upgrading-jdbc-tables).
- Encryption. Both stores write content as plain JSON. A `codec` of yours can encrypt it, while ids, idempotency keys
  and states stay readable ([Encrypt stored text](guide/encrypt-stored-text.md), experimental). Rows from before are read
  as they are, but for old [content that looks encoded](guide/encrypt-stored-text.md#content-that-looks-encoded).
- Pools and retention. Bring your own `DataSource`, and delete finished
  runs from a job of your own
  ([Deleting finished runs](#deleting-finished-runs)). Delete one
  conversation with `deleteConversation(id)`, which does nothing for an
  id without one; expire many with SQL. With SQL, delete from the
  conversation table only: the high-water row keeps the conversation's last version
  so that a conversation created again continues from it, and deleting
  or lowering it lets an old version match again. The high-water
  table has no expiry and keeps every conversation id.
- Execution state in the conversation store. It holds messages
  only; runs in flight, step outcomes and pending approvals belong
  in the execution store below; the experimental `durableStep`
  writes step records there (see [Durable steps](durable-steps.md)).

## Execution store

Experimental. `durableStep` and `callAfterApproval` on a run scope
opened with `runScope(executionStore, runId, context)` write to it
(see [Durable steps](durable-steps.md)), and so do
`recordedWrite` and `runScope` on the store itself, without an agent
(see [Record a write of your own code](guide/record-a-write.md)), and the
turns of `start` and `resume` in the built-in loop (see
[Approval turns](approval-in-the-loop.md)); `invoke`
and `stream` do not. An execution store records a run in flight so that another process can
resume it: the run's own state, the intent and outcome of each
external step, and pending approvals. Through `durableStep` and
`callAfterApproval` it never re-runs a completed step, and it never
lets a resumed process start a step again whose outcome it does not
know. Nothing else in a run scope is recorded: in a resuming process
a plain `tools.call(...)` and every model call run again (a
`WriteRepeat.NewWrite` write is refused outside a durable step, KAIT-E218), and the
budget starts from zero (see
[When a write can run twice](production.md#when-a-write-can-run-twice)).
A run scope runs the agent's middleware hooks, the input guardrail,
summarization and a listener's run start and end included, but keeps
no conversation history and has no checkpointer
([Durable steps](durable-steps.md)).

`TwoProcessTest` checks this with two JVMs on one SQLite file, and on
PostgreSQL when `KAIT_TEST_POSTGRES_URL` is set:

- Two processes meet at a barrier, then run the same
  `durableStep("book", 1, boundTo = "book")` in the same run, 20 runs each, both for
  runs that exist and for runs they both create. Each run gets exactly
  one effect; the other process gets KAIT-E126 or the recorded result.
- A process killed with `SIGKILL` inside the step leaves it Started;
  a new process gets KAIT-E126 (`StepOutcomeUnknown`) and the block
  does not run again.
- The same races with a plain call of a write declared with
  `WriteRepeat.NewWrite` in a store-backed run scope refuse it in both
  processes with KAIT-E218 before it runs; a write with a key
  function, after a kill, runs again in the resuming process under
  that key.

| Deployment | Store |
|---|---|
| Tests, one process that may lose runs on restart | `InMemoryExecutionStore` in kait-core: at most `maxRuns` (1000), `maxStepsPerRun` (1000) and `maxApprovalsPerRun` (100); only finished runs are evicted, least recently used first, and a store full of unfinished runs refuses a new one |
| One machine | `JdbcExecutionStore(dataSource, JdbcDialect.Sqlite)` in kait-store-jdbc |
| Several application instances | `JdbcExecutionStore(dataSource, JdbcDialect.PostgreSql)` in kait-store-jdbc |

### A restart in a test

To see that a run outlives its process, open a second store object
over the same database file. This test starts a turn through one
store and finishes it through the other. Beside `kait`, it needs
`kait-store-jdbc`, `kait-test` and `org.xerial:sqlite-jdbc`:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/stores/restart/RestartTest.kt -->
```kotlin
@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.pendingApprovals
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import dev.ryvn.kait.store.jdbc.JdbcDialect
import dev.ryvn.kait.store.jdbc.JdbcExecutionStore
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.junit.jupiter.api.io.TempDir
import org.sqlite.SQLiteDataSource
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.hours

@Serializable
data class Refund(val order: String)

class Staff(val user: String)

class RestartTest {
    @TempDir
    lateinit var directory: Path

    private val refunds = mutableListOf<String>()

    /** A store object of its own over the one database file, as each process has. */
    private fun openStore() = JdbcExecutionStore(
        SQLiteDataSource().apply { url = "jdbc:sqlite:${directory.resolve("kait.db")}" },
        JdbcDialect.Sqlite,
    )

    private fun refundAgent(store: ExecutionStore) = createAgent<Staff>(
        FakeModel.byRound(FakeStep.toolCall("refund", """{"order":"order-1"}"""), FakeStep.reply("Refunded.")),
    ) {
        executionStore = store
        tools {
            writeTool<Refund>(
                "refund",
                "Refunds an order.",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { refund, _ -> "refund:${refund.order}" },
                approval = requireApproval(
                    principal = { _, staff -> staff.user },
                    tenant = { _, _ -> "acme" },
                    domainVersion = { _, _ -> "1" },
                    approvers = { _, decidedBy -> decidedBy == "manager-ann" },
                    expiresIn = 1.hours,
                ),
            ) { _, _, key -> refunds += key; "refunded" }
        }
    }

    @Test
    fun `a run that waits in one process is finished by the next one`() = runBlocking {
        val owner = TurnOwner(principal = "sam", tenant = "acme")

        val store = openStore()
        store.createSchema()
        val first = refundAgent(store).start("Refund order-1.", Staff("sam"), runId = "case-42", owner = owner)
        assertIs<Turn.AwaitingApproval>(first)
        assertEquals(emptyList(), refunds)

        // The restart: a new store, a new agent and a new model. Only the file is the same.
        val restarted = refundAgent(openStore())
        val waiting = restarted.pendingApprovals("case-42", owner).single()
        val yes = ApprovalDecision.approve(waiting.approvalId, by = "manager-ann")
        val second = restarted.resume("case-42", Staff("sam"), owner, yes)

        assertEquals("Refunded.", assertIs<Turn.Completed>(second).result.text)
        assertEquals(listOf("refund:order-1"), refunds)
    }
}
```

The run id and the owner are the test's own, the context is built
again, and the approval is read from the store. Both agents are in one
JVM, so the test does not show a process that is killed in the middle
of a write: for that, `TwoProcessTest` above stops a real one.

### Runs and versions

- `saveRun(runId, status, state, RunSnapshot.NO_VERSION)` creates a
  run. Every change to the run (a save, a step, an approval request)
  names the version it started from and returns a greater one. Treat
  versions as opaque. `InMemoryExecutionStore` takes them from one
  counter of the whole store, so a run created again after its
  finished run was evicted never gets a version the evicted run had.
  `JdbcExecutionStore` starts each run at version 1, so a run whose
  rows were deleted with SQL and that is created again reuses its
  versions; Kait's runtime answers a run that disappeared under a
  scope that read it with `RunNotFound` instead of creating it again.
- A change from a stale version records nothing and throws
  `ExecutionConflictException` (KAIT-E126). Its `reason` says why:
  `StaleVersion`, `RunFinished`, `StepOutcomeUnknown`,
  `StepCompleted`, `StepFailed`, `ApprovalExists`,
  `ApprovalDecided` or `ApprovalExpired`.
- A run is `Running`, `Waiting` or `Finished`. A finished run never
  changes again: a save, a step or an approval request conflicts with
  `RunFinished`, and in the JDBC store so does deciding one of its
  pending approvals, which stays pending (`JdbcExecutionStoreContract`,
  "an approval of a finished run cannot be decided and stays
  pending"). `listResumableRuns(limit, afterRunId)` pages through the
  others by run id. A listed run may still be running in another
  process. A turn that `start` began on a store with run leases is
  leased, and `recoverTurns` goes on with those whose process is gone
  ([Recovering turns](durable-steps.md#recovering-turns)); a whole job is in
  [Finish the runs a stopped instance left](recipes/finish-stopped-runs.md).
  Of a run that is not leased ([Run leases](#run-leases)), such as a run
  scope opened outside a lease or a turn that Kait 0.3 or earlier started, the
  store records no lease or heartbeat (an approval step's
  intent carries a lease; see
  [The approval lease](#the-approval-lease)). Do not
  resume or reconcile one until you know its process is gone, or its
  started steps are older than your longest step
  ([Reconciling a started step](durable-steps.md#reconciling-a-started-step)).
- The database can abort a change because of another transaction:
  PostgreSQL under repeatable read or serializable (SQLState `40001`,
  or `40P01` for a deadlock), and SQLite when another connection keeps
  the database locked past the busy timeout (`SQLITE_BUSY`,
  `SQLITE_LOCKED`). The store rolls back and runs its own statements
  again, at most five tries in all, after the same growing, jittered
  waits as a conversation save; no Kait or application code runs in
  between. A try after the winner committed gets what a loser gets
  under read committed: the version conflict, the recorded version of
  an identical `completeStep` or `failStep`, or `ApprovalDecided`. If
  every try is aborted, the change throws KAIT-E126 `StaleVersion`
  with the version it could read, and nothing was written. When that is
  the version the change expected, nobody changed the run: the message
  says that other transactions kept changing a row this change needs,
  or kept the database locked, and to make the same change again. The
  store contract runs on PostgreSQL under all three levels
  (`PostgresExecutionStoreContractTest`,
  `PostgresRepeatableReadExecutionStoreContractTest`,
  `PostgresSerializableExecutionStoreContractTest`), and a held SQLite
  lock is tested in `SqliteLockContentionTest`.
- On PostgreSQL `startStep`, `completeStep`, `failStep` and
  `deleteFinishedRuns` run at read committed whatever level the session
  has, and the session's level is put back afterwards. Steps of many
  runs can count toward one [total](#totals-of-limits), so their
  transactions change one row; at read committed each waits for the one
  before it, and at the levels above the database aborts it instead,
  past the five tries when a total is busy. A pool set to repeatable
  read or serializable can stay as it is. The store takes a connection
  of its own for each change, but for `transactionStepIn`, which writes
  on yours ([A step in your own
  transaction](durable-steps.md#a-step-in-your-own-transaction)). It and
  `transactionStep` leave the level as it is, so none of yours changes.
  But the
  database does not check a step's transaction against your
  serializable ones: if you read or write Kait's tables in one, lock
  the rows you depend on.

### Steps

A step is a `StepKey(id, version)`. Raise the version when the step
means something new, so an old record is never mistaken for it.

<!-- illustrative: shows the store calls of a step you write by hand; durableStep makes the same calls with its own payloads (docs/durable-steps.md). -->
```kotlin
val store = JdbcExecutionStore(dataSource, JdbcDialect.Sqlite)
store.createSchema()

val book = StepKey("book-room", 1)
var version = store.saveRun("run-7", RunStatus.Running, state, RunSnapshot.NO_VERSION)
version = store.startStep("run-7", book, intent, version)
val confirmation = hotel.book(request) // the external call
version = store.completeStep("run-7", book, confirmation, version)
```

1. `startStep` persists the intent before the call. Put the
   idempotency key you send to the other system in it.
2. Make the call.
3. Record `completeStep` with its result, or `failStep` when it
   failed and you know it had no effect. When you do not know, record
   nothing: the step stays started, which is what it is.

On resume, `loadRun(runId)` returns every step's record:

- `StepRecord.Completed`: use `result`; never call again.
- `StepRecord.Failed`: someone recorded a failure with `failStep`:
  your code, or `durableStep` when its block said nothing took effect.
  Kait cannot check that; ask the other system by your key before you
  make the call again.
- `StepRecord.Started`: outcome unknown. The call may or may not
  have happened, and the process that started the step may still be
  running it: outside a run lease the store records no owner, so a
  step in progress and one whose process crashed look the same. `startStep` on it throws
  (`StepOutcomeUnknown`), so a fresh start can never overwrite it.
  Reconcile it by the numbered procedure in
  [Reconciling a started step](durable-steps.md#reconciling-a-started-step):
  only once you know its owner is gone, or once `startedAt` is
  further back than a bound longer than your longest step, ask the
  other system with your key, then record `completeStep` or
  `failStep`; a first "not found"
  [is not yet an answer](durable-steps.md#when-the-other-system-has-no-record-of-it).
  Get that wrong and the owner's effect can still happen
  after your record; the owner's own record then fails with
  KAIT-E126 and yours stays, so the key is what lets the other system
  deduplicate a retry. For a step Kait started, `reconcileCompleted`
  and `reconcileFailed`, shown in that section, record the payloads it
  reads. The intent of a `durableStep` holds the step id, the version and the `boundTo` hash of
  the step's input, not your key, so ask by the key your own code
  sent. `StoredRun.outcomeUnknown` lists these steps.
  `startedAt` is when the store recorded the start, read from the
  store's clock (the JDBC store keeps it to the millisecond in the
  steps table's `updated_at`); it is null from a store that does not
  record it.
- No record: the step was never started.

Recording an identical `completeStep` or `failStep` again returns
the version that recorded it; a different result conflicts. So a
store of your own can throw `StoreConnectionException` from the two
when it cannot tell whether the record was stored, and the runtime
records again. Throw it from any other call for a run whose database
failed too: that call is not repeated, and the exception says which
run to load. Another exception from your store gets one try
everywhere. The turn it ends keeps its state either way.

### Approvals

`requestApproval(runId, approvalId, binding, expiresAt, version)`
records a pending approval. `ApprovalBinding` names exactly what it
allows: the run, the step, the tool, `canonicalArgumentsHash(arguments)`,
the principal, the tenant and a domain version, such as the version of
the quote the approver saw. A binding for another run than `runId`
throws `IllegalArgumentException`.

- `decideApproval(runId, approvalId, approved, decidedBy)` is a
  compare-and-set on the pending approval: of two approvers exactly
  one wins, and the other gets `ApprovalDecided`.
- Deciding at or after `expiresAt` throws `ApprovalExpired`, and the
  approval stays expired. A pending approval past its expiry reads
  as `Expired`.
- Before running the tool, check `record.permits(binding, now)`. It
  is true only for an approved, unexpired approval whose binding
  equals the call about to run.
- An overload takes a `note` of at most 1000 characters, kept as
  `ApprovalRecord.note`
  ([a note with a decision](approval-in-the-loop.md#a-note-with-a-decision)).
- `loadRun` lists a run's approvals in the order they were requested,
  and no `saveRun` changes them (`ExecutionStoreContract`).

### Waiting for approval

`callAfterApproval` (experimental, on a store-backed run scope) runs a
write tool only after a person approved exactly that call, and keeps
working across restarts. Declare the tool with `requireApproval` all
the same: `callAfterApproval` guards its own call only, and a model
that calls a tool declared without it, in `invoke`, `stream`, `start`
or the scope's tool port, runs it with no approval. The declared
principal, tenant and domain version must give the values you pass to
`callAfterApproval`, or the approved call is refused. The first
process, and any process that resumes the run later, runs the same
code:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/stores/approval/ApprovalResume.kt#approval -->
```kotlin
import dev.ryvn.kait.ApprovalCall
import dev.ryvn.kait.ApprovalRecord
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.runScope
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Duration
import java.time.Instant

val store = JdbcExecutionStore(dataSource, JdbcDialect.Sqlite) // PostgreSql when several hosts share it
val managers: suspend (ApprovalRecord, String) -> Boolean = { _, decidedBy -> decidedBy.startsWith("manager-") }
val agent = createAgent<Session> {
    model = chatModel
    executionStore = store
    tools {
        writeTool<Refund>(
            "refund",
            "Refund an order",
            allow = { _, session ->
                if (session.canRefund) ToolDecision.Allow else ToolDecision.Deny("no refund authority")
            },
            // One refund per order. If an order can have several, the key needs the refund's own id too.
            idempotencyKey = { refund, _ -> "refund:${refund.orderId}" },
            // Without this, a model that calls the tool in a turn or in `invoke` runs it with no approval.
            approval = requireApproval(
                principal = { _, session -> session.user },
                tenant = { _, _ -> "acme" },
                domainVersion = { refund, _ -> orderVersion(refund.orderId) },
                approvers = managers,
                expiresIn = 1.hours,
            ),
        ) { refund, _, idempotencyKey -> issueRefund(refund, idempotencyKey) }
    }
}

// The first process and every process that resumes "refund-o-1" run the same code.
val call = agent.runScope(store, "refund-o-1", session) {
    callAfterApproval(
        id = "refund",
        version = 1,
        toolName = "refund",
        arguments = buildJsonObject {
            put("orderId", "o-1")
            put("amount", 40)
        },
        principal = session.user,
        tenant = "acme",
        domainVersion = orderVersion("o-1"),
        expiresAt = Instant.now().plus(Duration.ofHours(1)),
        approvers = managers,
    )
}
when (call) {
    is ApprovalCall.Waiting -> askApprover(call.approval.approvalId)
    is ApprovalCall.Done ->
        if (call.result.outcome == ToolCallOutcome.Completed) println(call.result.text) else println("not refunded: ${call.result.text}")
    // The refund may have been made. Do not retry it: tell the person, and have somebody ask the other system by the key.
    is ApprovalCall.Unknown -> {
        println("We are checking whether your refund went through.")
        askSomebodyToSettle(call.step, call.unknown.key)
    }
}
```

Each call first runs the tool's `allow` check and the agent's
restrictions with the current scope's context; a rejection is
returned and not recorded. Then, by the step's approval:

- None yet, expired, or bound to other arguments, principal, tenant
  or domain version: the old approval is never used. A new pending
  approval is recorded, the run is saved as `Waiting`, and
  `ApprovalCall.Waiting` returns it. End the scope; the approver calls
  `decideApproval` from any process.
- Pending for this call: `Waiting` with the same approval.
- Denied: the step is recorded as failed, and every call returns the
  denial as a rejected `ApprovalCall.Done`, whoever decided it.
- Approved by a decider the call's approver rule refuses (see
  below): not used; a new pending approval is requested and `Waiting`
  returns it.
- The tool was called and may have taken effect without an answer:
  `ApprovalCall.Unknown`, with the key to ask the other system by. A
  later call of the step throws `ExecutionConflictException` with the
  same `unknown`, until you [settle the step](durable-steps.md#reconciling-a-started-step).
- Approved and `permits` this call at the store's time
  (`ExecutionStore.now()`): the call goes through the `wrapToolCall`
  middleware, and where the tool's handler is called the approval is
  checked again and the step is started from the run version the scope
  loaded, in one compare-and-set write that records the approval id, so
  of two processes only one starts it. A run saved as `Waiting` is saved
  as `Running` first, from that same version. The tool runs once with
  the idempotency key `<runId>:<id>@<version>` unless it declares its
  own, and the result is recorded. A middleware that answers without
  calling the handler, or throws before it, starts no step: its answer
  is returned and not recorded, and the approval stays usable. The start
  also records this process as the step's owner and a lease end,
  `leaseUntil`, in the intent; see "The approval lease" below.

Who may decide is the application's rule, a function of the pending
approval and the decider's principal. Pass it to
`decideApproval(runId, approvalId, approved, decidedBy, approvers)`,
which refuses a decider the rule does not accept with
`ExecutionConflictException` (`ApproverRefused`) and leaves the
approval pending, and to `callAfterApproval(..., approvers)`, which
asks it again before it uses the approval. Without a rule
`decideApproval` records anyone's decision, and `callAfterApproval`
uses an approval from anyone but the principal the call is for; a rule
that accepts everyone lets the requester approve too. A rule that also
checks the role:

<!-- illustrative: a rule's shape; `directory` stands for the application's own role lookup (ApproverRuleTest runs a rule like it). -->
```kotlin
val notTheRequester: suspend (ApprovalRecord, String) -> Boolean = { approval, decider ->
    decider != approval.binding.principal && directory.isManager(decider, approval.binding.tenant)
}
store.decideApproval(runId, approvalId, approved = true, decidedBy = manager, approvers = notTheRequester)
```

Approvals live in the execution store as records of their own, next
to the run's steps, never inside the run's state. The step's approval
is the last one requested for its `StepKey`, and the id of the
approval that started the step is in the step's intent.
`callAfterApproval` never reads or changes `RunSnapshot.state`: it
changes only the run's status, to `Waiting` and back to `Running`,
and saves the state as it loaded it. So the state can hold any JSON
your application owns, and your own `saveRun` never erases or alters
a pending or decided approval (`ApprovalRunStateTest`,
`JdbcApprovalResumeTest`).

A recorded step returns its result without running the tool or the
gate again; completed `durableStep`s are not run again either. The
result goes only to a call with the binding of the approval the step
names: a call for another principal, tenant, domain version or
arguments gets `ExecutionConflictException`
(`ApprovalBindingMismatch`), no result, and the tool does not run,
also when the step was left started. A recorded denial has no
approval binding and is returned to every call of the step.
Authority is never read from the store, so access revoked while the
run waited blocks the call on resume.

What is not guaranteed:

- If the process stops after the tool ran and before its result was
  saved, the step stays started. Until its lease ends the next call
  throws `ExecutionConflictException` (`StepRunning`); after it,
  `StepOutcomeUnknown`. Ask the other
  system with the idempotency key, then record what it says with
  `reconcileCompleted` or `reconcileFailed`
  ([Reconciling a started step](durable-steps.md#reconciling-a-started-step));
  a first "not found" is not yet an answer, since a request already sent
  can still land.
  The next call returns that record as the tool result. A record you
  write by hand is a success for `completeStep` and a failure for
  `failStep`; its text is the `text` of a `{"v":1,"text":"..."}`
  object, the content of a JSON string, or else the payload's JSON,
  so a payload of any shape is read.
- When two processes resume one run at once, one runs the tool and
  the other gets `ExecutionConflictException`. For `callAfterApproval`
  this is tested with two store instances in one JVM
  (`ApprovalCallTest`, `SqliteApprovalResumeTest`,
  `PostgresApprovalResumeTest`); two JVMs are tested for `durableStep`
  only (`TwoProcessTest`).
- The binding names the tool only by name. If a different tool is
  registered under that name when the run resumes, the approval
  applies to it; its own `allow` check still runs. Put a tool version
  into `domainVersion` to rule that out.
- An `expiresAt` that is already past throws
  `IllegalArgumentException` before anything is written.
- Expiry, both when an approval is decided and when it is used, is
  checked at one time: the store's clock, read through
  `ExecutionStore.now()`. The agent builder's `clock` is deprecated
  and not read. A `JdbcExecutionStore` without a `clock` reads that
  time from the database in the statement's transaction: on
  PostgreSQL `SELECT CURRENT_TIMESTAMP`, the server's time, so
  processes on several hosts over one server agree; on SQLite
  `strftime('%Y-%m-%d %H:%M:%f', 'now')`, the time of the host running
  the process. A store given a `clock`, and `InMemoryExecutionStore`,
  read that clock; processes that each read their own host's clock
  disagree by their skew, which moves expiry and lease ends by that
  much.
- Kait never marks the run finished by itself, so `listResumableRuns`
  keeps listing it. When your strategy is done, call
  `store.finishRun(runId)`
  ([Finishing a run](durable-steps.md#finishing-a-run)).
- Tool outcomes are returned, not thrown, whatever `throwOnToolError`
  says. Give `durableStep`, `readStep` and `callAfterApproval` different step
  ids: a record of another kind is refused with KAIT-E133.

### The approval lease

The one `startStep` write that uses an approval also records an owner
and a lease end in the step's intent: `owner`, a random id of the
run scope, and `leaseUntil`, the store's time (`ExecutionStore.now()`)
plus the lease. Only that owner calls the tool's handler, and only
while `now()` is before `leaseUntil`; it refuses to call it after, and
throws `StepOutcomeUnknown`. It runs the handler under a deadline at
`leaseUntil`, the time left read on the store's time when the call
starts: a handler still running then, retries included, is cancelled
and the call's outcome is unknown whatever it then returns or throws,
never retried, never `Completed` and never `Failed`.
Any other process that resumes the run before `leaseUntil` gets
`ExecutionConflictException` (`StepRunning`) and reports no unknown
outcome; after it, `StepOutcomeUnknown`, and reconciling is safe as
far as the lease goes: the owner calls the tool no more, but the other
system may still be working on what it sent. A write of a turn has the
same lease, and the `start` or `resume` that made the call does not wait
for it: it throws `StepOutcomeUnknown` at once when its turn would end
over the call. What a safe reconcile does with a "not found" is in
[durable steps](durable-steps.md#when-the-other-system-has-no-record-of-it).
Plainly:

- The lease is enforced by Kait's runtime through the store's time.
  The store reads `leaseUntil` for one thing: in a
  [leased run](#run-leases) it refuses `failStep` from a later lease
  with `StepRunning` until then, and takes `completeStep` at once. For
  any other run your own code that writes the store directly must wait
  until `leaseUntil` has passed before it records a failure.
- The deadline cancels the handler; it cannot stop what the tool
  started outside the process. Cancellation stops a handler at its
  next suspension point, and one that blocks its thread is not
  stopped at all. A tool whose remote side keeps acting after
  cancellation (a request already sent, a job already queued) can
  still take effect after the outcome was reported unknown, so for
  such a tool unknown means "may still land": make cancellation stop
  the effect, or reconcile by the idempotency key before acting on
  the unknown outcome. Give a tool a lease longer than it needs,
  retries included: the default is the agent's run timeout plus 30
  seconds, or 10 minutes and 30 seconds for an agent without a run
  timeout; set it per call with `callAfterApproval(..., lease = ...)`.
  A shorter `toolTimeoutMiddleware` ends the call first, with its own
  outcome.
- Steps started by 0.1.0-alpha.1 carry no lease: such a step left
  started is an unknown outcome at once, as before.

No column holds the lease, so the lease did not change the schema
and rows written by 0.1.0-alpha.1 stay readable
(`ApprovalLeaseTest`, `LeaseDeadlineTest`, `JdbcApprovalResumeTest`,
`ExecutionStoreContract`).

### Payloads

State, intent, result and error are opaque `JsonElement`s. Each row
stores them in an envelope, `{"format":1,...}`, and a row in another
format fails with an error that names the format; it is never
guessed. The store itself serializes no public Kait class: it keeps
the payloads it is given. The turns of the experimental `start` and
`resume` do put Kait's `Message` and `ToolCall` JSON into a paused
run's state, as turn format 6. This version also reads the formats 2 to 5
of earlier builds; an earlier build refuses format 6 with
KAIT-E138 instead of guessing, so a turn that this version started or
went on with needs a process of this version
([Two versions on one store](compatibility.md#two-versions-on-one-store)).
Version your own payloads inside them.

A payload comes back with every number spelled as it was given:
`19.90` is not `19.9`, and `1E+2` is not `100`. An approval is bound to
the spelling of the call's arguments, so a store that rewrites a number
makes an approved call another call. The JDBC store keeps payloads as
text; in a store of your own keep the text too, not a JSON column type
that normalizes numbers, as PostgreSQL's `jsonb` does with an exponent.
`ExecutionStoreContract` in kait-test checks it.

### Cancellation

A change cancelled while its SQL is running may or may not have
committed: the JDBC call is not interrupted, so the transaction can
commit after the caller saw the cancellation. Load the run to find
out.

- Repeating an identical `completeStep` or `failStep` is safe.
- A cancelled `startStep` that committed shows as
  `StepRecord.Started` although no call was made. The store cannot
  tell that apart from a crash after the call, so reconcile it like
  any unknown outcome.
- A cancelled `saveRun` or `requestApproval` that committed makes
  its retry conflict with `StaleVersion` or `ApprovalExists`.

The index `<prefix>runs_unfinished` covers the page of runs to
resume, so its cost follows the page and not the finished runs behind
it. A database `createSchema()` prepared before this index existed
gets it at the next start-up (building it blocks writes to the runs
table meanwhile) and no longer needs `<prefix>runs_by_status`; drop
that one when you like.

### Execution schema

Nine tables, `<prefix>runs`, `<prefix>steps`, `<prefix>approvals`,
`<prefix>run_leases`, the three run record tables and
`<prefix>run_configs` ([Run records](#run-records)) and
`<prefix>limit_totals` ([Totals of limits](#totals-of-limits)), and a
schema marker, `<prefix>schema`; the two tables of the
[file store](#files-in-jdbc) come after them. The
default prefix is `kait_`; pass `tablePrefix` for another one or a
schema-qualified one such as `app.kait_`. Call `createSchema()` at
start-up: it runs the statements below in one transaction and checks
the tables ([Schema checks](#schema-checks)). To manage them
yourself, take them from `store.schema`, and still call
`createSchema()`. From Java, open the store with
`new JdbcExecutionStore(dataSource, JdbcDialect.Sqlite)`, or with your
codec as the third argument, and call `createSchemaBlocking()`.
`migrateSchemaBlocking()` and `deleteFinishedRunsBlocking(before, limit)`
are there too, and `JdbcConversationStore` and `JdbcFileStore` open the
same way. Each change is one transaction that starts with an
`UPDATE ... WHERE version = ?` on the run row; a change to a leased
run first locks its row in `<prefix>run_leases`
([Run leases](#run-leases)).

SQLite:

```sql
CREATE TABLE IF NOT EXISTS kait_runs (
    run_id TEXT NOT NULL PRIMARY KEY,
    version INTEGER NOT NULL,
    status TEXT NOT NULL,
    payload TEXT NOT NULL,
    updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
    stop_request TEXT,
    stop_seen TEXT
);

CREATE TABLE IF NOT EXISTS kait_steps (
    run_id TEXT NOT NULL,
    step_id TEXT NOT NULL,
    step_version INTEGER NOT NULL,
    state TEXT NOT NULL,
    run_version INTEGER NOT NULL,
    payload TEXT NOT NULL,
    updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
    start_epoch INTEGER,
    tool TEXT,
    idempotency_key TEXT,
    outcome TEXT,
    output TEXT,
    PRIMARY KEY (run_id, step_id, step_version)
);

CREATE TABLE IF NOT EXISTS kait_approvals (
    run_id TEXT NOT NULL,
    approval_id TEXT NOT NULL,
    state TEXT NOT NULL,
    run_version INTEGER NOT NULL,
    payload TEXT NOT NULL,
    decided_by TEXT,
    decided_at TEXT,
    updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
    reference TEXT,
    edited_arguments TEXT,
    tenant TEXT,
    principal TEXT,
    expires_at INTEGER,
    note TEXT,
    PRIMARY KEY (run_id, approval_id)
);

CREATE TABLE IF NOT EXISTS kait_schema (
    name TEXT NOT NULL PRIMARY KEY,
    version INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS kait_run_leases (
    run_id TEXT NOT NULL PRIMARY KEY,
    mode TEXT NOT NULL,
    created INTEGER NOT NULL,
    epoch INTEGER NOT NULL,
    nonce TEXT,
    until_ms INTEGER NOT NULL,
    last_ms INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS kait_run_record_heads (
    run_id TEXT NOT NULL PRIMARY KEY,
    record_id TEXT NOT NULL UNIQUE,
    next_seq INTEGER NOT NULL,
    coverage TEXT NOT NULL,
    sealed INTEGER NOT NULL,
    format INTEGER NOT NULL DEFAULT 1,
    move_table INTEGER NOT NULL DEFAULT 1
);

CREATE TABLE IF NOT EXISTS kait_run_record_events (
    run_id TEXT NOT NULL,
    seq INTEGER NOT NULL,
    event_id TEXT NOT NULL,
    at_ms INTEGER NOT NULL,
    payload TEXT NOT NULL,
    PRIMARY KEY (run_id, seq),
    UNIQUE (run_id, event_id)
);

CREATE TABLE IF NOT EXISTS kait_run_record_aliases (
    run_id TEXT NOT NULL,
    kind TEXT NOT NULL,
    source_key TEXT NOT NULL,
    alias TEXT NOT NULL,
    PRIMARY KEY (run_id, kind, source_key),
    UNIQUE (run_id, alias)
);

CREATE TABLE IF NOT EXISTS kait_run_configs (
    config_id TEXT NOT NULL PRIMARY KEY,
    payload TEXT NOT NULL,
    created_ms INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS kait_limit_totals (
    limit_key TEXT NOT NULL PRIMARY KEY,
    used INTEGER NOT NULL,
    held INTEGER NOT NULL,
    CHECK (used >= 0 AND held >= 0)
);

CREATE INDEX IF NOT EXISTS kait_runs_unfinished ON kait_runs (run_id) WHERE status IN ('running', 'waiting');

CREATE UNIQUE INDEX IF NOT EXISTS kait_approvals_by_reference ON kait_approvals (reference);

CREATE INDEX IF NOT EXISTS kait_approvals_by_expiry ON kait_approvals (expires_at, run_id, approval_id);

CREATE INDEX IF NOT EXISTS kait_steps_by_key ON kait_steps (idempotency_key) WHERE length(idempotency_key) <= 512;

INSERT INTO kait_schema (name, version) VALUES ('execution_reads', 7) ON CONFLICT (name) DO NOTHING;

INSERT INTO kait_schema (name, version) VALUES ('execution', 7) ON CONFLICT (name) DO NOTHING;

CREATE TABLE IF NOT EXISTS kait_files (
    run_id TEXT NOT NULL,
    id TEXT NOT NULL,
    bytes INTEGER NOT NULL,
    saved_ms INTEGER NOT NULL,
    PRIMARY KEY (run_id, id)
);

CREATE TABLE IF NOT EXISTS kait_file_chunks (
    run_id TEXT NOT NULL,
    id TEXT NOT NULL,
    at INTEGER NOT NULL,
    bytes BLOB NOT NULL,
    PRIMARY KEY (run_id, id, at)
);

CREATE INDEX IF NOT EXISTS kait_files_by_saved ON kait_files (saved_ms, run_id, id);

INSERT INTO kait_schema (name, version) VALUES ('files', 1) ON CONFLICT (name) DO NOTHING;
```

PostgreSQL:

```sql
CREATE TABLE IF NOT EXISTS kait_runs (
    run_id TEXT NOT NULL PRIMARY KEY,
    version BIGINT NOT NULL,
    status TEXT NOT NULL,
    payload TEXT NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    stop_request TEXT,
    stop_seen TEXT
);

CREATE TABLE IF NOT EXISTS kait_steps (
    run_id TEXT NOT NULL,
    step_id TEXT NOT NULL,
    step_version INTEGER NOT NULL,
    state TEXT NOT NULL,
    run_version BIGINT NOT NULL,
    payload TEXT NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    start_epoch BIGINT,
    tool TEXT,
    idempotency_key TEXT,
    outcome TEXT,
    output TEXT,
    PRIMARY KEY (run_id, step_id, step_version)
);

CREATE TABLE IF NOT EXISTS kait_approvals (
    run_id TEXT NOT NULL,
    approval_id TEXT NOT NULL,
    state TEXT NOT NULL,
    run_version BIGINT NOT NULL,
    payload TEXT NOT NULL,
    decided_by TEXT,
    decided_at TEXT,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    reference TEXT,
    edited_arguments TEXT,
    tenant TEXT,
    principal TEXT,
    expires_at BIGINT,
    note TEXT,
    PRIMARY KEY (run_id, approval_id)
);

CREATE TABLE IF NOT EXISTS kait_schema (
    name TEXT NOT NULL PRIMARY KEY,
    version INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS kait_run_leases (
    run_id TEXT NOT NULL PRIMARY KEY,
    mode TEXT NOT NULL,
    created INTEGER NOT NULL,
    epoch BIGINT NOT NULL,
    nonce TEXT,
    until_ms BIGINT NOT NULL,
    last_ms BIGINT NOT NULL
);

CREATE TABLE IF NOT EXISTS kait_run_record_heads (
    run_id TEXT NOT NULL PRIMARY KEY,
    record_id TEXT NOT NULL UNIQUE,
    next_seq BIGINT NOT NULL,
    coverage TEXT NOT NULL,
    sealed INTEGER NOT NULL,
    format INTEGER NOT NULL DEFAULT 1,
    move_table INTEGER NOT NULL DEFAULT 1
);

CREATE TABLE IF NOT EXISTS kait_run_record_events (
    run_id TEXT NOT NULL,
    seq BIGINT NOT NULL,
    event_id TEXT NOT NULL,
    at_ms BIGINT NOT NULL,
    payload TEXT NOT NULL,
    PRIMARY KEY (run_id, seq),
    UNIQUE (run_id, event_id)
);

CREATE TABLE IF NOT EXISTS kait_run_record_aliases (
    run_id TEXT NOT NULL,
    kind TEXT NOT NULL,
    source_key TEXT NOT NULL,
    alias TEXT NOT NULL,
    PRIMARY KEY (run_id, kind, source_key),
    UNIQUE (run_id, alias)
);

CREATE TABLE IF NOT EXISTS kait_run_configs (
    config_id TEXT NOT NULL PRIMARY KEY,
    payload TEXT NOT NULL,
    created_ms BIGINT NOT NULL
);

CREATE TABLE IF NOT EXISTS kait_limit_totals (
    limit_key TEXT NOT NULL PRIMARY KEY,
    used BIGINT NOT NULL,
    held BIGINT NOT NULL,
    CHECK (used >= 0 AND held >= 0)
);

CREATE INDEX IF NOT EXISTS kait_runs_unfinished ON kait_runs (run_id) WHERE status IN ('running', 'waiting');

CREATE UNIQUE INDEX IF NOT EXISTS kait_approvals_by_reference ON kait_approvals (reference);

CREATE INDEX IF NOT EXISTS kait_approvals_by_expiry ON kait_approvals (expires_at, run_id, approval_id);

CREATE INDEX IF NOT EXISTS kait_steps_by_key ON kait_steps (idempotency_key) WHERE length(idempotency_key) <= 512;

INSERT INTO kait_schema (name, version) VALUES ('execution_reads', 7) ON CONFLICT (name) DO NOTHING;

INSERT INTO kait_schema (name, version) VALUES ('execution', 7) ON CONFLICT (name) DO NOTHING;

CREATE TABLE IF NOT EXISTS kait_files (
    run_id TEXT NOT NULL,
    id TEXT NOT NULL,
    bytes BIGINT NOT NULL,
    saved_ms BIGINT NOT NULL,
    PRIMARY KEY (run_id, id)
);

CREATE TABLE IF NOT EXISTS kait_file_chunks (
    run_id TEXT NOT NULL,
    id TEXT NOT NULL,
    at INTEGER NOT NULL,
    bytes BYTEA NOT NULL,
    PRIMARY KEY (run_id, id, at)
);

CREATE INDEX IF NOT EXISTS kait_files_by_saved ON kait_files (saved_ms, run_id, id);

INSERT INTO kait_schema (name, version) VALUES ('files', 1) ON CONFLICT (name) DO NOTHING;
```

### Moving version 4 execution tables

Version 5 adds the run lease table. `migrateSchema()` runs these
statements in one transaction, checks between them that the lease
table did not exist before and that it got exactly one row per run,
and moves the marker last; any failure rolls everything back. Every
stored run gets a row that marks it as created outside any lease, so
it keeps its behaviour and is never leased.

SQLite:

```sql
UPDATE kait_schema SET version = version WHERE name = 'execution';

ALTER TABLE kait_steps ADD COLUMN start_epoch INTEGER;

CREATE TABLE kait_run_leases (
    run_id TEXT NOT NULL PRIMARY KEY,
    mode TEXT NOT NULL,
    created INTEGER NOT NULL,
    epoch INTEGER NOT NULL,
    nonce TEXT,
    until_ms INTEGER NOT NULL,
    last_ms INTEGER NOT NULL
);

INSERT INTO kait_run_leases (run_id, mode, created, epoch, nonce, until_ms, last_ms) SELECT run_id, 'legacy', 1, 0, NULL, 0, 0 FROM kait_runs;

UPDATE kait_schema SET version = 5 WHERE name = 'execution' AND version = 4;
```

PostgreSQL:

```sql
LOCK TABLE kait_runs, kait_steps, kait_approvals, kait_schema IN ACCESS EXCLUSIVE MODE;

ALTER TABLE kait_steps ADD COLUMN start_epoch BIGINT;

CREATE TABLE kait_run_leases (
    run_id TEXT NOT NULL PRIMARY KEY,
    mode TEXT NOT NULL,
    created INTEGER NOT NULL,
    epoch BIGINT NOT NULL,
    nonce TEXT,
    until_ms BIGINT NOT NULL,
    last_ms BIGINT NOT NULL
);

INSERT INTO kait_run_leases (run_id, mode, created, epoch, nonce, until_ms, last_ms) SELECT run_id, 'legacy', 1, 0, NULL, 0, 0 FROM kait_runs;

UPDATE kait_schema SET version = 5 WHERE name = 'execution' AND version = 4;
```

### Moving version 5 execution tables

Version 6 adds the three run record tables. `migrateSchema()` runs
these statements in one transaction, after the ones above for older
tables, checks first that none of the three tables exists and then
that every run got exactly one head, and moves the marker last; any
failure rolls everything back. It runs the `INSERT` once per stored
run, with a new random record id and `sealed` 1 for a finished run.
A migrated run's record has coverage `legacyPrefixMissing` and no
events: what happened before the migration is not invented, and the
record starts with the next change.

SQLite:

```sql
UPDATE kait_schema SET version = version WHERE name = 'execution';

CREATE TABLE kait_run_record_heads (
    run_id TEXT NOT NULL PRIMARY KEY,
    record_id TEXT NOT NULL UNIQUE,
    next_seq INTEGER NOT NULL,
    coverage TEXT NOT NULL,
    sealed INTEGER NOT NULL
);

CREATE TABLE kait_run_record_events (
    run_id TEXT NOT NULL,
    seq INTEGER NOT NULL,
    event_id TEXT NOT NULL,
    at_ms INTEGER NOT NULL,
    payload TEXT NOT NULL,
    PRIMARY KEY (run_id, seq),
    UNIQUE (run_id, event_id)
);

CREATE TABLE kait_run_record_aliases (
    run_id TEXT NOT NULL,
    kind TEXT NOT NULL,
    source_key TEXT NOT NULL,
    alias TEXT NOT NULL,
    PRIMARY KEY (run_id, kind, source_key),
    UNIQUE (run_id, alias)
);

INSERT INTO kait_run_record_heads (run_id, record_id, next_seq, coverage, sealed) VALUES (?, ?, 0, 'legacyPrefixMissing', ?);

UPDATE kait_schema SET version = 6 WHERE name = 'execution' AND version = 5;
```

PostgreSQL:

```sql
LOCK TABLE kait_runs, kait_steps, kait_approvals, kait_schema IN ACCESS EXCLUSIVE MODE;

CREATE TABLE kait_run_record_heads (
    run_id TEXT NOT NULL PRIMARY KEY,
    record_id TEXT NOT NULL UNIQUE,
    next_seq BIGINT NOT NULL,
    coverage TEXT NOT NULL,
    sealed INTEGER NOT NULL
);

CREATE TABLE kait_run_record_events (
    run_id TEXT NOT NULL,
    seq BIGINT NOT NULL,
    event_id TEXT NOT NULL,
    at_ms BIGINT NOT NULL,
    payload TEXT NOT NULL,
    PRIMARY KEY (run_id, seq),
    UNIQUE (run_id, event_id)
);

CREATE TABLE kait_run_record_aliases (
    run_id TEXT NOT NULL,
    kind TEXT NOT NULL,
    source_key TEXT NOT NULL,
    alias TEXT NOT NULL,
    PRIMARY KEY (run_id, kind, source_key),
    UNIQUE (run_id, alias)
);

INSERT INTO kait_run_record_heads (run_id, record_id, next_seq, coverage, sealed) VALUES (?, ?, 0, 'legacyPrefixMissing', ?);

UPDATE kait_schema SET version = 6 WHERE name = 'execution' AND version = 5;
```

### Moving version 6 execution tables

Version 7 adds columns to four tables and two tables that belong to
no run. `migrateSchema()` runs these statements in one transaction,
after the ones above for older tables, and checks first that neither
of the two tables exists. It runs the `UPDATE` of a step once for each
step whose own payload names a tool, an idempotency key or an outcome,
checks that every one of them got it, and moves the marker last; any
failure rolls everything back.

SQLite:

```sql
UPDATE kait_schema SET version = version WHERE name = 'execution';

ALTER TABLE kait_runs ADD COLUMN stop_request TEXT;

ALTER TABLE kait_runs ADD COLUMN stop_seen TEXT;

ALTER TABLE kait_steps ADD COLUMN tool TEXT;

ALTER TABLE kait_steps ADD COLUMN idempotency_key TEXT;

ALTER TABLE kait_steps ADD COLUMN outcome TEXT;

ALTER TABLE kait_steps ADD COLUMN output TEXT;

ALTER TABLE kait_approvals ADD COLUMN note TEXT;

ALTER TABLE kait_run_record_heads ADD COLUMN format INTEGER NOT NULL DEFAULT 1;

ALTER TABLE kait_run_record_heads ADD COLUMN move_table INTEGER NOT NULL DEFAULT 1;

CREATE TABLE kait_run_configs (
    config_id TEXT NOT NULL PRIMARY KEY,
    payload TEXT NOT NULL,
    created_ms INTEGER NOT NULL
);

CREATE TABLE kait_limit_totals (
    limit_key TEXT NOT NULL PRIMARY KEY,
    used INTEGER NOT NULL,
    held INTEGER NOT NULL,
    CHECK (used >= 0 AND held >= 0)
);

UPDATE kait_steps SET tool = ?, idempotency_key = ?, outcome = ? WHERE run_id = ? AND step_id = ? AND step_version = ?;

CREATE INDEX IF NOT EXISTS kait_steps_by_key ON kait_steps (idempotency_key) WHERE length(idempotency_key) <= 512;

INSERT INTO kait_schema (name, version) VALUES ('execution_reads', 7) ON CONFLICT (name) DO UPDATE SET version = excluded.version;

UPDATE kait_schema SET version = 7 WHERE name = 'execution' AND version = 6;
```

PostgreSQL:

```sql
LOCK TABLE kait_runs, kait_steps, kait_approvals, kait_schema, kait_run_record_heads IN ACCESS EXCLUSIVE MODE;

ALTER TABLE kait_runs ADD COLUMN stop_request TEXT;

ALTER TABLE kait_runs ADD COLUMN stop_seen TEXT;

ALTER TABLE kait_steps ADD COLUMN tool TEXT;

ALTER TABLE kait_steps ADD COLUMN idempotency_key TEXT;

ALTER TABLE kait_steps ADD COLUMN outcome TEXT;

ALTER TABLE kait_steps ADD COLUMN output TEXT;

ALTER TABLE kait_approvals ADD COLUMN note TEXT;

ALTER TABLE kait_run_record_heads ADD COLUMN format INTEGER NOT NULL DEFAULT 1;

ALTER TABLE kait_run_record_heads ADD COLUMN move_table INTEGER NOT NULL DEFAULT 1;

CREATE TABLE kait_run_configs (
    config_id TEXT NOT NULL PRIMARY KEY,
    payload TEXT NOT NULL,
    created_ms BIGINT NOT NULL
);

CREATE TABLE kait_limit_totals (
    limit_key TEXT NOT NULL PRIMARY KEY,
    used BIGINT NOT NULL,
    held BIGINT NOT NULL,
    CHECK (used >= 0 AND held >= 0)
);

UPDATE kait_steps SET tool = ?, idempotency_key = ?, outcome = ? WHERE run_id = ? AND step_id = ? AND step_version = ?;

CREATE INDEX IF NOT EXISTS kait_steps_by_key ON kait_steps (idempotency_key) WHERE length(idempotency_key) <= 512;

INSERT INTO kait_schema (name, version) VALUES ('execution_reads', 7) ON CONFLICT (name) DO UPDATE SET version = excluded.version;

UPDATE kait_schema SET version = 7 WHERE name = 'execution' AND version = 6;
```

### Deleting finished runs

`JdbcExecutionStore` keeps every run until you delete it. `deleteFinishedRuns`
removes the finished runs last changed before an instant, the oldest
change first and at most `limit` in one transaction, each with its
steps, approvals, lease row and [run record](#run-records), and returns
how many went. Run it from a job of your own and call it again while it
returns `limit`:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/stores/jdbc/DeleteFinishedRuns.kt#delete-finished-runs -->
```kotlin
val before = Instant.now().minus(Duration.ofDays(30)) // longer than a client may retry a run id
do {
    val deleted = store.deleteFinishedRuns(before, limit = 500)
} while (deleted == 500)
```

- A run that is `Running` or `Waiting` is never touched, whatever its
  age. Finish an abandoned one first: a turn whose approvals expired
  with `finishExpiredTurns`, any other run with
  [`finishRun`](durable-steps.md#finishing-a-run).
- A run finished with `finishRun(evenWithStartedSteps = true)` is a
  finished run like any other, so its started step goes with it, and
  that was the only record of a write that may have landed.
- A deleted run id is a new run to the next `start`, `runScope` or
  `recordedWrite`: its steps run again, and its versions start from 1.
  The step records are what keeps work from running twice, so choose an
  instant further back than the last retry or resume with a run's id can
  come, and never delete a run a process still holds.
- A finished run stays while its run lease is held. The run of a [child
  agent](guide/delegation.md) stays until the run above it is finished,
  because a resume of that run still reads the child's answer; a later
  call deletes both.
- The age is `updated_at`, the database's time of the run's last change,
  also in a store given a `clock`. On SQLite it is in whole seconds, and
  a run changed in the second of the instant stays.
- The records of `Idempotency-Key` headers
  ([`idempotencyKeys`](guide/ktor.md#when-a-client-asks-twice) of
  `kaitTurns`) are finished runs whose ids start with
  `kait-idempotency-`: two for each start with a key, and one that holds
  the answer as text once the turn ended. They go like any other, and the
  key is new after that, so keep them longer than a client may send a
  request again.
- Each call reads the finished runs by age. Kait creates no index for
  it; with many runs add one:
  `CREATE INDEX kait_runs_finished ON kait_runs (updated_at, run_id) WHERE status = 'finished'`.

`InMemoryExecutionStore` has no such function: it evicts finished runs
itself. Tested on SQLite and PostgreSQL in `SqliteFinishedRunsTest` and
`PostgresFinishedRunsTest`.

### Totals of limits

[A limit over every run](production.md#a-limit-over-every-run)
(`limitTotal`, `budgetMiddleware` with a `key`) has one row for each key
in `<prefix>limit_totals`: what is `used`, and what started steps `held`.
Read one with `store.limitTotal(key)`.

Kait deletes no total. Delete the rows of old periods in a job of your
own, and leave those that hold something: `DELETE FROM kait_limit_totals
WHERE limit_key LIKE 'refund-cents/%/2026-11-%' AND held = 0`.

An amount can stay held with no step that will end it: a process of
0.2.0-alpha.2 recorded the end of the step, or deleted its run. The total
is then too high, so calls are refused that would fit when that step had
failed. Once no run counts toward the key, set what is used by hand:
`UPDATE kait_limit_totals SET used = 6000, held = 0 WHERE limit_key =
'refund-cents/customer-7/2026-12-24'`.

`deleteFinishedRuns` moves what a step without an end holds to `used`.
`InMemoryExecutionStore` keeps its totals as long as the store lives.

A store of your own counts when it does this; `ExecutionStoreContract`
has the cases, and passes a store that throws KAIT-E249 instead:

- `startStep` reads the intent's field `limits`, a list of `{"name",
  "key", "amount", "max"}`. It holds each amount in the change that
  records the start, and refuses the start with
  `ExecutionConflictReason.LimitReached` when `used + held + amount`
  would pass `max`. A null `max` beside an `approvalId` always fits.
- `completeStep` moves the amounts to `used` and `failStep` drops them,
  once, in the change that records the end.
- `addToLimitTotal(key, amount)` adds to `used` in one change. On
  PostgreSQL that change runs at read committed whatever level the
  session has, as the start and the end of a step and the deletion of
  finished runs do: under repeatable read or serializable the database
  aborts a writer whose row another transaction changed first, and
  the writers of one busy total then abort each other past the store's
  five tries; at read committed each waits for the one before it. The
  session's level is put back afterwards
  (`PostgresRepeatableReadExecutionStoreContractTest`,
  `PostgresSerializableExecutionStoreContractTest`).

### Run leases

Experimental. `JdbcExecutionStore` and `InMemoryExecutionStore`
implement `RunLeases` ([durable steps](durable-steps.md#run-leases)).
In the JDBC store every run id has one row in `<prefix>run_leases`:

| Column | Holds |
|---|---|
| `mode` | `legacy` for a run created outside any lease, which keeps the behaviour of an execution store and is never leased; `leased` for a run created inside a lease, or an id a lease reserved before the run was created |
| `created` | 1 once the run row was created; a leased id whose run row is gone is never leased or created again (`RunNotFound`) |
| `epoch` | the number of the last lease, one higher for each; kept when a lease ends |
| `nonce` | a random value of the live lease, null when none; it never leaves the store and the worker holding it, and no message or log names it |
| `until_ms` | the end of the lease, in milliseconds on the database's time; the lease has ended when that time is reached |
| `last_ms` | the latest database time any lease operation read for this run; time read later is never taken as earlier |

Lease operations read the database's time, `clock_timestamp()` on
PostgreSQL (the time when it is read, after the locks, unlike
`CURRENT_TIMESTAMP`) and the host's time on SQLite, also when the
store was given a `clock`. A change to a leased run locks the lease
row first, then the run, step and approval rows, checks the lease
before anything else, including an identical repeat, and checks the
time again just before it commits: a change that waited past the end
of its lease rolls back. Taking, renewing and giving up a lease never
change the run's version. On PostgreSQL a lease transaction waits at
most 10 seconds for a lock or a statement; give the data source a pool
whose connection timeout is below 10 seconds as well.

Every new turn is leased, so an agent with a `JdbcExecutionStore` renews
one lease for each turn at work, every 10 seconds, whatever the turn waits
for. A renewal holds a connection for one short transaction and runs on
a thread of its own, not on the store's `dispatcher`, so a dispatcher
whose threads are all busy does not stop it. A turn that
gets none for 29 seconds loses its lease, and its caller gets KAIT-E126
`StaleVersion`.

A run created outside any lease cannot be leased while workers may
run it: two workers, one checking leases and one not, would share it.
To enrol such runs, stop every worker, then change their rows:

```text
UPDATE kait_run_leases SET mode = 'leased', epoch = 0 WHERE run_id = ?
```

A step such a run left started has no lease number, so every later
lease reports it unknown; it is never entered again. Approval steps
keep the lease in their intent.

### Wrapping a store

`RunLeases`, `RunRecords`, `RunStops` and `FileStoreProvider` are optional: the
runtime looks at the store object it was given and uses each one only if
that object implements it. A class written as `ExecutionStore by inner` implements
`ExecutionStore` and nothing else, whatever `inner` can do, and nothing
fails when you pass it. Without `RunLeases` Kait logs a WARN, once for
each agent built, when the agent has a write tool; nothing tells of the
rest. It loses:

- without `RunLeases`, the check of the run's lease before a step's
  block, a tool's handler and each retry. A worker whose lease ended
  can then still make a write while another worker continues the run, so
  two workers can run the same write. New turns run without a lease, so
  a second `resume` of a turn at work is not refused before it asks the
  model, and `recoverTurns` refuses the store (KAIT-E220);
- without `RunRecords`, everything the agent records. The record the
  wrapped store keeps then holds only that store's own changes, such as
  a step started or completed, and no model call, tool call, retry or
  failure. When a `resume` with the store itself continues such a run,
  its record holds what happens from then on, and leaves out a
  delegation that began before.

Without `RunStops` it takes no request to stop a run: `stopRun` fails
with KAIT-E252. A request another process stored is still kept by the
wrapped store, which refuses the run's next step; its agent, which
cannot read the request, then fails with KAIT-E126 `StopRequested` and
the run stays open.

Without `FileStoreProvider` it loses the file store of the store it
wraps, and that is not silent: an agent with no `fileStore` of its own
refuses its first file with KAIT-E247
([Which file store an agent uses](#which-file-store-an-agent-uses)).

Only an agent with [child agents](guide/delegation.md) needs leases to
be built at all, so it alone is refused, with KAIT-E216. So a wrapper
implements every optional interface of the store it wraps and forwards
it:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/stores/wrapper/NotifyingStore.kt#wrapped-store -->
```kotlin
import dev.ryvn.kait.FileStore
import dev.ryvn.kait.FileStoreProvider
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.RunStops
import kotlinx.serialization.json.JsonElement

/** Tells [onFinished] of each run saved as finished and forwards every call: leases, run records, stop requests and the file store included. */
class NotifyingStore(
    private val inner: JdbcExecutionStore,
    private val onFinished: (runId: String) -> Unit,
) : RunRecords by inner, RunLeases, RunStops, FileStoreProvider {
    override suspend fun saveRun(runId: String, status: RunStatus, state: JsonElement, expectedVersion: Long): Long =
        inner.saveRun(runId, status, state, expectedVersion)
            .also { if (status == RunStatus.Finished) onFinished(runId) }

    override suspend fun <T> withRunLease(runId: String, block: suspend () -> T): T = inner.withRunLease(runId, block)

    override suspend fun checkRunLease(runId: String) = inner.checkRunLease(runId)

    override suspend fun requestStop(runId: String, by: String, reason: String?, resumable: Boolean) =
        inner.requestStop(runId, by, reason, resumable)

    override suspend fun stopRequest(runId: String) = inner.stopRequest(runId)

    override val fileStore: FileStore get() = inner.fileStore
}
```

Kotlin can delegate one of these interfaces with `by`, because they
share the members of `ExecutionStore`, so the two functions of
`RunLeases` and the two of `RunStops` are written out. The file store is
one line: `override val fileStore: FileStore get() = inner.fileStore`. A
store you write yourself is the same: implement the optional interfaces
it can keep, and say in its documentation which it does not.

### Stop requests

Experimental. `JdbcExecutionStore` and `InMemoryExecutionStore`
implement `RunStops`: `requestStop` stores a request to stop a run and
`stopRequest` reads it, also once the run is finished. Use
[`stopRun`](durable-steps.md#stopping-a-run), which reaches child
agents' runs too. The request is a column of the run's row
(`stop_request`, and `stop_seen` once the run stopped for it), written
without a run lease and without moving the run's version. A store of
your own implements it when it does this; `ExecutionStoreContract` has
the cases and runs them on a store that is a `RunStops`:

- The first request stays, except that one that finishes the run
  replaces a resumable one, and any request replaces a resumable one
  the run has seen.
- `startStep` refuses with `StopRequested`, in its own transaction,
  while the run has a request that finishes it or one it has not seen.
- `saveRun` marks the request seen, in the same change, when the state
  has its id at `stop.id`, or when a resumable request meets the status
  `Waiting`. A resumable request on a waiting run is seen at once.

### Run records

Experimental. `JdbcExecutionStore` and `InMemoryExecutionStore`
implement `RunRecords`: `runRecord(runId)` returns what happened to a
run in one JSON object
([durable steps](durable-steps.md#what-happened-to-this-run)). In the
JDBC store a record lives in three tables, and the configurations that
runs worked under in a fourth:

| Table | Holds |
|---|---|
| `<prefix>run_record_heads` | one row per run: `record_id`, a random id; `next_seq`, the sequence the next event gets; `coverage`, `fromCreation` or, for a run migrated from version 5, `legacyPrefixMissing`; `sealed`, 1 once the run finished |
| `<prefix>run_record_events` | one row per event: `seq` from 0 with no gap, `event_id` (random, or the id `appendRunEvent` was given), `at_ms` on the store's time and `payload`, the event's kind and fields as JSON |
| `<prefix>run_record_aliases` | the private map from a step's id and version, an approval's id, a tool call's operation id, which holds the run id, or a hash of a tool and its idempotency key to the alias an event shows (`o1`, `a1`, `k1`); `runRecord` never returns it |
| `<prefix>run_configs` | one row per configuration, for all runs: `config_id`, the SHA-256 a `config.used` event shows, and `payload`, the manifest that [`runConfigurations`](durable-steps.md#which-configuration-a-run-worked-under) returns |

A change the store makes, from `saveRun` to a lease taken or given up,
writes its events in its own transaction: each event is one `INSERT`
into the events table and the head's `next_seq` moves once per change,
an alias seen for the first time adds one `INSERT`, and on SQLite the
head is locked with one more `UPDATE`. The head is the last row a
transaction locks, after the lease, run, step and approval rows, so a
change and its events commit or roll back together, and two writers
get sequences one after the other even with equal times. An event the
runtime records through `appendRunEvent` is a transaction of its own
with the same writes, after the lease check every change of a leased
run makes. The agent records each event of its own that way, so a
plain read tool call adds six such transactions, a model call four,
and each `start`, `resume` or run scope that does something one, which
writes the row of its configuration when no run had it yet. The saves
of the run itself come on top. `runRecord` reads the head
and the events below its `next_seq` in one repeatable read on
PostgreSQL, so a reader sees a committed prefix and never an event of
a change still running.

The rows stay as long as the run's rows do, and
[`deleteFinishedRuns`](#deleting-finished-runs) deletes them with the
run; only a configuration stays, as other runs may have it too. A run
created again under the id of a run deleted with SQL replaces
the old record. A record is full at 100,000 events: a change that would
record one more is refused with `IllegalStateException`, except the end
of work already started. A started step can still be completed, failed or
reconciled and the run can still be finished, each with its event, and a
run lease is taken or given up without one. When
the record fills up while a tool call with a step runs, that step and the
call's outcome are what the call ended with, and only the call's own end
events are missing from the record. The end event of a delegation that a
`resume` refused is missing from a full record as well. The next model
call of the turn is refused. So end the started steps, finish the run and
continue under a new run id
([what can stay started](limitations.md#storage)). The in-memory store
keeps a record with its run, under the same lock, and drops it when it
evicts the run. Tested in `RunRecordsContract`
(`gradle/run-records-contract`) on both stores, and in
`JdbcRunRecordsContract` on SQLite and PostgreSQL.

## File store

Experimental. This section is about the storage and the agent's choice
of a store; [Files](guide/files.md) is the page for a tool that hands a
file over and an application that reads it.

A file store keeps the bytes of files a run produced, outside the
messages and the step records. A file is named by a `FileContentPart`:
its `id` (the SHA-256 of its bytes in lower-case hex), its length in
`bytes`, a `mediaType`, an optional `name`, and the `run` that owns it.
The part is small and is what gets stored and sent; the bytes are in the
file store under the pair (run id, id).

| Deployment | Store |
|---|---|
| Tests, examples, one process that may lose files on restart | `InMemoryFileStore(maxBytes)` in kait-core: 256 MiB by default (a number chosen, not measured). Over it, the files of finished runs go, the longest finished first; with only unfinished runs the save is refused and nothing is forgotten |
| One machine, or several instances on one database | `JdbcFileStore(dataSource, dialect, tablePrefix)` in kait-store-jdbc |
| Object storage | a `FileStore` of your own; see [Writing a file store](#writing-a-file-store) |

### Which file store an agent uses

The builder's `fileStore` says where an agent keeps its files. Without
it the agent follows its execution store, so an application that has
one decides nothing:

| The builder has | Files are kept in |
|---|---|
| `fileStore = ...` | that store, whatever the execution store |
| no `executionStore` | an `InMemoryFileStore` of the agent's own |
| an `executionStore` that is a `FileStoreProvider` | that store's `fileStore`: for `JdbcExecutionStore` a `JdbcFileStore` over the same data source, dialect and prefix, whose tables `createSchema()` made; for `InMemoryExecutionStore` an `InMemoryFileStore` of its own |
| any other `executionStore` | nowhere: the first file is refused with KAIT-E247, which names the line to add |

The store is chosen at the first file, not when the agent is built, so
building an agent opens no connection. `InMemoryExecutionStore` tells
its file store when a run is finished, so that run's files are the
first to go when room is needed, and deletes a run's files when it
evicts the run. An execution store compiled against 0.2.0-alpha.2 is
"any other": it loads and runs turns as before, and needs `fileStore`
set beside it (`CompiledConsumerTest`). A store that wraps another
forwards the file store with one line, see
[Wrapping a store](#wrapping-a-store). Tested in `AgentFileStoreTest`.

A child agent (`childAgent`) that sets no `fileStore` keeps its files in
its parent's file store, as it shares the parent's execution store, so
the parent's caller reaches a file a child's tool kept. A child with a
`fileStore` of its own keeps them there, and the parent does not open
them. A child without one that is given to two parents with different
file stores is refused when the second parent is built (KAIT-E216). An
agent without an execution store tells its in-memory file store when a
run ends, so the files of ended runs are the first to go. The agent's
manifest names the kind of its file store in `stores.files`
(`ToolFileTest`, `FileLifeTest`).

### The nine rules

`FileStore` has four functions, `save`, `open`, `delete` and `saved`.
Every store keeps these rules, and `FileStoreContract` in kait-test
checks them:

1. A save is whole or absent. No reader gets the first half of a file,
   also when the save is cancelled or the storage fails half way.
2. Saving a file the run already has changes nothing and is no error.
   The first save wins, and the content is not read again.
3. The content is a function, because a store may read it more than
   once. The bytes must be exactly as long as the part says and have
   its SHA-256; anything else is an `IllegalArgumentException` and
   nothing is stored.
4. The key is the run and the id. The same bytes under two runs are two
   files, and deleting one leaves the other.
5. `open` of a file that is not kept returns null. A failure of the
   storage is an exception, never null.
6. `open` returns the bytes that were saved, and two readers at once
   each get all of them.
7. `delete` can be repeated and returns how many files there were.
   After it `open` returns null, and the same file can be saved again.
8. `saved` lists every file saved before an instant once, oldest first,
   over pages of any size, also while other files come and go.
9. Run ids and file ids are data. A store never builds a path, a key or
   a statement from their text.

### Files in JDBC

`JdbcFileStore` keeps a file as one row in `<prefix>files` and its bytes
in `<prefix>file_chunks`, in rows of 1 MiB, so that neither a save nor a
read holds a file in memory whole. A save is one transaction. `open`
reads each row of bytes on a connection of its own, so a slow reader
holds no connection; give the store a pooled data source. A file that
is deleted while it is read ends that read with an `IOException`.

A save holds its transaction while it reads the content. SQLite has one
writer, so there every other write to the database file waits for a
save, the execution store's writes included: hand `save` content that is
already local, such as a file on disk. On PostgreSQL other saves go on
meanwhile (`SqliteFileStoreTest`, `PostgresFileStoreTest`).

Measured once, on one machine, with the unpooled data sources of the
tests: a JVM with a 256 MiB heap served eight downloads of one file at
once, each of them whole, for every size tried, 64 MiB to 16 GiB, on
SQLite and on PostgreSQL. The size of the file did not decide it: eight
downloads of a 1 GiB file also ran in a 64 MiB heap and ran out of
memory in a 32 MiB heap. No larger file and no other number of
downloads was tried.

`createSchema()` of `JdbcExecutionStore` makes the two tables with the
execution tables, under the same prefix, and adds the marker row
`('files', 1)`; so does `migrateSchema()` for tables an earlier version
made. A user of the JDBC execution store has nothing more to call.
Neither makes them beside execution tables a later version made.
`JdbcExecutionStore.schema` is one text for all of it: it holds the
statements of the file tables after those of the execution tables, so a
migration tool that applies it makes everything `createSchema()` makes
and the first file is kept at once (`SqliteFileStoreTest`,
`PostgresFileStoreTest`). `JdbcFileStore.schema` has the file statements
alone, for a `JdbcFileStore` without an execution store, which has its
own `createSchema()`.
A store whose tables are missing throws KAIT-E217 on first use, and the
message names the three calls.

SQLite:

```sql
CREATE TABLE IF NOT EXISTS kait_schema (
    name TEXT NOT NULL PRIMARY KEY,
    version INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS kait_files (
    run_id TEXT NOT NULL,
    id TEXT NOT NULL,
    bytes INTEGER NOT NULL,
    saved_ms INTEGER NOT NULL,
    PRIMARY KEY (run_id, id)
);

CREATE TABLE IF NOT EXISTS kait_file_chunks (
    run_id TEXT NOT NULL,
    id TEXT NOT NULL,
    at INTEGER NOT NULL,
    bytes BLOB NOT NULL,
    PRIMARY KEY (run_id, id, at)
);

CREATE INDEX IF NOT EXISTS kait_files_by_saved ON kait_files (saved_ms, run_id, id);

INSERT INTO kait_schema (name, version) VALUES ('files', 1) ON CONFLICT (name) DO NOTHING;
```

PostgreSQL:

```sql
CREATE TABLE IF NOT EXISTS kait_schema (
    name TEXT NOT NULL PRIMARY KEY,
    version INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS kait_files (
    run_id TEXT NOT NULL,
    id TEXT NOT NULL,
    bytes BIGINT NOT NULL,
    saved_ms BIGINT NOT NULL,
    PRIMARY KEY (run_id, id)
);

CREATE TABLE IF NOT EXISTS kait_file_chunks (
    run_id TEXT NOT NULL,
    id TEXT NOT NULL,
    at INTEGER NOT NULL,
    bytes BYTEA NOT NULL,
    PRIMARY KEY (run_id, id, at)
);

CREATE INDEX IF NOT EXISTS kait_files_by_saved ON kait_files (saved_ms, run_id, id);

INSERT INTO kait_schema (name, version) VALUES ('files', 1) ON CONFLICT (name) DO NOTHING;
```

A file lives as long as its run.
[`deleteFinishedRuns`](#deleting-finished-runs) deletes the files of
each run it deletes, in the same transaction, when the file tables are
in its database under its prefix; a stop between the two leaves both.
Files in another store stay, and so do the files of a run that the
released 0.2.0-alpha.2 deletes: that version does not know the tables.
A process of it that is running resumes the runs of such a database and
finishes them as before (`TwoVersionTest`). For those, run
`deleteUnnamedFiles(executionStore, fileStore, savedBefore)` of
kait-core after `deleteFinishedRuns`: it removes the files of runs that
are gone from the execution store and the files a finished run does not
name, and leaves every file of a run that is not finished. A stop
between the two calls leaves files of runs that are gone, which the next
call removes (`SqliteFilesOfDeletedRunsTest`,
`PostgresFilesOfDeletedRunsTest`). See
[how long a file is kept](guide/files.md#how-long-a-file-is-kept).

Tested on SQLite and PostgreSQL in `SqliteFileStoreContractTest`,
`PostgresFileStoreContractTest`, `SqliteFileStoreTest`,
`PostgresFileStoreTest` (a connection lost before each statement of a
save and at its commit), `SqliteFilesOfDeletedRunsTest` and
`PostgresFilesOfDeletedRunsTest`.

### Writing a file store

Object storage fits the rules when one upload is one object that is
visible only once it is complete. The example is written against a
small interface that stands for your client:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/stores/files/ObjectFileStore.kt#bucket -->
```kotlin
import java.io.InputStream

/** What the store below needs from an object storage client; yours has these under other names. */
interface Bucket {
    /** Uploads one object, visible only once the whole upload ended; false, and nothing changed, when the key is taken. */
    fun putIfAbsent(key: String, content: InputStream, runId: String, savedAt: Instant): Boolean

    fun exists(key: String): Boolean

    fun get(key: String): InputStream?

    fun delete(key: String): Boolean

    fun list(prefix: String): List<StoredObject>
}

class StoredObject(val key: String, val runId: String, val savedAt: Instant)
```

The store checks first whether the file is there (rule 2), hashes the
bytes on their way up and fails the upload at its last byte when they
are not the bytes the part names or the save was cancelled (rules 1 and
3), and never puts the text of a run id into a key (rule 9):

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/stores/files/ObjectFileStore.kt#object-file-store -->
```kotlin
import dev.ryvn.kait.FileContentPart
import dev.ryvn.kait.SavedFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.time.Clock

class ObjectFileStore(private val bucket: Bucket, private val clock: Clock = Clock.systemUTC()) : FileStore {

    override suspend fun save(runId: String, file: FileContentPart, content: () -> InputStream): Unit = withContext(Dispatchers.IO) {
        val job = coroutineContext.job
        if (bucket.exists(key(runId, file.id))) return@withContext
        content().use { bytes ->
            bucket.putIfAbsent(key(runId, file.id), Checked(bytes, file, job), runId, clock.instant())
        }
    }

    override suspend fun open(runId: String, id: String): InputStream? = withContext(Dispatchers.IO) {
        if (isId(id)) bucket.get(key(runId, id)) else null
    }

    override suspend fun delete(runId: String, ids: Set<String>?): Int = withContext(Dispatchers.IO) {
        val keys = ids?.filter(::isId)?.map { key(runId, it) } ?: bucket.list(prefix(runId)).map { it.key }
        keys.count { bucket.delete(it) }
    }

    override suspend fun saved(before: Instant, after: SavedFile?, limit: Int): List<SavedFile> = withContext(Dispatchers.IO) {
        val order = compareBy<SavedFile>({ it.savedAt }, { it.runId }, { it.id })
        bucket.list("")
            .map { SavedFile(it.runId, it.key.substringAfter('/'), it.savedAt) }
            .filter { it.savedAt < before && (after == null || order.compare(it, after) > 0) }
            .sortedWith(order)
            .take(limit)
    }

    // The run id is hashed: its text never becomes part of a key.
    private fun prefix(runId: String): String = hex(MessageDigest.getInstance("SHA-256").digest(runId.toByteArray())) + "/"

    private fun key(runId: String, id: String): String = prefix(runId) + id

    private fun isId(id: String): Boolean = id.length == 64 && id.all { it in '0'..'9' || it in 'a'..'f' }
}

/** Fails the upload at its last byte when the bytes are not the ones the part names, or the save was cancelled. */
private class Checked(private val bytes: InputStream, private val file: FileContentPart, private val job: Job) : InputStream() {
    private val digest = MessageDigest.getInstance("SHA-256")
    private var count = 0L

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val read = bytes.read(buffer, offset, length)
        if (read > 0) {
            digest.update(buffer, offset, read)
            count += read
            require(count <= file.bytes) { "The content of file ${file.id} is longer than its ${file.bytes} bytes. Pass the bytes the part was made from." }
        }
        if (read < 0) {
            require(count == file.bytes && hex(digest.digest()) == file.id) {
                "The content of file ${file.id} is not the ${file.bytes} bytes with that SHA-256. Pass the bytes the part was made from."
            }
            if (!job.isActive) throw CancellationException("The save was cancelled.")
        }
        return read
    }
}

private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
```

`saved` here reads the whole listing for each page. That is enough for
a sweep that runs once a day over thousands of files; with more, keep
an index of (time, run, id) beside the objects.

Run the contract against it. `createStore` must return a store over
new, empty storage each time:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/stores/files/ObjectFileStoreTest.kt#contract-test -->
```kotlin
import dev.ryvn.kait.test.FileStoreContract

class ObjectFileStoreContractTest : FileStoreContract() {
    private lateinit var bucket: Bucket

    override fun createStore(clock: Clock): FileStore {
        bucket = MemoryBucket()
        return ObjectFileStore(bucket, clock)
    }

    override fun openSameStorage(clock: Clock): FileStore = ObjectFileStore(bucket, clock)
}
```

The contract cannot make your storage fail, so add one test of your
own that an upload the storage fails half way leaves no file:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/stores/files/ObjectFileStoreTest.kt#own-test -->
```kotlin
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.IOException

@Test
fun `an upload the storage fails half way leaves no file`(): Unit = runBlocking {
    val bucket = MemoryBucket()
    val bytes = ByteArray(100_000) { it.toByte() }
    val id = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    val file = FileContentPart(id, bytes.size.toLong(), "application/octet-stream")

    bucket.failAfterBytes = 50_000
    assertThrows(IOException::class.java) {
        runBlocking { ObjectFileStore(bucket).save("run-1", file) { ByteArrayInputStream(bytes) } }
    }

    assertNull(ObjectFileStore(bucket).open("run-1", id))
}
```

## Schema checks

Both stores write their marker row, `('conversation', 2)` or
`('execution', 7)`, once. The execution store writes a second one,
`('execution_reads', 7)`: the oldest version whose code may use the
tables. Within the same transaction `createSchema()` checks three
things:

- The marker row says this release's schema version: 2 for the
  conversation tables, 7 for the execution tables. Execution tables of a
  later version are used as they are when their `execution_reads` row
  says that this version may. Conversation
  version 2 adds the high-water table. Execution version 2
  is the first whose durable step intents carry a `boundTo` hash
  ([Binding a step to its input](durable-steps.md#binding-a-step-to-its-input));
  version 3 adds `run_version` to the approvals table, the run version
  that requested each approval, which orders a run's approvals as
  `callAfterApproval` reads them; version 4 adds the approval columns
  `reference`, `edited_arguments`, `tenant`, `principal` and
  `expires_at`, with an index on the reference and one on the expiry;
  version 5 adds the `<prefix>run_leases` table and the steps column
  `start_epoch` ([Run leases](#run-leases)); version 6 adds the three
  run record tables ([Run records](#run-records)); version 7 adds the
  steps columns `tool`, `idempotency_key`, `outcome` and `output`, the
  stop request of a run, the note of an approval, the format of a run
  record, and the tables of run configurations and of
  [totals of limits](#totals-of-limits).
  Conversation tables that say 1 and execution tables that say 1 to 6
  are refused. With an execution marker row, `createSchema()`
  checks the marker and the tables before it creates anything. The conversation store creates its tables only
  when there is no marker row, and then refuses a conversation table
  that is already there: the versions of conversations deleted from
  it are unknown. With a marker row it creates nothing, so a missing
  high-water table is refused, not made again empty.
- Every table has the columns this version reads and writes. It
  selects them with `WHERE 1 = 0`, so a table made by another version
  or by hand, for example a runs table without `updated_at`, fails
  here and not on the first write.
- The two conversation tables have `conversation_id` as their key. An
  `INSERT ... SELECT ... WHERE 1 = 0 ON CONFLICT (conversation_id) DO
  NOTHING` writes no row and fails without it.

Any failure throws `KaitConfigurationException` KAIT-E217, which
names the table and the expected columns, key or version, and the
transaction rolls back, so nothing is created. Beyond the conversation
keys, the check covers column names only, not their types, other keys
or indexes.

On SQLite `createSchema()` and `migrateSchema()` wait while another
connection is writing, up to the busy timeout on each of at most five
tries. Then they throw the driver's `SQLITE_BUSY`, and nothing was
changed (`SqliteLockContentionTest`).

Conversation tables of version 1 have a migration,
`JdbcConversationStore.migrateSchema()`; see
[Moving version 1 tables](#moving-version-1-tables). Execution tables
of version 3 to 6 have one too:
`JdbcExecutionStore.migrateSchema()`, which the KAIT-E217 for them
names. Which processes to stop before it and when to call it:
[Upgrading JDBC tables](compatibility.md#upgrading-jdbc-tables).
In one transaction, under an exclusive lock,
it moves version 3 tables to version 4: it adds the five approval
columns, fills them for the approvals already stored (tenant,
principal and expiry from the stored approval, and a new reference
for each), creates the two indexes and moves the marker to 4. It then
moves version 4 tables to version 5 with the statements in
[Moving version 4 execution tables](#moving-version-4-execution-tables),
version 5 tables to version 6 with those in
[Moving version 5 execution tables](#moving-version-5-execution-tables)
and version 6 tables to version 7 with those in
[Moving version 6 execution tables](#moving-version-6-execution-tables).
Every run, step and approval stays as it was. On tables already at
version 7 it fills the columns that a process of 0.2.0-alpha.2 left
empty and changes nothing else. It runs Kotlin, not only SQL, because each
reference comes from a secure random source: a migration tool that
manages your other tables cannot run it from `store.schema`. Execution
tables of version 1 or 2 have no migration: change them yourself, or
pass another `tableName` or `tablePrefix` to start new ones. Tested in
`JdbcExecutionStoreContract`, `JdbcConversationStoreContract`,
`SqliteConversationVersionsTest` and `PostgresConversationVersionsTest`,
on SQLite and on PostgreSQL.
