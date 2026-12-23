# Kait

AI agents in ordinary Kotlin.

> Status: alpha. `0.2.0-alpha.2` is on Maven Central, and the API may change before 1.0.
> This page describes that version; the [changelog](CHANGELOG.md) lists what to change when you upgrade.

## Your first agent

You need JDK 17 or newer and Gradle. In an empty directory, create `src/main/kotlin/Main.kt`:

<!-- snippet: examples/hello/src/main/kotlin/Main.kt -->
```kotlin
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi

suspend fun main() {
    val agent = createAgent {
        model = openAi("gpt-6-luna")
        systemPrompt = "You are a helpful assistant."
    }
    println(agent.invoke("Explain coroutines in one sentence.").text)
}
```

`build.gradle.kts`, the whole file:

<!-- illustrative: Gradle build file; the version is the release on Maven Central. -->
```kotlin
plugins {
    kotlin("jvm") version "2.5.0"
    kotlin("plugin.serialization") version "2.5.0"
    application
}

repositories { mavenCentral() }

dependencies {
    implementation("io.github.ryvn-dev:kait:0.2.0-alpha.2")
}

application { mainClass.set("MainKt") }
```

`settings.gradle.kts` needs one line: `rootProject.name = "hello-kait"`. With Maven, also [declare `kotlin-stdlib`](docs/compatibility.md#with-maven).

Set your OpenAI key and run it (`gradle run` does the same in a directory without the Gradle wrapper):

```bash
export OPENAI_API_KEY=sk-...
./gradlew run
```

It prints one answer from the model, for example (the wording changes from run to run; until your project adds an
SLF4J logging backend, three `SLF4J(W)` warning lines come first):

```text
Coroutines let a function pause while it waits, so asynchronous code reads like ordinary sequential code.
```

`openAi` reads the key from `OPENAI_API_KEY`, for OpenAI's own host only; a key from elsewhere is
`openAi("gpt-6-luna", ApiKey(secret))`. If the variable is not set, nothing is sent and the program stops with:

```text
Exception in thread "main" dev.ryvn.kait.KaitConfigurationException: KAIT-E225: openAi has no apiKey for api.openai.com, which needs one, so nothing was sent. Set the environment variable OPENAI_API_KEY, which is read for https://api.openai.com when you pass no apiKey, or pass apiKey = ApiKey(...). A server that needs no key, such as Ollama or vLLM, takes its own baseUrl.
```

If the key is wrong, the first call fails with HTTP 401:

```text
Exception in thread "main" dev.ryvn.kait.ProviderException: KAIT-E301: Provider error (HTTP 401) from https://api.openai.com/v1/chat/completions: <message from OpenAI> The server refused the key: check OPENAI_API_KEY or the apiKey you passed.
```

Every error code, and what to do about it, is in the [error reference](docs/errors.md). A model on your own machine, such
as Ollama, takes `baseUrl = "http://localhost:11434/v1"` and no key: see [Models](docs/guide/models.md).

## Give it a tool

A tool is a function the model can ask for, with a `@Serializable` data class for its arguments. Replace `Main.kt`:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/firsttool/FirstTool.kt -->
```kotlin
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi
import kotlinx.serialization.Serializable

@Serializable
data class City(val name: String)

suspend fun main() {
    val agent = createAgent {
        model = openAi("gpt-6-luna", reasoningEffort = "none")
        tools {
            readTool<City>("weather", "Current weather in a city") { city ->
                "Sunny, 21 °C in ${city.name}"
            }
        }
    }
    println(agent.invoke("What is the weather in Oslo?").text)
}
```

Kait sends the tool's name, description and argument schema to the model, runs your function when the model
asks, and sends the result back until the model answers. `reasoningEffort = "none"` is there because `gpt-6-luna`
calls tools on Chat Completions only with it. Tools that change things, such as placing an order, and what
happens when a tool fails: [Tools](docs/guide/tools.md).

## Watch it answer

`agent.stream` gives the answer piece by piece as a Kotlin `Flow` ([Streaming](docs/guide/streaming.md)). In
`Main.kt`, replace the `println` line with this, and add the import at the top of the file:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/streaming/Streaming.kt#stream -->
```kotlin
import dev.ryvn.kait.AgentEvent

agent.stream("Write a haiku about Kotlin.").collect { event ->
    when (event) {
        is AgentEvent.Token -> print(event.text)
        is AgentEvent.ToolStarted -> println("\n[calling ${event.name}]")
        is AgentEvent.Completed -> println("\n[done: ${event.usage}]")
        else -> Unit
    }
}
```

## Test it without an API key

`kait-test` ships `FakeModel`, a model that answers from a script, so tests need no key and no network.
[Testing](docs/guide/testing.md) has the dependency line, a first test, and scripted tool calls and errors.

## What to read next

- [Tools](docs/guide/tools.md): read tools, tools that change things, approval by a person
- [Structured output](docs/guide/structured-output.md): a data class back instead of text
- [Conversation memory and per-request context](docs/guide/memory.md)
- [Streaming](docs/guide/streaming.md): events as the run goes, failures, cancellation
- [Ktor](docs/guide/ktor.md): serve an agent over HTTP
- [Testing](docs/guide/testing.md): offline tests with `FakeModel`
- [Search for a history that writes twice](docs/guide/verify.md): stops, lost answers and late effects tried on your application (experimental)
- [Models](docs/guide/models.md): OpenAI, Ollama and other compatible servers
- [Production](docs/guide/production.md): defaults, time limits, retries, budgets
- [Errors](docs/errors.md): every `KAIT-E` code and what to do about it; for a stored run that stopped, `store.runRecord(runId)`: [What happened to this run?](docs/durable-steps.md#what-happened-to-this-run)
- [Why Kait, and when not to use it](docs/guide/why.md): the design, the status and the roadmap
- [Examples](examples/README.md): small apps that build in this repository
- [All documentation](docs/README.md), including what Kait guarantees, what it does not do yet, and the [threat model](docs/threat-model.md)

## Modules

| Module | What it is |
|---|---|
| `kait` | Default dependency: `kait-core`, `kait-middleware`, and `kait-openai` in one artifact, no code of its own |
| `kait-api` | Contracts: agent, model, tool, middleware, store and error types; `kait-core` brings it in. Providers, middleware and stores depend on it alone |
| `kait-core` | `createAgent`, middleware hooks, tools, state, checkpointer interface, retry, call limits, budget, write checks, in-memory stores; turns that pause for a person's approval (`start`, `decide`, `resume`; opt-in, may change before 1.0, see [API stability](docs/compatibility.md)) |
| `kait-middleware` | Optional middleware: guardrails, tool timeouts and output limits, run listeners, summarization |
| `kait-openai` | OpenAI provider: Chat Completions (OpenAI-compatible servers) and Responses API modes |
| `kait-ktor` | Ktor plugin: JSON + SSE chat routes, auth-namespaced history; turn routes (`kaitTurns`), run observation routes (`kaitRuns`) and a route that answers one typed value (`kaitStructuredOutput`), all opt-in and subject to change before 1.0 |
| `kait-mcp` | Experimental MCP adapter (official Kotlin SDK): import external MCP tools as gated Kait tools, export Kait tools to an MCP server. Experimental and unpublished for the alpha; not in the default `kait` artifact |
| `kait-otel` | Experimental OpenTelemetry listener: one span per run, model call and tool call, without prompts, arguments or results; depends on the OpenTelemetry API only. Experimental and unpublished for the alpha; not in the default `kait` artifact ([tracing](docs/guide/tracing.md)) |
| `kait-rag` | Experimental retrieval: `searchTools` over an index of your own or a small in-memory one, with a scope for each caller and citations you can check. No embeddings or vector store. Experimental and unpublished for the alpha; not in the default `kait` artifact ([guide](docs/guide/retrieval.md)) |
| `kait-rag-pdf` | Experimental PDF import for `kait-rag`: the text of an uploaded PDF by page, with the page number on every source; scanned, locked, damaged and oversized files are told apart. Experimental and unpublished for the alpha; not in the default `kait` artifact ([module README](kait-rag-pdf/README.md)) |
| `kait-store-jdbc` | Experimental JDBC stores (SQLite, PostgreSQL) for conversations and for turns that pause for a person, so a paused turn resumes after a restart. Not in the default `kait` artifact; bring your own JDBC driver. On Maven Central from 0.2.0-alpha.2 ([stores](docs/stores.md)) |
| `kait-tools-sheets` | Experimental tools over a workbook or CSV file a user uploaded: the model reads its sheets, and `importTo` makes a SQLite database of it for the SQL tools. Experimental and unpublished for the alpha; not in the default `kait` artifact ([uploaded sheets](kait-tools-sheets/README.md)) |
| `kait-tools-sql` | Experimental SQL tools: the model lists the tables of a SQLite database, describes them and runs a SELECT; it cannot write. Experimental and unpublished for the alpha; not in the default `kait` artifact ([SQL tools](docs/guide/sql-tools.md)) |
| `kait-test` | `FakeModel` for offline tests; `ExecutionStoreContract` (opt-in) for authors of an execution store |

On the Java module path each published jar is an automatic module with a
fixed name: `kait` is `dev.ryvn.kait`, the others `dev.ryvn.kait.<suffix>`
(`kait-api` is `dev.ryvn.kait.api`, `kait-core` is `dev.ryvn.kait.core`, and
so on), declared as `Automatic-Module-Name` in the jar manifest.

## Requirements

- Java 17 bytecode; the release gates run on JDK 21 (`preflight`) and
  JDK 17 (`rehearseRelease`)
- Kotlin in your build: Oldest consumer Kotlin tested: 2.2.0 (the quickstart
  compiles and runs with it). Kait is built and tested with 2.5.0; other
  versions are not checked by the gate.
- Gradle (Kotlin DSL recommended)

See [Compatibility](docs/compatibility.md) for what is tested
and what the API promises.

## Contributing

Issues and pull requests are welcome. If you are new, look for issues labeled
`good first issue`.

## License

Apache License 2.0. See [LICENSE](LICENSE).
