# Files

A tool can make a file: a chart, a report, a spreadsheet. With Kait
(experimental) the tool hands the file over, the model reads one line
about it, and your application reads the bytes after the run. Each
snippet on this page shows the imports that the ones above it do not.
Three lines, and nothing to set:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/files/FilesGuideTest.kt#hand-over+read -->
```kotlin
@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolContent
import dev.ryvn.kait.openFile
import dev.ryvn.kait.toolFile

ToolContent("A chart of ${request.of}.").withParts(listOf(toolFile(draw(request)))) // 1: a tool hands the file over

val chart = result.files.single() // 2: what the run made
agent.openFile(result.runId, chart.id, owner = null)?.use { it.copyTo(response) } // 3: the bytes, or null
```

`owner = null` means no owner: a run of `invoke` has none, so anyone who can call `openFile` with its run id gets the
file. [Reading a file](#reading-a-file) has the call for a run that belongs to someone.

These rules hold for every file:

- **You decide nothing to begin with.** An agent without an execution
  store keeps files in memory; an agent with a `JdbcExecutionStore`
  keeps them in that database. Object storage is one line,
  `fileStore = ...`.
- **The bytes are in no message.** A message, a stored step and an event
  hold a small part that names the file; the model gets one line of
  text, never the content.
- **A file lives as long as its run.** `openFile` returns null for a
  file that is no longer kept, and for one that is another owner's.

## At a glance

| To | Remember |
|---|---|
| [Make a file in a tool](#handing-a-file-over) | `toolFile` keeps the bytes and returns the part that the handler returns in its `ToolContent`. |
| [Know what the model reads](#what-the-model-reads) | One line: the name, the type and the length, never the bytes. |
| [Read a file](#reading-a-file) | With `invoke` and `stream`, the run id is the only guard. |
| [Bound what tools keep](#limits) | A file over a limit is not kept: the tool call fails, and the run goes on. |
| [Decide how long files stay](#how-long-a-file-is-kept) | A file is kept at least as long as its run is in the execution store. |
| [See what is tested](#what-is-tested) | `ToolFileTest`, `FileLifeTest` and `TwoVersionTest` hold the cases. |

## Handing a file over

`toolFile` is called in a tool's handler. It keeps the file under the
run the handler runs in and returns a `FileContentPart`, which the
handler returns in its `ToolContent`:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/files/FilesGuideTest.kt#chart-agent -->
```kotlin
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.core.createAgent
import kotlinx.serialization.Serializable

@Serializable
class ChartRequest(val of: String)

fun chartAgent(model: ChatModel, draw: (ChartRequest) -> ByteArray): SimpleAgent = createAgent {
    this.model = model
    tools {
        readTool<ChartRequest, ToolContent>("make_chart", "Draws a chart") { request ->
            val chart = toolFile(draw(request), name = "chart.png")
            ToolContent("A chart of ${request.of}.").withParts(listOf(chart))
        }
    }
}
```

It takes a `ByteArray`, an `InputStream` or a `Path`, and the same bytes
give the same part whichever you pass:

| You pass | Kait |
|---|---|
| bytes | hashes them and saves them |
| a stream | copies it to a temporary file while it hashes, stops one byte past `maxFileBytes`, saves, and deletes the temporary file; it does not close your stream |
| a path | hashes the file where it is and again while the store reads it; a file that changed in between is refused and nothing is kept |

### What the part holds

The part has the file's `id` (the SHA-256 of its bytes in lower-case
hex), its length in `bytes`, a `mediaType`, a `name` and the `run` that
owns it.

- `mediaType` is what you pass. Without it Kait reads the first bytes
  against a short list (PNG, JPEG, GIF, WebP, PDF, ZIP, UTF-8 text) and
  otherwise says `application/octet-stream`.
- `name` is what you pass, or the path's file name, reduced to the
  characters `A-Z a-z 0-9 . _ -` and to 128 of them. A stream or bytes
  without a name have none.
- Kait trusts neither for anything, and nor should the code that serves
  a file: a model can make a tool write HTML. Send a download as an
  attachment (`Content-Disposition: attachment`) with
  `X-Content-Type-Options: nosniff`.

### When a handler runs twice, or fails

- A save is not a write of the run. It may happen twice, after a retry of the handler or a resume: the same bytes are
  the same file, so nothing changes.
- A handler that kept a file and then failed leaves a file no result names; [the clean-up](#how-long-a-file-is-kept)
  removes it.
- `toolFile` outside a tool handler has no run to keep the file under and is refused with
  [KAIT-E265](../errors.md#kait-e265).
- A part returned without `toolFile`, built by hand, names a file nobody kept: `openFile` returns null for it.

## What the model reads

The model gets the tool's text and, after it, one line for each file:

```text
A chart of sales by month.

[file chart.png, image/png, 3008 bytes]
```

That is all it gets: the name, the type and the length, never the
bytes, and no way to open the file. Since it never had the bytes, a
later turn of the conversation sends the same line whether the file is
still kept or not. This release sends no file to a model as an image or
a document.

### A long text with a file

A file is not text, so the limit on a tool's output does not cut it. When a tool returns a long text and a file, the
text is cut at [`maxToolOutputChars`](../production.md#tool-timeouts-output-limits-and-write-checks) as any other, the
file's line follows the part of the text the model is shown, and the part stays whole in the result. Write what the
model needs to know about the file into the text; a tool that returns a file's content as text gets no help from Kait
and meets the text limit.

## Reading a file

`AgentResult.files` lists the file parts of the run's tool results in
the order the tools returned them, each file once. `openFile` returns a
stream of one of them; close it.

> **Warning:** With `invoke` and `stream` a run has no stored owner, so the run id is the only guard: check your own
> caller before you open a file for a run id that came from a request.

### A turn with an owner

A turn started with an owner is read with that owner, as `resume` is:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/files/FilesGuideTest.kt#stored -->
```kotlin
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.start
import dev.ryvn.kait.store.jdbc.JdbcDialect
import dev.ryvn.kait.store.jdbc.JdbcExecutionStore
import java.io.OutputStream
import javax.sql.DataSource

fun storedChartAgent(model: ChatModel, dataSource: DataSource, draw: (ChartRequest) -> ByteArray): SimpleAgent = createAgent {
    this.model = model
    executionStore = JdbcExecutionStore(dataSource, JdbcDialect.Sqlite)
    tools {
        readTool<ChartRequest, ToolContent>("make_chart", "Draws a chart") { request ->
            ToolContent("A chart of ${request.of}.").withParts(listOf(toolFile(draw(request), name = "chart.png")))
        }
    }
}

suspend fun chartFor(agent: SimpleAgent, owner: TurnOwner, runId: String, response: OutputStream) {
    val turn = agent.start("Chart the sales by month", runId, owner = owner)
    val chart = (turn as Turn.Completed).result.files.single()
    agent.openFile(runId, chart.id, owner)?.use { it.copyTo(response) }
}
```

| `openFile(runId, id, owner)` | Returns |
|---|---|
| the run's owner, a file the run keeps | the bytes |
| a file that is no longer kept, or never was | null |
| a run of another owner, or no such run | null, and nothing tells the three apart |
| no owner, on a run that was started with one | refused with [KAIT-E222](../errors.md#kait-e222) |
| the file store fails | the store's exception, never null |

### Where the files are

The agent above sets no file store. Its files are in the database of its execution store, in tables `createSchema()`
made; see [which file store an agent uses](../stores.md#which-file-store-an-agent-uses) for the other cases and for
object storage.

### A file of a child agent

A file that a child agent's tool kept belongs to the child's run and is kept in the parent's file store when the child
sets none. The parent's result lists it, with the child's run id in `run`, and the caller opens it through the run it
started: `openFile(parentRunId, id, owner)`.

## Limits

Four settings of the builder bound what tools may keep. A file over one
of them is not kept: the tool call fails, the model reads an error
result that names the setting and the size, and the run goes on.

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/files/FilesGuideTest.kt#limits -->
```kotlin
maxFileBytes = 4L * 1024 * 1024
maxFilesPerRun = 8
maxFileBytesPerRun = 16L * 1024 * 1024
fileMediaTypes = setOf("image/png", "application/pdf")
```

| Setting | Default | What it bounds |
|---|---|---|
| `maxFileBytes` | 16 MiB | one file |
| `maxFilesPerRun` | 32 | the files of one run; the same file again counts once |
| `maxFileBytesPerRun` | 64 MiB | the bytes of all files of one run |
| `fileMediaTypes` | any | a set here refuses every other type |

The three numbers are chosen, not measured as a need. The two limits of
a run count every file the run names, also after a resume: a turn that
is resumed, in another process or after a restart, starts from the files
its stored steps and state name, read once at its first file. A file
whose call failed after the save is named nowhere and is not counted
after a resume. A run of `invoke` or `stream` has no stored steps and counts what
its tools hand over in its one process. A child agent's files count in
the child's run, not in its parent's.

## How long a file is kept

A file is kept at least as long as its run is in the execution store,
and Kait deletes a file a result names only after its run is gone.

| Where the files are | What removes them |
|---|---|
| In memory, an agent without an execution store | the files of finished runs go first when the store is over its size (256 MiB by default); all go with the process |
| In the database of a `JdbcExecutionStore` | `deleteFinishedRuns` deletes the files of each run it deletes, in the same transaction |
| In another file store | `deleteUnnamedFiles`, after `deleteFinishedRuns` |

### Clean up on a schedule

`deleteUnnamedFiles` also removes what no result names: the file of a
call that failed after the save, of a process that stopped before the
step was stored, of a worker that lost its run. Run it on a schedule
with any store that is not in memory:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/files/FilesGuideTest.kt#clean-up -->
```kotlin
import dev.ryvn.kait.core.deleteUnnamedFiles
import java.time.Duration
import java.time.Instant

val before = Instant.now().minus(Duration.ofDays(30))
do {
    val runs = store.deleteFinishedRuns(before, limit = 500)
} while (runs == 500)
do {
    val files = deleteUnnamedFiles(store, store.fileStore, savedBefore = before, limit = 500)
} while (files == 500)
```

> **Warning:** A run of `invoke` or `stream` on an agent with a file store of your own and no execution store is in no
> execution store, so its files are those of a run that is gone: choose `savedBefore` further back than you serve such
> files.

For each run that has files saved before the instant, it deletes every file when the run is gone from the execution
store, the files no stored step and no state of the run names when the run is finished, and nothing while the run is not
finished, since a call may be about to name one. It needs no stop of the agents. A stop between the two loops leaves
files of runs that are gone, which the next call removes.

One case can cost a file that a result names. A run is deleted, a new
run starts under the same run id while `deleteUnnamedFiles` is between
its last look at the run and its delete, and a tool of the new run
hands over the very bytes of an old file of the deleted run. The new
run then names a file that is gone, once, and `openFile` returns null
for it. Do not use a run id again, or choose `savedBefore` further back
than a run id may be used again, and it cannot happen.

### Offer files for longer

A product that offers files for a month keeps its runs for a month, or copies the files out. See
[production](../production.md#files-a-tool-keeps) for the list of what is kept where.

## What is tested

- `ToolFileTest` and `FileLifeTest` in kait-core hold the cases of this page: the three forms of `toolFile`, each limit,
  a path that changes while it is saved, a long text with a file, a later turn after the file was deleted, the owner
  rule of `openFile`, a process that stops at every point at which a turn with files is stored, and the clean-up beside
  running turns.
- `TwoVersionTest` in kait-store-jdbc runs turns with a file beside the released 0.2.0-alpha.2 on one database: a
  conversation whose tool output has a file part is closed to that version (KAIT-E217, and nothing changes), and it
  reads a stored step whose end names a file as it reads any step with parts.
