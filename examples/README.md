# Examples

Apps that build inside this repository, from the quickstart's first program to a service that pauses for a person's
approval.

- [`hello`](hello) — the quickstart's first program: one agent, one question, one answer, in one file with no
  tests. It needs `OPENAI_API_KEY`: `./gradlew :examples:hello:run`.

- [`tools-module-template`](tools-module-template) — a module of tools for other people's agents, to copy: it
  depends on `kait-api` alone ([guide](../docs/guide/tools-module.md)).

Sixteen small apps under `examples/`, each one file of application code
plus tests that run on `FakeModel`. With `OPENAI_API_KEY` set they call
a real model; without it they say so and fall back to a fake one,
except `approval-ktor-postgres`, `child-agent` and `code-chart`, whose
models are always scripted.

- [`ktor-chat`](ktor-chat) — a Ktor chat endpoint with one
  tool behind Basic auth, so every user gets their own history.
- [`structured-output`](structured-output) — `invoke<T>()`
  into a data class, and what the caller gets when the output stays invalid.
- [`fake-model-testing`](fake-model-testing) — testing an
  agent offline: tool loop, tool error, provider failure, streaming events.
- [`ktor-streaming-middleware`](ktor-streaming-middleware) —
  an SSE order assistant with a budget, a tool timeout, and a cancel
  tool only admins may run.
- [`plan-and-execute`](plan-and-execute) — plan-and-execute as
  one plain Kotlin function: typed plan, gated write tool, bounded
  replanning, one shared budget.
- [`evaluate-then-grow`](evaluate-then-grow) — Labs concept
  reproduction of DAGent evaluate-then-grow planning in plain Kotlin,
  with a fixed-plan baseline and tool-call counts (not the paper's
  training or benchmark results).
- [`react-chat`](react-chat) — a local demo (no login;
  not for deployment) of a ReAct chat API with a frontend: streaming answer, visible model/tool steps,
  run snapshot, and a human approval prompt before a write tool
  executes.
- [`booking`](booking) — a booking agent whose write tool
  books only the offer the user confirmed, keyed by the intent id.
- [`durable-approval`](durable-approval) — a payout that
  waits for a human approval and survives restarts, on the
  experimental execution store. Surviving restarts needs the JDBC
  store in `kait-store-jdbc`, experimental and on Maven Central from
  `0.2.0-alpha.2`.
- [`sheet-chat`](sheet-chat) — questions about a workbook or CSV file a user
  uploaded: imported into SQLite, then read with SELECTs the model writes.
  With a Docker daemon it also draws a chart, which comes back as a file
  of the answer; uploads and charts are there after a restart.
- [`child-agent`](child-agent) — a shop agent hands a reservation to a
  warehouse agent, whose API key expires after the write; the turn
  resumes and reserves once.
- [`pdf-chat`](pdf-chat) — questions about an uploaded PDF, answered with
  the file and page of every source, checked by code: by topic, by exact
  wording and count, or by page; needs a key to run.
- [`ktor-two-tenant`](ktor-two-tenant) — one agent served to
  two tenants over Ktor, with a test kit for the tenant boundary.
- [`approval-ktor-postgres`](approval-ktor-postgres) — a Ktor
  service whose agent pauses for a person before a booking, on the
  experimental turn routes and the JDBC execution store (SQLite or
  PostgreSQL), decided by a second person and resumed after a restart;
  two demo principals, no authentication of its own.
- [`code-chart`](code-chart) — rows in a CSV file become a chart: the
  scripted model writes a plotting program, it runs in a Docker container
  with the experimental `kait-tools-code`, and the PNG comes back as a
  file of the answer. Needs a Docker daemon and the image built from the example's
  Dockerfile.
- [`meeting-notes`](meeting-notes) — an agent searches the notes in a team's
  folder and edits its list of decisions with the experimental
  `kait-tools-files`; a check in the application says which writes it may make.

Run one from the repository root:

```bash
./gradlew :examples:ktor-chat:run
./gradlew :examples:ktor-chat:test
```

`live-test` runs a real endpoint through invoke, streaming, tool calls, structured output, a picture and a PDF; see
[Models](../docs/guide/models.md#check-your-endpoint).

## Using an example in your own project

The examples depend on the modules in this repository, written `project(":kait-core")` and similar in each
`build.gradle.kts`, and take their versions from `gradle/libs.versions.toml`. In your own project, use the published
coordinates instead: `implementation("io.github.ryvn-dev:kait:0.3.0-alpha.1")` brings `kait-core`,
`kait-middleware` and `kait-openai`; add `io.github.ryvn-dev:kait-ktor` for the Ktor routes and
`io.github.ryvn-dev:kait-test` for `FakeModel` in tests. The experimental JDBC stores are
`io.github.ryvn-dev:kait-store-jdbc`; `kait-mcp`, `kait-otel`, `kait-rag`, `kait-rag-langchain4j`, `kait-rag-pdf`,
`kait-strategies`, `kait-tools-code`, `kait-tools-sheets` and `kait-tools-sql` are published from
0.3.0-alpha.1, and `kait-tools-files` from the release after it.

`ktor-chat` puts `kait-test` on its main class path on purpose: without `OPENAI_API_KEY` it answers from
`FakeModel` so it runs offline. In your own application, keep `kait-test` in `testImplementation`.
