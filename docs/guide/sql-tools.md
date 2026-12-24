# SQL tools

`kait-tools-sql` (experimental) lets the model read a SQLite database
through three tools: list the tables, describe one, run a SELECT.

- **It cannot write.** The connection is opened read-only and Kait tries
  a write on it before every use. The text of a query is never searched
  for forbidden words.
- **Your application picks the database** from the run's context, on
  every call. The model cannot name one.
- **The model can read every row of that database.** Which rows a user
  may see is your rule: give each tenant a file of its own.
- **Every call has limits**: 100 rows, 20,000 characters, 10 seconds. The
  answer says when more rows follow and how to ask for them.
- **A failed query is an error result that says why**, never an empty
  one. An empty result says `0 rows`.
- **Rows are data, but the model reads them as text.** A cell somebody
  else wrote can hold instructions, so check the writes of such an agent.
  The tools tell the model not to follow them, and limit how many rows and
  characters it gets; they do not and cannot clean what a row says
  ([threat model](../threat-model.md#scope)).

Add it, at the version of your other Kait modules, and the SQLite driver
your application runs. It is on Maven Central after 0.2.0-alpha.2:

<!-- illustrative: Gradle dependency block; versions come from the release, not from a compiled source. -->
```kotlin
dependencies {
    implementation("io.github.ryvn-dev:kait-tools-sql:$kaitVersion")
    runtimeOnly("org.xerial:sqlite-jdbc:3.55.0.0")
}
```

Then give an agent the tools:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/sql/SqlGuideTest.kt#sales-agent -->
```kotlin
import dev.ryvn.kait.tools.sql.ReadOnlyDatabase
import dev.ryvn.kait.tools.sql.sqlTools

@OptIn(ExperimentalKaitApi::class)
fun salesAgent(model: ChatModel, file: Path): SimpleAgent {
    val sales = ReadOnlyDatabase.sqlite(file)
    return createAgent {
        this.model = model
        tools { sqlTools { sales } }
    }
}
```

## A database for each tenant

The block gets the run's context and returns the database for it. To tell
the model why there is none, throw a `ToolException`: its text is the
tool's error result.

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/sql/SqlGuideTest.kt#workbook-agent -->
```kotlin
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

Build the path from what your application knows, such as the signed-in
tenant, never from the user's message. The block runs again for the next
page of a result, so a right that was withdrawn in between holds.

If tenants share a file, write each one's rows to a file of its own
before the run. A `WHERE tenant = ...` in the system prompt is a request
to the model, not a check.

## What the model gets

| Tool | Arguments | Result |
|---|---|---|
| `sql_list_tables` | `fromTable` | each table and view as `[name, kind]` |
| `sql_describe_table` | `table`, `fromColumn` | each column as `[name, declared type, notes]`, then the first rows |
| `sql_query` | `sql`, `fromRow` | the column names, then each row as a JSON array |

```text
Rows 1 to 100; more follow. For the next ones call again with the same arguments and fromRow = 101.
Columns: ["region","total"]
["North",15.5]
```

The first line always says what the answer holds. The next page runs the
query again and skips the rows already read, so a query without `ORDER
BY`, or rows written in between, can move a page.

## Settings

| Parameter | Default | Meaning |
|---|---|---|
| `maxRows` | 100 | most rows in one answer, 1 to 10,000 |
| `maxCharacters` | 20,000 | about the most characters in one answer, 1,000 to 1,000,000 |
| `timeout` | 10 s | a call is interrupted after this, 1 ms to 24 h |
| `sampleRows` | 3 | rows shown by `sql_describe_table`, 0 to 100 |
| `namePrefix` | `sql_` | start of the three tool names; register the kit twice with two prefixes for two databases |

A value out of range throws KAIT-E216 when the agent is built. A row that
is too long for a whole answer comes with its long values cut, each marked
`[cut, 50000 characters]`; the model can read one in parts with
`substr()`.

## What is refused

| The model sends | What happens |
|---|---|
| `INSERT`, `UPDATE`, `DELETE`, `DROP`, `ATTACH`, `VACUUM INTO`, `PRAGMA` | an error result, and nothing changes on disk |
| two statements in one text | an error result; neither runs |
| `WHERE "regoin" = 'North'` | `no such column: regoin`. SQLite itself reads an unknown name in double quotes as a text, and the query would match nothing |
| a parameter such as `?` or `:name` | an error result; SQLite would compare with NULL and match nothing |
| a `pragma_` table | an error result, because one of them shows the path of the file |

`ReadOnlyDatabase.sqlite(file)` throws KAIT-E230 when it cannot open the
file read-only: no driver, no such file, not a SQLite database, or a
connection that still accepts a write. It is a mistake in the
application, so inside the block it ends the run. No message or tool
result holds the path; the cause in your log can.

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
