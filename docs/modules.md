# Modules and requirements

One dependency is enough to start: `io.github.ryvn-dev:kait`. The others are for Ktor routes, for tests, for a database, and
for the experimental parts.

## Modules

| Module | What it is |
|---|---|
| `kait` | Default dependency: `kait-core`, `kait-middleware`, and `kait-openai` in one artifact, no code of its own |
| `kait-api` | Contracts: agent, model, tool, middleware, store and error types. `kait-core` brings it in. Providers, middleware and stores depend on it alone |
| `kait-core` | `createAgent`, middleware hooks, tools, state, checkpointer interface, retry, call limits, budget, write checks, in-memory stores. Turns that pause for a person's approval (`start`, `decide`, `resume`) are opt-in and may change before 1.0 ([API stability](compatibility.md)) |
| `kait-middleware` | Optional middleware: guardrails, tool timeouts and output limits, run listeners, summarization |
| `kait-openai` | OpenAI provider: Chat Completions (OpenAI-compatible servers) and Responses API modes |
| `kait-ktor` | Ktor plugin: JSON + SSE chat routes, auth-namespaced history. Turn routes (`kaitTurns`), run observation routes (`kaitRuns`) and a route that answers one typed value (`kaitStructuredOutput`) are opt-in and subject to change before 1.0 |
| `kait-mcp` | MCP adapter (official Kotlin SDK): import external MCP tools as gated Kait tools, export Kait tools to an MCP server. Experimental and unpublished for the alpha, not in the default `kait` artifact |
| `kait-otel` | OpenTelemetry listener: one span per run, model call and tool call, without prompts, arguments or results. Depends on the OpenTelemetry API only. Experimental and unpublished for the alpha, not in the default `kait` artifact ([tracing](guide/tracing.md)) |
| `kait-rag` | Retrieval: `searchTools` over an index of your own or a small in-memory one, with a scope for each caller and citations you can check. No embeddings or vector store. Experimental and unpublished for the alpha, not in the default `kait` artifact ([guide](guide/retrieval.md)) |
| `kait-store-jdbc` | Experimental JDBC stores (SQLite, PostgreSQL) for conversations and for turns that pause for a person, so a paused turn resumes after a restart. Not in the default `kait` artifact. Bring your own JDBC driver. On Maven Central from 0.2.0-alpha.2 ([stores](stores.md)) |
| `kait-tools-sql` | SQL tools: the model lists the tables of a SQLite database, describes them and runs a SELECT. It cannot write. Experimental and unpublished for the alpha, not in the default `kait` artifact ([SQL tools](guide/sql-tools.md)) |
| `kait-test` | `FakeModel` for offline tests; `ExecutionStoreContract` (opt-in) for authors of an execution store |

[Architecture](architecture.md) shows how they depend on each other.

After 0.2.0-alpha.2 each jar and sources jar also holds its public API as text, one declaration per line:
`META-INF/kait/<artifactId>.api.txt` (`kait-api.api.txt` in `kait-api`). A coding agent can read it without a network.

On the Java module path each published jar is an automatic module with a fixed name. `kait` is `dev.ryvn.kait`, and the
others are `dev.ryvn.kait.<suffix>`: `kait-api` is `dev.ryvn.kait.api`, `kait-core` is `dev.ryvn.kait.core`, and so on.
The jar manifest declares the name as `Automatic-Module-Name`.

## Requirements

- Java 17 bytecode. The release gates run on JDK 21 (`preflight`) and JDK 17 (`rehearseRelease`).
- Kotlin in your build. Oldest consumer Kotlin tested: 2.2.0 (the quickstart compiles and runs with it). Kait is built
  and tested with 2.5.0. Other versions are not checked by the gate.
- Gradle (Kotlin DSL recommended). [With Maven](compatibility.md#with-maven), also declare `kotlin-stdlib`.

See [Compatibility](compatibility.md) for what is tested and what the API promises.
