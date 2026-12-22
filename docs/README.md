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
- [Models](guide/models.md): OpenAI, the Responses API, Ollama and other compatible servers
- [Production](guide/production.md): defaults, time limits, retries, budgets, guardrails
- [Tracing with OpenTelemetry](guide/tracing.md): one span per run, model call and tool call, without content (experimental)
- [Why Kait, and when not to use it](guide/why.md): the design, the status and the roadmap

## Reference

- [errors.md](errors.md): every `KAIT-E` code, what it means, and what to do.
- [guarantees.md](guarantees.md): each guarantee about tool
  calls, approvals, stores and errors, where it is enforced, the tests
  that exercise it, its evidence level, and what it leaves out.
- [production.md](production.md): middleware hooks, budgets,
  guardrails, tool limits, observability, and long conversations.
- [approval-in-the-loop.md](approval-in-the-loop.md): the experimental turns that pause for a person's approval,
  what is stored and what is enforced where.
- [stores.md](stores.md): the experimental conversation and
  execution stores, in memory and over JDBC.
- [durable-steps.md](durable-steps.md): experimental durable
  steps that record work before it runs and never repeat it, and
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
  `build/api-docs/index.html`.
