# Modules and requirements

> Kait 0.4.0-alpha.2. All pages: https://ryvn-dev.github.io/kait/llms.txt

One dependency is enough to start: `io.github.ryvn-dev:kait`. The others are for Ktor routes, for tests, for a database, and
for the experimental parts.

## Modules

| Module | What it is | State and details |
|---|---|---|
| `kait` | Default dependency: `kait-core`, `kait-middleware`, and `kait-openai` in one artifact, no code of its own |  |
| `kait-api` | Contracts: agent, model, tool, middleware, store and error types. | [more](#kait-api) |
| `kait-core` | `createAgent`, middleware hooks, tools, state, checkpointer interface, retry, call limits, budget, write checks, in-memory stores. | [more](#kait-core) |
| `kait-middleware` | Optional middleware: guardrails, tool timeouts and output limits, tool search, run listeners, summarization |  |
| `kait-openai` | OpenAI provider: Chat Completions (OpenAI-compatible servers) and Responses API modes |  |
| `kait-ktor` | Ktor plugin: JSON + SSE chat routes, auth-namespaced history. | [more](#kait-ktor) |
| `kait-mcp` | MCP adapter (official Kotlin SDK): import external MCP tools as gated Kait tools, export Kait tools to an MCP server. | experimental, [more](#kait-mcp) |
| `kait-otel` | OpenTelemetry listeners: one span per run, model call and tool call, and metrics of their durations, tokens, failures and refusals, without prompts, arguments or results. | experimental, [more](#kait-otel) |
| `kait-rag` | Retrieval: `searchTools` over an index of your own or a small in-memory one, with a scope for each caller and citations you can check. | experimental, [more](#kait-rag) |
| `kait-rag-langchain4j` | An index for `kait-rag` in a LangChain4j embedding store: the caller's scope is a metadata filter on every read, and a store that does not apply it is refused. | experimental, [more](#kait-rag-langchain4j) |
| `kait-rag-pdf` | PDF import for `kait-rag`: the text of an uploaded PDF by page, with the page number on every source. | experimental, [more](#kait-rag-pdf) |
| `kait-store-jdbc` | Experimental JDBC stores (SQLite, PostgreSQL) for conversations and for turns that pause for a person, so a paused turn resumes after a restart. | experimental, [more](#kait-store-jdbc) |
| `kait-strategies` | Strategies that keep their position in the execution store. | experimental, [more](#kait-strategies) |
| `kait-tools-code` | Code tool: the model writes a Python program, and it runs in a new Docker container with no network and fixed limits. | experimental, [more](#kait-tools-code) |
| `kait-tools-files` | File tools: the model lists, reads and searches the text files of one folder you pick, and writes there only when you pass a check. | experimental, [more](#kait-tools-files) |
| `kait-tools-sheets` | Tools over a workbook or CSV file a user uploaded | experimental, [more](#kait-tools-sheets) |
| `kait-tools-sql` | SQL tools for SQLite files only: the model lists the tables, describes them and runs a SELECT. | experimental, [more](#kait-tools-sql) |
| `kait-test` | `FakeModel` to test an agent offline. Searches (opt-in) that stop an agent, or a service without one, at each stored change: `verifyWrites`, `verifyEffects`. `ExecutionStoreContract` (opt-in) for authors of an execution store. |  |
| `kait-bom` | The versions of all the other published modules in one place, no code ([below](#one-version-for-all-modules)). | [more](#kait-bom) |

[Architecture](https://ryvn-dev.github.io/kait/architecture/index.md) shows how they depend on each other.

### The public API as text

From 0.3.0-alpha.1 each jar and sources jar also holds its public API as text, one declaration per line:
`META-INF/kait/<artifactId>.api.txt` (`kait-api.api.txt` in `kait-api`). A coding agent can read it without a network.

### Names on the Java module path

On the Java module path each published jar is an automatic module with a fixed name. `kait` is `dev.ryvn.kait`, and the
others are `dev.ryvn.kait.<suffix>`: `kait-api` is `dev.ryvn.kait.api`, `kait-core` is `dev.ryvn.kait.core`, and so on.
The jar manifest declares the name as `Automatic-Module-Name`.

### `kait-api`

`kait-core` brings it in. Providers, middleware and stores depend on it alone.

### `kait-core`

Turns that pause for a person's approval (`start`, `decide`, `resume`) are opt-in and may change before 1.0
([API stability](https://ryvn-dev.github.io/kait/compatibility/index.md)).

### `kait-ktor`

Turn routes that store each run (`kaitTurns`, [when to use them](https://ryvn-dev.github.io/kait/guide/ktor/index.md#runs-that-are-stored)), run observation
routes (`kaitRuns`) and a route that answers one typed value (`kaitStructuredOutput`) are opt-in and subject to change
before 1.0.

### `kait-mcp`

Experimental. Needs a Kotlin 2.3 compiler or newer. On Maven Central from 0.3.0-alpha.1, not in the default `kait`
artifact ([MCP tools](https://ryvn-dev.github.io/kait/guide/tools/index.md#mcp-tools-experimental)).

### `kait-otel`

Depends on the OpenTelemetry API only. Experimental. On Maven Central from 0.3.0-alpha.1, not in the default `kait`
artifact ([tracing](https://ryvn-dev.github.io/kait/guide/tracing/index.md)).

### `kait-rag`

No embeddings or vector store of its own. Experimental. On Maven Central from 0.3.0-alpha.1, not in the default `kait` artifact
([guide](https://ryvn-dev.github.io/kait/guide/retrieval/index.md)).

### `kait-rag-langchain4j`

You bring the store and the model. Experimental. On Maven Central from 0.3.0-alpha.1, not in the default
`kait` artifact ([guide](https://ryvn-dev.github.io/kait/guide/retrieval/index.md#an-index-in-a-langchain4j-store)).

### `kait-rag-pdf`

Scanned, locked, damaged and oversized files are told apart. Experimental. On Maven Central from 0.3.0-alpha.1, not in
the default `kait` artifact ([module README](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.2/kait-rag-pdf/README.md)).

### `kait-store-jdbc`

Not in the default `kait` artifact. Bring your own JDBC driver. On Maven Central from 0.2.0-alpha.2
([stores](https://ryvn-dev.github.io/kait/stores/index.md)).

### `kait-strategies`

`readChildren` asks several read-only branches at once and stores which answers were kept, so a restart goes on with the
same ones. Experimental. On Maven Central from 0.3.0-alpha.1, not in the default `kait` artifact
([Ask several, keep n](https://ryvn-dev.github.io/kait/guide/ask-several/index.md)). A plan whose steps write needs `turnStep`, which is on the run scope itself
and needs no extra module ([Run a plan](https://ryvn-dev.github.io/kait/guide/run-a-plan/index.md)).

### `kait-tools-code`

Files go in and come back. Needs a Docker daemon. The kernel is shared, so read what it does not isolate. Experimental. On
Maven Central from 0.3.0-alpha.1, not in the default `kait` artifact ([code tools](https://ryvn-dev.github.io/kait/guide/code-tools/index.md)).

### `kait-tools-files`

Your application picks the folder on every call, and the model can read every file in it. It writes only with `allowWrite`.
It is no sandbox against other programs that work in the same folder. Experimental. On Maven Central from 0.4.0-alpha.1,
not in the default `kait` artifact ([file tools](https://ryvn-dev.github.io/kait/guide/file-tools/index.md)).

### `kait-tools-sheets`

Tools over a workbook or CSV file a user uploaded: the model reads its sheets, and `importTo` makes a SQLite database of
it for the SQL tools; bring your own JDBC driver for that. Experimental. On Maven Central from 0.3.0-alpha.1, not in the
default `kait` artifact
([uploaded sheets](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.2/kait-tools-sheets/README.md)).

### `kait-tools-sql`

It cannot write. It reads SQLite files and no other database
([what to do for another one](https://ryvn-dev.github.io/kait/guide/sql-tools/index.md#data-in-another-database)). Bring your own JDBC driver. Experimental.
On Maven Central from 0.3.0-alpha.1, not in the default `kait` artifact ([SQL tools](https://ryvn-dev.github.io/kait/guide/sql-tools/index.md)).

### `kait-bom`

On Maven Central from 0.3.0-alpha.1.

## One version for all modules

All Kait modules of a release have the same version; do not mix two. With several of them in a build, the BOM names it once:

```kotlin
dependencies {
    implementation(platform("io.github.ryvn-dev:kait-bom:$kaitVersion"))
    implementation("io.github.ryvn-dev:kait")
    implementation("io.github.ryvn-dev:kait-rag")
    testImplementation("io.github.ryvn-dev:kait-test")
}
```

`kaitVersion` is a value of your build script: the release you use. The BOM lists every published Kait module, the
experimental ones included, and nothing else: the versions of Ktor, a JDBC driver or the OpenTelemetry SDK stay your
build's. With Maven, import it in `dependencyManagement` with type `pom` and scope `import`.

## Requirements

- Java 17 bytecode. The release gates run on JDK 21 (`preflight`) and JDK 17 (`rehearseRelease`).
- Kotlin in your build. Oldest consumer Kotlin tested: 2.2.0 (the quickstart compiles and runs with it). Kait is built
  and tested with 2.5.0. Other versions are not checked by the gate. `kait-mcp` needs 2.3 or
  newer ([why](https://ryvn-dev.github.io/kait/compatibility/index.md#kait-mcp-needs-kotlin-23)).
- Gradle (Kotlin DSL recommended). [With Maven](https://ryvn-dev.github.io/kait/compatibility/index.md#with-maven), also declare `kotlin-stdlib`.

See [Compatibility](https://ryvn-dev.github.io/kait/compatibility/index.md) for what is tested and what the API promises.
