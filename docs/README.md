# Kait documentation

This index lists every page, by kind. If you are new here, start with the [quickstart](quickstart.md).

<!-- The menu of the documentation site is made from this list: `##` is a tab, `###` a group in it, and the link that starts an item a page. The sentence after the link describes the page to search engines and coding agents. -->

## Get started

- [Quickstart](quickstart.md): a test for the service you already have, then from an empty directory to an agent and its test
  without a key, a real model, a first tool and streaming
- [Use Kait with a coding agent](guide/coding-agents.md): a prompt to paste, and how to let your coding agent read this
  documentation, with a server or without one
- [MCP server](mcp.md): one command that gives Claude Code, Cursor, VS Code, Codex or OpenCode a search of these pages
- [Why Kait, and when not to use it](guide/why.md): the design, the status and the roadmap
- [Modules and requirements](modules.md): what each artifact holds, and the JDK and Kotlin versions it needs

## Guides

### Build an agent

- [Tools](guide/tools.md): read tools, write tools with a check, what the model reads when a tool fails, MCP tools
- [Many tools](guide/tool-search.md): the model finds tools with a search instead of reading all of them in every call
  (experimental)
- [Old tool results](guide/old-tool-results.md): one line in place of the results of earlier questions, so that a long
  conversation does not send them all again (experimental)
- [Files](guide/files.md): send a picture, PDF or sound with a message; a tool hands a file over and the application reads the bytes (experimental)
- [A tools module of your own](guide/tools-module.md): tools other people can add to their agents, from a template that
  states and tests what they do (experimental)
- [Approval by a person](guide/approval.md): a turn that stops before a write until someone decides, over a limit or
  always (experimental)
- [Record a write of your own code](guide/record-a-write.md): `transactionStep` for your own database and `recordedWrite` for
  another system keep one write on record without an agent or a model, from Kotlin and from Java (experimental)
- [Structured output](guide/structured-output.md): a data class back instead of text
- [Memory and per-request context](guide/memory.md): what an agent remembers between turns, and what your tools know
  about the caller
- [Streaming](guide/streaming.md): events as the run goes, failures, cancellation
- [Models](guide/models.md): OpenAI, the Responses API, Ollama and other compatible servers
- [Delegating to another agent](guide/delegation.md): one agent hands a task to another, and a stopped turn resumes
- [Ask several, keep n](guide/ask-several.md): ask several agents at once, in memory or with the kept answers stored (experimental)
- [Run a plan](guide/run-a-plan.md): one turn for each step, which may write and wait for a person, and goes on after a restart (experimental)

### Connect data

- [Answers from your documents](guide/retrieval.md): search as a tool, a scope for each caller, citations you can check (experimental)
- [SQL tools](guide/sql-tools.md): the model reads a SQLite database and cannot write to it (experimental)
- [File tools](guide/file-tools.md): the model reads the text files of one folder, and writes there only with a check of yours (experimental)
- [Code tools](guide/code-tools.md): the model writes a Python program that runs in a Docker container, with what that isolates and what it does not (experimental)

### Test and run

- [Testing](guide/testing.md): offline tests with `FakeModel`
- [Search for a history that writes twice](guide/verify.md): `verifyWrites` stops your application at the changes it stores, as far as its budget goes, and loses or delays its outside calls; `verifyEffects` stops a service without a store of Kait at its commits and loses the answers of the calls you wrap (both experimental)
- [Search a service on LangChain4j](guide/langchain4j.md): a test in Java that stops a booking desk at each commit, two repairs, a refund made twice, and the found histories kept as files (experimental)
- [Test a service on Quarkus or Spring Boot](guide/quarkus-spring-boot.md): the driver that lets a test stop a service whose framework opens its connections, what a new process is on each, and what to do when it cannot search (experimental)
- [Search the model's moves](guide/search-moves.md): `searchMoves` plays the model and looks for a sequence of calls and outside events that breaks a rule of yours (experimental)
- [Ktor](guide/ktor.md): serve an agent over HTTP with JSON and server-sent events
- [Tracing with OpenTelemetry](guide/tracing.md): one span per run, model call and tool call, and metrics for a dashboard, without content (experimental)
- [Encrypt stored text](guide/encrypt-stored-text.md): your cipher between the JDBC stores and their tables, and what stays readable (experimental)
- [Go to production](guide/production.md): the defaults, and what to decide about time limits, retries, budgets and guardrails

## Recipes

- [Retry a tool call](recipes/retry-a-tool-call.md): run a failed tool again before the model hears of it
- [Approve a tool call](recipes/approve-a-tool-call.md): stop before a write until a person says yes (experimental)
- [Get a data class from text](recipes/data-class-from-text.md): structured output with `invoke<T>`
- [A chat endpoint with memory](recipes/chat-endpoint-with-memory.md): a Ktor route that remembers each user's
  conversation
- [Run on a local model with Ollama](recipes/local-model-with-ollama.md): the same agent, with no key
- [Test without a network](recipes/test-without-a-network.md): script the model with `FakeModel`
- [Cap the cost of a run](recipes/cap-the-cost-of-a-run.md): stop a run when its tokens cost more than you allow
- [Answer from your own documents](recipes/answers-from-your-documents.md): search as a tool, and the pages an answer
  was given (experimental)
- [Finish the runs a stopped instance left](recipes/finish-stopped-runs.md): a job that resumes them and settles a
  write that was cut off (experimental)

## Reference

- [Errors](errors.md): every `KAIT-E` code, what it means, and what to do
- [API by name](https://ryvn-dev.github.io/kait/api-by-name/): every name you import or write in a builder, what it is,
  and the page that explains it
- [Ktor error mapping](ktor-errors.md): how `kait-ktor` maps errors to HTTP responses
- [Completed tool calls](completed-tool-calls.md): which tool calls KAIT-E101 says ran before the step limit, and
  what that does not say
- [Limits, retries and middleware](production.md): what each limit, retry and hook does, budgets, guardrails, tool
  limits, observability, and long conversations
- [Approval turns](approval-in-the-loop.md): the experimental turns that pause for a person's approval, what is stored
  and what is enforced where
- [Durable steps](durable-steps.md): experimental durable steps that record work before it runs and do not repeat a
  step whose result was recorded, and [what happened to a run](durable-steps.md#what-happened-to-this-run) that stopped
- [Conversation and execution stores](stores.md): the experimental stores, in memory and over JDBC
- [Streamed events](events.md): the event envelope, ordering, de-duplication, and schema versions
- [Tool call states](tool-operation-states.md): every state of a call and every move between them
- [Compatibility](compatibility.md): tested JDK and Kotlin versions, stable and experimental API,
  [the order of an upgrade with JDBC tables](compatibility.md#upgrading-jdbc-tables), how breaking
  changes are announced
- [API reference](https://ryvn-dev.github.io/kait/api/): every public declaration with its documentation;
  `./gradlew apiDocs` writes it to `build/api-docs/index.html`

## Guarantees

- [Guarantees](guarantees.md): each guarantee about tool calls, approvals, stores and errors, where it is enforced,
  the tests that exercise it, its evidence level, and what it leaves out
- [Limitations](limitations.md): what Kait does not do in this release
- [Architecture](architecture.md): the module graph and the path of one approved write
- [Threat model](threat-model.md): what Kait defends against, what it trusts, the known holes and bugs
- [Threat model details](threat-model-details.md): the long form, part by part

### Evidence

- [Coverage ledger](coverage-ledger.md): what the tests check, section by section, and the known gaps
- [Acceptance scenarios](acceptance-scenarios.md): the thirteen scenarios the runtime work aims at
