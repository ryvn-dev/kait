# File tools

`kait-tools-files` (experimental) lets the model work with the files of one folder that your application picks. It can
list, read and search them. It can write and edit them only when you pass a check for that.

> **Note:** It works with UTF-8 text. For a workbook or a CSV file see
> [`kait-tools-sheets`](../../kait-tools-sheets/README.md), for a PDF [`kait-rag-pdf`](../../kait-rag-pdf/README.md).

## Add it to an agent

### 1. Add the module

Add it at the version of your other Kait modules. It brings no library of its own.

<!-- illustrative: Gradle dependency block; versions come from the release, not from a compiled source. -->
```kotlin
dependencies {
    implementation("io.github.ryvn-dev:kait-tools-files:$kaitVersion")
}
```

> **Note:** It is on Maven Central from the release after 0.3.0-alpha.1.

### 2. Give the agent the tools

The block gets the run's context and returns the folder for it. Each snippet from here on shows the imports that the
ones above it do not:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/files/FileToolsGuideTest.kt#reader-agent -->
```kotlin
import dev.ryvn.kait.Agent
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.tools.files.fileTools
import java.nio.file.Path

class Clerk(val folder: Path)

@OptIn(ExperimentalKaitApi::class)
fun readerAgent(model: ChatModel): Agent<Clerk> = createAgent<Clerk> {
    this.model = model
    tools { fileTools { clerk -> clerk.folder } }
}
```

The agent now has `file_list`, `file_read` and `file_search`, and none of them changes anything.

> **Warning:** The model can read every file in that folder. Which files a user may see is your rule: give each tenant a
> folder of its own, and keep keys and passwords out of it.

These rules hold for every call:

- Your application picks the folder from the run's context, on every call. The model cannot name one.
- A path that is absolute or has `..` in it is refused. So is one that a link leads out of the folder.
- An answer never leaves something out without saying so: more lines, the rest of a long line, files that are not text,
  links, folders it could not read.
