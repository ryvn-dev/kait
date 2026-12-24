# Sheet chat

Questions about a workbook or CSV file a user uploaded. `Uploads.store`
imports the file into a SQLite database when it is uploaded, before any
agent runs. The agent then has two kits of read tools: `sheetTools` to
look at the file, and `sqlTools` to filter, join and add up the same data
with a SELECT the model writes.

- The application picks both files from the signed-in caller, on every
  call. The model cannot name a file.
- A failed import leaves no database, and the earlier upload stays in use.
- Nothing here writes, so nothing needs an approval.

Run it (scripted `FakeModel` unless `OPENAI_API_KEY` is set):

```bash
./gradlew :examples:sheet-chat:run
./gradlew :examples:sheet-chat:test
```

The tests upload a small workbook, ask a question, and check the edges: a
misspelt column is an error, a huge read comes in pages, an endless query
is stopped, a failed import leaves no file, and one user cannot read
another's file.

What the import and the tools promise is in
[`kait-tools-sheets`](../../kait-tools-sheets/README.md).
