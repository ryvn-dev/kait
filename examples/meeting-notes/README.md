# Meeting notes example

An agent keeps the meeting notes of a team, which are Markdown files in a folder. With `fileTools` from the experimental
`kait-tools-files` it searches and reads them, writes a new note, and adds a line to the list of decisions.

Run it from the repository root:

```bash
./gradlew :examples:meeting-notes:run
./gradlew :examples:meeting-notes:test
```

`run` works in a new temporary folder with two notes, and prints the change, the answer and the list of decisions. Give it
a folder of your own with `--args="/path/to/notes"`. Without `OPENAI_API_KEY` the model is a scripted `FakeModel`.

- The folder comes from `Member`, which the application sets for whoever is signed in. The model cannot name one.
- `onlyNotes` is the check of every write, and without it there would be no write tools. It lets the model write new
  `.md` files and edit those that are there, and says why it refuses the rest.
- `file_edit` puts Tuesday's decision after Monday's. When the model asks for the same edit again, the file has it already
  and is not changed.

See the [guide](../../docs/guide/file-tools.md) for the limits and for what the tools do not do.