- A list, a read or a search ends within the timeout, 10 seconds.
- Text in a file is data, but the model reads it like any other text. A file somebody else wrote can hold instructions,
  so check the writes of such an agent ([threat model](../threat-model.md#scope)).

## At a glance

| To | Remember |
|---|---|
| [Let the model write](#let-the-model-write) | Pass `allowWrite`. Without it there are no write tools. |
| [Settle a write that nobody saw end](#when-a-write-has-no-known-end) | `fileWriteLanded` looks into the file for you. |
| [Know what the model gets](#what-the-model-gets) | The first line of an answer always says what the answer holds. |
| [Change a limit](#settings) | The defaults are 500 lines, 200 entries, 20,000 characters and 10 seconds. |
| [Know what is refused](#what-is-refused) | A refusal is an error result that says `Nothing was returned` or `Nothing was written`, and why. |
| [Test an agent with it](#testing) | Use `runBlocking`, a temporary folder and `CrashTest`. |
| [Know the gaps](#what-it-does-not-do) | It is no sandbox against other programs that work in the same folder. |

## Let the model write

`allowWrite` is asked before every write and gets the change as it would be made: its path, its kind and its text. The
model gets `file_write` and `file_edit` only when you pass it.

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/files/FileToolsGuideTest.kt#writer-agent -->
```kotlin
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.tools.files.FileChange

@OptIn(ExperimentalKaitApi::class)
fun writerAgent(model: ChatModel, store: ExecutionStore): Agent<Clerk> = createAgent<Clerk> {
    this.model = model
    executionStore = store
    tools {
        fileTools(
            allowWrite = { change, _ ->
                val fits = change.kind == FileChange.Kind.Create || change.kind == FileChange.Kind.Edit
                if (fits && change.path.startsWith("drafts/")) {
                    ToolDecision.Allow
                } else {
                    ToolDecision.Deny("Only drafts/ can be written, and no file is replaced as a whole.")
                }
            },
        ) { clerk -> clerk.folder }
    }
}
```

`change.kind` is `Create` for a new file, `Replace` when the call may replace a whole file, and `Edit` for a change of one
part. Deny what your rule does not name: a later version may have more kinds.

These rules hold for every write:

- **All or nothing.** The new text goes to a temporary file beside the old one and takes its place in one move. A reader
  sees the old text or the new one. Where the file system has no such move, the write is refused.
- **One place.** `file_edit` replaces a text that is in the file exactly once. When it is there twice, or not at all, the
  model reads why and nothing changes.
- **No surprise.** `file_write` replaces a file that is there only with `overwrite = true`.
- **Once.** A write that the file shows already is not made again, so a line that was put in is not put in twice. For
  the same reason a model that wants the same line a second time has to name the lines around it. The file cannot tell an
  edit that was made before from one with a mistaken `oldText` whose `newText` is there anyway, so the model reads that it
  may be either, and what to do then.
- **No lost change.** Two calls of these tools on one file, in one process, wait for each other.

> **Warning:** A check that lists forbidden names misses the next one. Name the paths that may be written instead, and keep
> what your build or your server runs out of the folder.

## When a write has no known end

A process can stop after the file was replaced and before Kait stored that it was. The write is then open: Kait does not
make it again and does not guess ([unknown writes](record-a-write.md#settle-an-unknown-write)). Settle it by what the
file shows, in a job that runs when the application comes up:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/files/FileToolsGuideTest.kt#settle-writes -->
```kotlin
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.UnknownWhy
import dev.ryvn.kait.core.openWrites
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.tools.files.fileWriteLanded

@OptIn(ExperimentalKaitApi::class)
suspend fun settleFileWrites(store: ExecutionStore, folderOf: (TurnOwner?) -> Path) {
    for (write in store.openWrites()) {
        if (write.toolName !in setOf("file_write", "file_edit") || write.unknown.why == UnknownWhy.StillRunning) continue
        if (fileWriteLanded(folderOf(write.owner), write.unknown.key)) {
            store.reconcileCompleted(write.runId, write.step, "The file has the change.")
        } else {
            store.reconcileFailed(write.runId, write.step, "The file does not have the change.")
        }
    }
}
```

`fileWriteLanded` needs the folder and the key of the write, which says what the file has once it landed. False means that
the file does not show the write: it never landed, or something changed the file since.

## What the model gets

| Tool | Arguments | Result |
|---|---|---|
| `file_list` | `path`, `glob`, `depth`, `fromEntry` | each entry as `[path, kind, bytes]` |
| `file_read` | `path`, `fromLine` | each line after its number and a tab |
| `file_search` | `pattern`, `path`, `glob`, `ignoreCase`, `fromMatch` | each line that the regular expression matches, as `[path, line number, line]` |
| `file_write` | `path`, `content`, `overwrite` | what was written, and how large the file is |
| `file_edit` | `path`, `oldText`, `newText` | the line where the change begins |

An answer looks like this:

```text
Lines 1 to 500; more follow. For the next ones call again with the same arguments and fromLine = 501.
1	# Lease
2	The rent is 900.
```

A `glob` without a slash, such as `*.md`, fits a name at any depth. One with a slash, such as `2024/**/*.md`, fits the path
from the listed folder on, also when only one of its choices in braces has the slash. `**/` stands for any number of folders,
none included, so `{reports,drafts}/**/*.md` fits `reports/a.md` and `drafts/2024/b.md`.

A list shows a link as `link`, and neither a list nor a search goes through a link that it meets. One that `path` itself names
is followed when it stays in the folder.

A search says in its first line what it met and did not search: files that are not text, are too large or could not be read,
links, and entries that are no regular file, such as a pipe. A search with a `glob` counts a link also when the `glob` does
not fit it, since the link may lead to a folder with files that do. For the same reason a list with a `glob` says how many
links it left out, as in `Not listed: 1 link.` A search whose `path` names one file searches it whatever the `glob` is, and says
that the `glob` was not used.

```text
1 matching line. Not searched: 1 file not in UTF-8 text, 3 links.
["lease.md",2,"The rent is 900."]
```

A line longer than `maxLineCharacters` is cut and marked, as in `[cut, 30125 characters]`. The first line of the answer then
says that lines are cut, and that `file_search` shows the part of a line around the first match of its pattern. No tool
returns such a line whole. When your files have them, raise `maxLineCharacters`, and `maxCharacters` when that is less.

## Settings

| Parameter | Default | Meaning |
|---|---|---|
| `maxLines` | 500 | most lines of one read, 1 to 10,000 |
| `maxCharacters` | 20,000 | about the most characters in one answer, 1,000 to 1,000,000 |
| `maxLineCharacters` | 2,000 | a longer line is cut and marked, at `maxCharacters` when that is less, 100 to 1,000,000 |
| `maxEntries` | 200 | most entries of one list and lines of one search, 1 to 10,000 |
| `maxReadBytes` | 16 MiB | a larger file is refused by a read and left out by a search, up to 1,000,000,000 |
| `maxWriteBytes` | 1,000,000 | most bytes of text in one write, up to 4,000,000 |
| `timeout` | 10 s | a list, read or search ends after this, and a write waits no longer for another one to the same file, 1 ms to 24 h |
| `namePrefix` | `file_` | start of the tool names; register the kit twice with two prefixes for two folders |

A value out of range throws KAIT-E216 when the agent is built.

## What is refused

| The model sends | What it reads |
|---|---|
| `../notes.md` or `/etc/passwd` | that the path has to begin at the top of the folder |
| a path through a link that leads out, or that leads nowhere | which link it is, and that the tool does not follow it |
| a write to a path with any link in it | the same, also when the link stays in the folder |
| a file that is not UTF-8 text | that it is not, with its size |
| a `glob` that fits no path, such as `/reports/*.md`, or whose braces stand for more than 1,000 globs | which part of it fits nothing, or to use fewer braces |
| `oldText` that is there twice | in how many places it is |
| a name in other letters than on a disk that ignores case | the name as it is on the disk |

No answer and no refusal has the path of the folder on your machine. The cause in your log can.

## Testing

Use `runBlocking` for a test that runs an agent with these tools. The files are read on real threads, and under `runTest`
the virtual clock jumps to the agent's `timeout` while the first one is still open. Give each test a temporary folder.

To test your recovery, let `CrashTest.atEveryPoint` stop a turn at every change of its stored run and start it again with
`settleFileWrites` in front, as the
[test of this page](../../examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/files/FileToolsGuideTest.kt) does.
[`verifyWrites`](verify.md) is for write tools of your own: it counts what goes through its `system`, and these tools
write to the disk.

## What it does not do

- **It is no sandbox.** Something else that changes links in the folder while a call runs can lead it out. Do not let
  programs you do not trust write there.
- **It locks nobody else out.** Another process that writes the same file at the same moment can be overwritten.
- **It does not know what the model read.** A file that changed since the model read it in an earlier call is edited when
  `oldText` is still there once.
- **It does not follow a change further.** When something else changes the lines of an edit, the same edit asked again may
  be made again.
- **It cannot stop a disk.** A read that the disk holds up is left behind at the timeout. A write waits for the disk.
- **It does not delete or move files**, and one call makes one edit.
- **It does not keep the owner of a file** it replaces, nor a hard link to it. It keeps the permissions.
- **It has no list of files that nobody should touch**, such as `.git` or `.env`. That is for your check and your choice
  of folder.
