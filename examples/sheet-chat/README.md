# Sheet chat

Questions about a workbook or CSV file a user uploaded, and a chart of the
answer. `Uploads.store` imports the file into a SQLite database when it is
uploaded, before any agent runs. The agent then has two kits of read
tools: `sheetTools` to look at the file, and `sqlTools` to filter, join
and add up the same data with a SELECT the model writes. With a sandbox
it has a third, `codeTools`: the model writes a program that reads a copy
of the same database and draws a chart, and the chart comes back as a
file of the answer.

| Step | Where |
|---|---|
| Upload and store | `Uploads.store` |
| Answer with read-only SQL | `sqlTools` |
| Draw a chart with code | `codeTools(sandbox) { caller -> listOf(uploads.of(caller).rows) }` |
| Return the chart | `AgentResult.files`, then `openFile(runId, id, owner)` |

- The application picks the files from the signed-in caller, on every
  call. The model cannot name a file.
- A failed import leaves no database, and the earlier upload stays in use.
- Nothing here writes, so nothing needs an approval.
- A turn is started with the caller as its owner, so one user cannot open
  another's chart.

> **Warning:** The chart program runs in a container, which shares the kernel with your machine. It gets a copy of the
> caller's whole database and can return any byte of it; [`kait-tools-code`](../../kait-tools-code/README.md) says what
> the sandbox does and does not hold.

## After a restart

Nothing that was reported done is in memory alone.

| Reported done | Kept in | After a restart |
|---|---|---|
| `Uploads.store` returned | a folder of its own under the user's folder, named by one small file that is moved into place last | a new `Uploads` over the same directory finds it |
| an answer named a chart | the tables of the `JdbcExecutionStore` | `openFile` with the same run id, file id and owner reads it |
| an import that was cut | a folder nothing names | not in use; the user's next upload removes it |

This holds for a process that stops or is killed. The example does not force its files to the disk, so it does not
hold for a machine that loses power.

## Run it

Scripted `FakeModel` unless `OPENAI_API_KEY` is set:

```bash
./gradlew :examples:sheet-chat:run
./gradlew :examples:sheet-chat:test
```

For the chart, `run` needs a Docker daemon and the image of
[`code-chart`](../code-chart/README.md), built once:

```bash
docker build -t kait-code-chart:1 examples/code-chart
```

Without them it prints why there is no chart and answers the question.

## What the tests show

- `SheetChatTest` uploads a small workbook, asks a question, and checks the edges: a misspelt column is an error, a
  huge read comes in pages, an endless query is stopped, a failed import leaves no file, and one user cannot read
  another's file.
- `SheetChatRestartTest` uses a second `Uploads` and a new agent: a stored upload answers a question, and an import that
  was cut is not in use. One case kills a second JVM in the middle of an import.
- `SheetChartTest` (in `kait-tools-code`, which has the fake `docker` command) runs the whole chat with the chart step,
  opens the chart, and opens it again with new objects over the same database.
- `DockerSheetChartTest` draws a real chart. It is skipped without a daemon or the image, and no gate runs it:
  `kait-tools-code/docker-tests.sh d` does.

What the import and the tools promise is in
[`kait-tools-sheets`](../../kait-tools-sheets/README.md).
