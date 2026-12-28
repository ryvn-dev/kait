# kait-tools-sheets

Experimental: any of it may change in a minor release, and it needs an opt-in to `ExperimentalKaitApi`.

An agent answers questions about a workbook (`.xlsx`, `.xlsm`) or CSV file
a user uploaded.

- `SheetFile.open(path)` checks an upload and says why it is refused.
- `importTo(database)` writes every sheet as a table of a new SQLite file,
  for the SQL tools of `kait-tools-sql` to query. You call it at upload;
  it is no tool, so no model decides on it and nothing needs an approval.
- `sheetTools { ... }` gives the model three read tools over the file.

## Add it

At the version of your other Kait modules. It is on Maven Central from
0.3.0-alpha.1 and is not part of `kait`.

<!-- illustrative: Gradle dependency block; versions come from the release, not from a compiled source. -->
```kotlin
dependencies {
    implementation("io.github.ryvn-dev:kait:$kaitVersion")
    implementation("io.github.ryvn-dev:kait-tools-sheets:$kaitVersion")
    // For the import and the SQL tools over it:
    implementation("io.github.ryvn-dev:kait-tools-sql:$kaitVersion")
    runtimeOnly("org.xerial:sqlite-jdbc:3.55.0.0")
}
```

## Smallest use

<!-- snippet: kait-tools-sheets/src/test/kotlin/dev/ryvn/kait/tools/sheets/ReadmeTest.kt#answer-about-upload -->
```kotlin
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.tools.sql.ReadOnlyDatabase
import dev.ryvn.kait.tools.sql.sqlTools
import java.nio.file.Path

@OptIn(ExperimentalKaitApi::class)
suspend fun answerAboutUpload(model: ChatModel, upload: Path, database: Path, question: String): String {
    val sheets = SheetFile.open(upload)
    sheets.importTo(database)
    val sql = ReadOnlyDatabase.sqlite(database)
    val agent = createAgent {
        this.model = model
        tools {
            sheetTools { sheets }
            sqlTools { sql }
        }
    }
    return agent.invoke(question).text
}
```

The module brings no driver; only the import needs one.
Keep the upload where it is as long as `sheetTools` are used: every call
reads it again, and without it the run ends with KAIT-E231. The SQL tools
need only the database.
The code above is compiled and run by `ReadmeTest`.
[`examples/sheet-chat`](../examples/sheet-chat) keeps an upload for each user.

## What the import guarantees

- **All or nothing.** The database is written under a temporary name in
  the target's directory, forced to disk and moved into place in one step.
  When `importTo` throws, the target is as it was. When it is cancelled,
  the target is as it was or complete.
- **A reader or a copy never sees a partial import.** At any moment the
  path has no file, the old complete file or the new complete one, and no
  second file belongs to it. A reader that has the old file open goes on
  reading the old one.
- **Never twice into one table.** Every call writes a new database. If the
  target exists the call is refused (KAIT-E234); `replace = true` replaces
  the whole file. Of two calls at the same time for one new target one is
  done and the other refused. That takes hard links: on a file system
  without them (FAT, some network drives), and with `replace = true`,
  both are done and the later complete file stays.
- **The result says what happened**: for each table the sheet, the table's
  name, the number of rows, each column whose name differs from its
  header, and how many cells had no value to store.

Why not one transaction in the final file? `ImportVisibilityTest` runs all
three designs. With 20,000 rows written and not yet committed over a table
of 5,000:

| Design | A reader through `sqlTools` | A plain copy of the file |
|---|---|---|
| Temporary file, then move (this module) | the old rows | the old rows |
| One transaction, rollback journal | an error: another process is writing | opens without an error and holds old and new rows mixed; on a first import it is no database at all |
| One transaction, write-ahead log | the old rows | the old rows; after the commit still the old rows, because the new ones are in the `-wal` file |

A small import that fits in SQLite's cache looks harmless in the second
design; the table shows what happens once it does not fit.

### Names

Every run of characters that are not letters or digits becomes one `_`. A
leading digit, or `sqlite_`, gets a `_` in front, and a name is cut to 63
characters. A second use of a name, whatever its case, gets `_2`. A column
without a header is `column_` and its position. Names are quoted as well,
so no header can become SQL. The table of a CSV file is `data`.

Two sheets with exactly one name, which a workbook written by a program
can have, are told apart before that: the second is `Sales_2` everywhere,
and `sheet_list` says so in its notes.

### Types

A column's type comes from all of its rows:

| Cells | `sheet_describe` | SQLite |
|---|---|---|
| whole numbers | `integer` | `INTEGER` |
| numbers with a fraction, or both | `decimal` | `REAL` |
| texts | `text` | `TEXT` |
| dates and times | `date` | `TEXT`, ISO 8601 |
| true and false | `boolean` | `INTEGER`, 1 and 0 |
| several kinds | `mixed` | `ANY`, each value as it is |
| none | `empty` | `ANY` |

- A CSV column is a number column only when every value is a number that
  loses nothing. `007`, `+49 30`, `12e5` and a number of 20 digits keep
  the whole column text. A decimal comma (`1,5`) is text too.
- A whole number that a workbook shows with leading zeros, by a format of
  zeros only such as `00000`, is the text it shows: `00501`.
