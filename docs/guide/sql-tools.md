# SQL tools

`kait-tools-sql` (experimental) lets the model read a SQLite database
through three tools: list the tables, describe one, run a SELECT.

> **Note:** It reads SQLite files only: no other database, no database in memory, and no connection or `DataSource` of
> yours. For data that is elsewhere, see [Data in another database](#data-in-another-database).

## Add it to an agent

### 1. Add the module and a driver

Add it, at the version of your other Kait modules, and the SQLite driver your application runs.

<!-- illustrative: Gradle dependency block; versions come from the release, not from a compiled source. -->
```kotlin
dependencies {
    implementation("io.github.ryvn-dev:kait-tools-sql:$kaitVersion")
    runtimeOnly("org.xerial:sqlite-jdbc:3.55.0.0")
}
```

> **Note:** It is on Maven Central from 0.3.0-alpha.1.

### 2. Give the agent the tools

Then give an agent the tools. Each snippet from here on shows the imports that the ones above it do not:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/sql/SqlGuideTest.kt#sales-agent -->
```kotlin
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.tools.sql.ReadOnlyDatabase
import dev.ryvn.kait.tools.sql.sqlTools
import java.nio.file.Path

@OptIn(ExperimentalKaitApi::class)
fun salesAgent(model: ChatModel, file: Path): SimpleAgent {
    val sales = ReadOnlyDatabase.sqlite(file)
    return createAgent {
        this.model = model
        tools { sqlTools { sales } }
    }
}
```

> **Warning:** The model can read every row of that database. Which rows a user may see is your rule: give each tenant a
> file of its own.

These rules hold for every call:

- It cannot write. The connection is opened read-only, and Kait tries a write on it before every use. The text of a
  query is never searched for forbidden words.
- Your application picks the database from the run's context, on every call. The model cannot name one.
- Every call has limits: 100 rows, 20,000 characters, 10 seconds. The answer says when more rows follow and how to ask
  for them.
- A failed query is an error result that says why, never an empty one. An empty result says `0 rows`.
- Rows are data, but the model reads them as text. A cell somebody else wrote can hold instructions, so check the writes
  of such an agent. The tools tell the model not to follow them, and limit how many rows and characters it gets. They do
  not and cannot clean what a row says ([threat model](../threat-model.md#scope)).

## At a glance

| To | Remember |
|---|---|
| [Give each tenant a database](#a-database-for-each-tenant) | Your application picks the database from the run's context; the model cannot name one. |
| [Use data from another database](#data-in-another-database) | Copy it into a SQLite file, or write a read tool of your own. |
| [Know what the model gets](#what-the-model-gets) | The first line of an answer always says what the answer holds. |
| [Change a limit](#settings) | The defaults are 100 rows, 20,000 characters and 10 seconds. |
| [Know what is refused](#what-is-refused) | A write is an error result, and nothing changes on disk. |
| [Test an agent with it](#testing) | Use `runBlocking`: under `runTest` the agent's `timeout` passes too early. |
| [Know the gaps](#what-it-does-not-do) | It does not limit memory or temporary disk space. |

## A database for each tenant

The block gets the run's context and returns the database for it. When there is none, throw a `ToolException` to tell
the model why: its text is the tool's error result.

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/sql/SqlGuideTest.kt#workbook-agent -->
```kotlin
import dev.ryvn.kait.Agent
import dev.ryvn.kait.ToolException
import kotlin.time.Duration.Companion.seconds

class Uploader(val tenant: String)

@OptIn(ExperimentalKaitApi::class)
fun workbookAgent(model: ChatModel, workbookOf: (Uploader) -> Path?): Agent<Uploader> = createAgent<Uploader> {
    this.model = model
    tools {
        sqlTools(maxRows = 50, timeout = 5.seconds) { uploader ->
            val file = workbookOf(uploader) ?: throw ToolException("sql", "No workbook has been uploaded yet.")
            ReadOnlyDatabase.sqlite(file)
        }
    }
}
```

> **Warning:** If tenants share a file, write each one's rows to a file of its own before the run. A
> `WHERE tenant = ...` in the system prompt is a request to the model, not a check.

Build the path from what your application knows, such as the signed-in tenant, never from the user's message. The block
runs again for the next page of a result, so a right that was withdrawn in between holds.

## Data in another database

`ReadOnlyDatabase.sqlite(file)` is the only way to make a database for these tools, and the file must exist. Kait opens
it itself, because it could not know what a connection of yours allows. For PostgreSQL, H2 or any other database, choose
one of two ways:

| You want | Do this |
|---|---|
| The model writes its own SELECT | Your application copies the rows the model may read into a SQLite file before the run, and the block returns that file. The model sees the data as it was at the copy. |
| Current data, or a fixed set of questions | Write a [`readTool`](tools.md) for each question that runs your own query with the model's input as a bound parameter. Read-only access, limits and paging are then yours: nothing on this page applies to it. |

A workbook or CSV file needs no copy of your own: `importTo` in
[`kait-tools-sheets`](../../kait-tools-sheets/README.md) makes the SQLite file.

## What the model gets

| Tool | Arguments | Result |
|---|---|---|
| `sql_list_tables` | `fromTable` | each table and view as `[name, kind]` |
| `sql_describe_table` | `table`, `fromColumn` | each column as `[name, declared type, notes]`, then the first rows |
| `sql_query` | `sql`, `fromRow` | the column names, then each row as a JSON array |

An answer looks like this:

```text
Rows 1 to 100; more follow. For the next ones call again with the same arguments and fromRow = 101.
Columns: ["region","total"]
["North",15.5]
```

The first line always says what the answer holds. The next page runs the query again and skips the rows already read.
So a query without `ORDER BY`, or rows written in between, can move a page.

## Settings

| Parameter | Default | Meaning |
|---|---|---|
| `maxRows` | 100 | most rows in one answer, 1 to 10,000 |
| `maxCharacters` | 20,000 | about the most characters in one answer, 1,000 to 1,000,000 |
| `timeout` | 10 s | a call is interrupted after this, 1 ms to 24 h |
| `sampleRows` | 3 | rows shown by `sql_describe_table`, 0 to 100 |
| `namePrefix` | `sql_` | start of the three tool names; register the kit twice with two prefixes for two databases |

A value out of range throws KAIT-E216 when the agent is built. A row that is too long for a whole answer comes with its
long values cut, each marked `[cut, 50000 characters]`. The model can read one in parts with `substr()`.

## What is refused

| The model sends | What happens |
|---|---|
| `INSERT`, `UPDATE`, `DELETE`, `DROP`, `ATTACH`, `VACUUM INTO`, `PRAGMA` | An error result, and nothing changes on disk. |
| two statements in one text | An error result. Neither runs. |
| `WHERE "regoin" = 'North'` | `no such column: regoin`. SQLite itself reads an unknown name in double quotes as a text, and the query would match nothing. |
| a parameter such as `?` or `:name` | An error result. SQLite would compare with NULL and match nothing. |
| a `pragma_` table | An error result, because one of them shows the path of the file. |

### A file that cannot be opened

`ReadOnlyDatabase.sqlite(file)` throws KAIT-E230 when it cannot open the file read-only: no driver, no such file, not a
SQLite database, or a connection that still accepts a write. This is a mistake in the application, so inside the block
it ends the run. No message or tool result holds the path. The cause in your log can.

## Testing

Use `runBlocking` for a test that runs an agent with these tools. The
queries run on real threads, and under `runTest` the virtual clock jumps
to the agent's `timeout` while the first one is still running.

## What it does not do

- It does not limit memory or temporary disk space. A large sort or join
  can use much of both until the timeout.
- One call of a built-in function cannot be interrupted half way. On two
  values near the limit of 1,000,000 bytes, `replace` or `instr` can run
  some seconds past the timeout.
- It does not hold a snapshot over several calls. To give one run the same
  rows throughout, return a copy of the file that nobody writes.
- For a database in WAL mode SQLite may create its `-wal` and `-shm` files
  beside it, so the directory must be writable or the files must exist.
- It reads SQLite only, and it has no tools that write. For a write, use
  [`writeTool`](tools.md) with a check.
