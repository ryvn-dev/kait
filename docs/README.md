# Kait documentation

Start with the [README](../README.md): it runs a first agent in a few minutes.

## Guides

One task each, in the order most projects need them:

- [Tools](guide/tools.md): read tools, write tools with a check, approval by a person, MCP tools
- [Structured output](guide/structured-output.md): a data class back instead of text
- [Conversation memory and per-request context](guide/memory.md)
- [Streaming](guide/streaming.md): events as the run goes, failures, cancellation
- [Ktor](guide/ktor.md): serve an agent over HTTP with JSON and server-sent events
- [Testing](guide/testing.md): offline tests with `FakeModel`
- [Search for a history that writes twice](guide/verify.md): `verifyWrites` stops your application at every change it stores and loses or delays its outside calls (experimental)
- [Models](guide/models.md): OpenAI, the Responses API, Ollama and other compatible servers
- [Delegating to another agent](guide/delegation.md): one agent hands a task to another, and a stopped turn resumes
- [Production](guide/production.md): defaults, time limits, retries, budgets, guardrails
- [SQL tools](guide/sql-tools.md): the model reads a SQLite database and cannot write to it (experimental)
- [Answers from your documents](guide/retrieval.md): search as a tool, a scope for each caller, citations you can check (experimental)
- [Tracing with OpenTelemetry](guide/tracing.md): one span per run, model call and tool call, without content (experimental)
- [Why Kait, and when not to use it](guide/why.md): the design, the status and the roadmap

## Reference

- [errors.md](errors.md): every `KAIT-E` code, what it means, and what to do.
- [completed-tool-calls.md](completed-tool-calls.md): which tool
  calls KAIT-E101 says ran before the step limit, and what that does
  not say.
- [guarantees.md](guarantees.md): each guarantee about tool
  calls, approvals, stores and errors, where it is enforced, the tests
  that exercise it, its evidence level, and what it leaves out.
- [threat-model.md](threat-model.md): what Kait defends against, what it trusts, the known holes and bugs; the long form is in [threat-model-details.md](threat-model-details.md).
- [architecture.md](architecture.md): the module graph and the path of one approved write; every state of a call is in [tool-operation-states.md](tool-operation-states.md).
- [production.md](production.md): middleware hooks, budgets,
  guardrails, tool limits, observability, and long conversations.
- [approval-in-the-loop.md](approval-in-the-loop.md): the experimental turns that pause for a person's approval,
  what is stored and what is enforced where.
- [stores.md](stores.md): the experimental conversation and
  execution stores, in memory and over JDBC.
- [durable-steps.md](durable-steps.md): experimental durable
  steps that record work before it runs and do not repeat a step
  whose result was recorded, and
  [what happened to a run](durable-steps.md#what-happened-to-this-run)
  that stopped.
- [events.md](events.md): the streamed event envelope,
  ordering, de-duplication, and schema versions.
- [ktor-errors.md](ktor-errors.md): how `kait-ktor` maps
  errors to HTTP responses.
- [compatibility.md](compatibility.md): tested JDK and Kotlin
  versions, stable and experimental API, how breaking changes are
  announced.
- [limitations.md](limitations.md): what Kait does not do in
  this release.
- API reference: run `./gradlew apiDocs` and open
  `build/api-docs/index.html`. After 0.2.0-alpha.2 each jar and sources jar
  also holds its public API as text, `META-INF/kait/<artifactId>.api.txt`
  (`kait-api.api.txt` in `kait-api`).