- So a column of postal codes or article numbers with leading zeros
  arrives as text, and so does an hour shown as `08`: calculate with
  `CAST(hour AS INTEGER)`. A format with more in it, such as `000-00`, is
  not followed: the value is the number.
- Whole numbers above 2^53 beside fractions make the column `mixed`,
  because `REAL` would round them.
- An error such as `#N/A`, and a formula without a stored value, are NULL
  and counted in `cellsWithoutValue`.

## How a file is read

- **The first row with a value is the header.** Rows without any value are
  skipped. A title above the table is taken for the header, and the real
  header for the first row of values. You see it by the columns without a
  header: `no header` in the notes of `sheet_describe`, an empty first
  text in `SheetImport.renamed`. Ask for the file without the title, or
  take the title rows out before you open it.
- **Merged cells** have one value, in the first cell of the range. The
  others are empty, so a region merged over three rows is there in the
  first of them only, and a sum by region misses the other two. Ask for
  the file with the cells unmerged and filled.
- **A formula gives the value the file stores.** Nothing is calculated. A
  program that writes formulas without values leaves them out, and
  `sheet_describe` counts them.
- **A date is ISO text**, in the file's own date system (1900 or 1904):
  `2024-01-31`, with a time `2024-01-31T10:30:00`, less than a day
  `10:30:00`, elapsed time `30:00:00`. Excel's 29 February 1900, which
  never was, stays `1900-02-29`. A date in a CSV file is text as written.
- **CSV** follows RFC 4180. The separator is the comma, semicolon or tab
  the first line has most of. A first line `sep=;`, which some
  spreadsheets write, sets it and is no header. The text must be UTF-8, or UTF-16 with a
  byte order mark. An empty field is no value.

| Format | |
|---|---|
| `.xlsx`, `.csv` and other separated text | read; what a file is follows from its content, not its name |
| `.xlsm` | its values are read; the macro part is never opened |
| `.xls`, `.xlsb`, `.ods`, a workbook with a password | refused with KAIT-E232, which says to save it as `.xlsx` |

## The tools

| Tool | Arguments | Result |
|---|---|---|
| `sheet_list` | `fromSheet` | each sheet as `[name, last row, last column, notes]`, the numbers as the file states them |
| `sheet_describe` | `sheet`, `fromColumn` | the number of rows, and each column as `[name, type, number of values, examples, notes]` |
| `sheet_read` | `sheet`, `columns`, `fromRow` | the column names, then each row as a JSON array |

The block you pass gets the run's context and returns the file, on every
call. An unknown sheet or column is an error that names the ones there
are, never an empty result. The settings are those of `sqlTools`:
`maxRows` 100, `maxCharacters` 20,000, `timeout` 10 s, `examples` 3 and
`namePrefix` `sheet_`. `sheetToolsContract()` is the module's contract.
A row of very many columns can go over `maxCharacters`: one of 2,000 texts
comes to about 55,000 characters.

## Limits on an upload

The file is somebody else's, so every call that reads it is bounded and
ends with KAIT-E233 when it goes over.

| Limit | Value |
|---|---|
| size of the file | `maxBytes`, 50,000,000 |
| unpacked size, counting a stored text each time a cell repeats it | `maxUnpackedBytes`, 200,000,000 |
| rows in a sheet | `maxRows`, 1,000,000 |
| time | 10 s for a tool call, 1 minute for an import; both are parameters |
| one part of the archive against its packed size | 100 times, from 1 MB on |
| parts, sheets, formats of cells or numbers | 2,000, 1,000 and 100,000 |
| columns, characters in a cell | 2,000 and 100,000 |
| different texts in a workbook | 500,000 with 32,000,000 characters |

The XML of a workbook is read by the JDK's own parser with document types
refused, so there are no entities and nothing outside the file is fetched.
Links, embedded files and macros are never opened.

## Not guaranteed

- Which sheets a user may see: the model can read all of them, hidden ones
  too. Which file it gets is your rule.
- That a value is safe to follow. A cell can hold instructions for the
  model; the tools tell it not to follow them, which does not stop it.
- That a formula's value is up to date.
- That a finished import survives a power cut right after it: the file is
  forced to disk, its name in the directory is not.
- Clean-up after a killed process: it can leave a `.kait-import-*.tmp`
  file beside the target. It is never read; delete old ones.
- An exact time limit on a disk that does not answer: the clock is looked
  at between two pieces of input.

The database can be read only by the user the process runs as, where the
file system has such rights. On Windows, replacing a database that
somebody has open is expected to fail with KAIT-E234 and leave the old
one; that was not tested there.

## Errors

Each is a `KaitConfigurationException` with a `code` and a text without a
path, so you can show it to the user. In a tool call KAIT-E232 and
KAIT-E233 become an error result the model reads; the others end the run.

| Code | When |
|---|---|
| KAIT-E231 | a path is wrong, or the SQLite driver is missing |
| KAIT-E232 | the content cannot be read: another format, a password, damage, not UTF-8 |
| KAIT-E233 | the file, or the time to read it, is over a limit |
| KAIT-E234 | the import wrote no database: the target exists, SQLite or the disk failed, or the upload changed meanwhile |
| KAIT-E216 | a setting is out of range |

What to do for each is in [docs/errors.md](../docs/errors.md).
