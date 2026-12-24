# Kait documentation

Every page, in reading order.

<!-- The menu of the documentation site is made from this list: a `##` heading is a group, and the link that starts an item is a page. -->

## Start

- [Your first agent](../README.md): the README; it runs a first agent in a few minutes
- [Why Kait, and when not to use it](guide/why.md): the design, the status and the roadmap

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
- [SQL tools](guide/sql-tools.md): the model reads a SQLite database and cannot write to it (experimental)
- [Code tools](guide/code-tools.md): the model writes a Python program that runs in a Docker container, with what that isolates and what it does not (experimental)
- [Answers from your documents](guide/retrieval.md): search as a tool, a scope for each caller, citations you can check (experimental)

## Guarantees and limits

- [Guarantees](guarantees.md): each guarantee about tool calls, approvals, stores and errors, where it is enforced,
  the tests that exercise it, its evidence level, and what it leaves out
- [Limitations](limitations.md): what Kait does not do in this release
- [Compatibility](compatibility.md): tested JDK and Kotlin versions, stable and experimental API, how breaking
  changes are announced
- [Threat model](threat-model.md): what Kait defends against, what it trusts, the known holes and bugs
- [Threat model details](threat-model-details.md): the long form, part by part
- [Coverage ledger](coverage-ledger.md): what the tests check, section by section, and the known gaps
- [Acceptance scenarios](acceptance-scenarios.md): the twelve scenarios the runtime work aims at

## Production

- [Production](guide/production.md): defaults, time limits, retries, budgets, guardrails
- [Production controls](production.md): middleware hooks, budgets, guardrails, tool limits, observability, and long
  conversations
- [Tracing with OpenTelemetry](guide/tracing.md): one span per run, model call and tool call, without content (experimental)

## Errors

- [Errors](errors.md): every `KAIT-E` code, what it means, and what to do
- [Completed tool calls](completed-tool-calls.md): which tool calls KAIT-E101 says ran before the step limit, and
  what that does not say
- [Ktor error mapping](ktor-errors.md): how `kait-ktor` maps errors to HTTP responses

## Reference

- [Approval in the agent loop](approval-in-the-loop.md): the experimental turns that pause for a person's approval,
  what is stored and what is enforced where
- [Conversation and execution stores](stores.md): the experimental stores, in memory and over JDBC
- [Durable steps](durable-steps.md): experimental durable steps that record work before it runs and do not repeat a
  step whose result was recorded, and [what happened to a run](durable-steps.md#what-happened-to-this-run) that stopped
- [Streamed events](events.md): the event envelope, ordering, de-duplication, and schema versions
- [Architecture](architecture.md): the module graph and the path of one approved write
- [Tool call states](tool-operation-states.md): every state of a call and every move between them
- API reference: on the site it is the last item of the menu; `./gradlew apiDocs` writes it alone to
  `build/api-docs/index.html`. After 0.2.0-alpha.2 each jar and sources jar also holds its public API as text,
  `META-INF/kait/<artifactId>.api.txt` (`kait-api.api.txt` in `kait-api`)
