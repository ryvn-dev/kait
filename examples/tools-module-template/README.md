# Tools module template

A module of tools that other people add to their Kait agents. It depends on `kait-api` alone.

- `TicketTools.kt`: the function that registers the tools, and their contract.
- `TicketToolsTest.kt`: the test that the tools keep the contract.

What to change, and the build file for a repository of your own:
[A tools module of your own](../../docs/guide/tools-module.md).

```bash
./gradlew :examples:tools-module-template:test
```
