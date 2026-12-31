# Kait documentation

> Kait 0.4.0-alpha.2. All pages: https://ryvn-dev.github.io/kait/llms.txt

This index lists every page, by kind. If you are new here, start with the [quickstart](https://ryvn-dev.github.io/kait/quickstart/index.md).


## Get started

- [Quickstart](https://ryvn-dev.github.io/kait/quickstart/index.md): a test for the service you already have, then from an empty directory to an agent and its test
  without a key, a real model, a first tool and streaming
- [Use Kait with a coding agent](https://ryvn-dev.github.io/kait/guide/coding-agents/index.md): a prompt to paste, and how to let your coding agent read this
  documentation, with a server or without one
- [MCP server](https://ryvn-dev.github.io/kait/mcp/index.md): one command that gives Claude Code, Cursor, VS Code, Codex or OpenCode a search of these pages
- [Why Kait, and when not to use it](https://ryvn-dev.github.io/kait/guide/why/index.md): the design, the status and the roadmap
- [Modules and requirements](https://ryvn-dev.github.io/kait/modules/index.md): what each artifact holds, and the JDK and Kotlin versions it needs

## Guides

### Build an agent

- [Tools](https://ryvn-dev.github.io/kait/guide/tools/index.md): read tools, write tools with a check, what the model reads when a tool fails, MCP tools
- [Many tools](https://ryvn-dev.github.io/kait/guide/tool-search/index.md): the model finds tools with a search instead of reading all of them in every call
  (experimental)
- [Old tool results](https://ryvn-dev.github.io/kait/guide/old-tool-results/index.md): one line in place of the results of earlier questions, so that a long
  conversation does not send them all again (experimental)
- [Files](https://ryvn-dev.github.io/kait/guide/files/index.md): send a picture, PDF or sound with a message; a tool hands a file over and the application reads the bytes (experimental)
- [A tools module of your own](https://ryvn-dev.github.io/kait/guide/tools-module/index.md): tools other people can add to their agents, from a template that
  states and tests what they do (experimental)
- [Approval by a person](https://ryvn-dev.github.io/kait/guide/approval/index.md): a turn that stops before a write until someone decides, over a limit or
  always (experimental)
- [Record a write of your own code](https://ryvn-dev.github.io/kait/guide/record-a-write/index.md): `transactionStep` for your own database and `recordedWrite` for
  another system keep one write on record without an agent or a model, from Kotlin and from Java (experimental)
- [Structured output](https://ryvn-dev.github.io/kait/guide/structured-output/index.md): a data class back instead of text
- [Memory and per-request context](https://ryvn-dev.github.io/kait/guide/memory/index.md): what an agent remembers between turns, and what your tools know
  about the caller
- [Streaming](https://ryvn-dev.github.io/kait/guide/streaming/index.md): events as the run goes, failures, cancellation
- [Models](https://ryvn-dev.github.io/kait/guide/models/index.md): OpenAI, the Responses API, Ollama and other compatible servers
- [Delegating to another agent](https://ryvn-dev.github.io/kait/guide/delegation/index.md): one agent hands a task to another, and a stopped turn resumes
- [Ask several, keep n](https://ryvn-dev.github.io/kait/guide/ask-several/index.md): ask several agents at once, in memory or with the kept answers stored (experimental)
- [Run a plan](https://ryvn-dev.github.io/kait/guide/run-a-plan/index.md): one turn for each step, which may write and wait for a person, and goes on after a restart (experimental)

### Connect data

- [Answers from your documents](https://ryvn-dev.github.io/kait/guide/retrieval/index.md): search as a tool, a scope for each caller, citations you can check (experimental)
- [SQL tools](https://ryvn-dev.github.io/kait/guide/sql-tools/index.md): the model reads a SQLite database and cannot write to it (experimental)
- [File tools](https://ryvn-dev.github.io/kait/guide/file-tools/index.md): the model reads the text files of one folder, and writes there only with a check of yours (experimental)
- [Code tools](https://ryvn-dev.github.io/kait/guide/code-tools/index.md): the model writes a Python program that runs in a Docker container, with what that isolates and what it does not (experimental)

### Test and run

- [Testing](https://ryvn-dev.github.io/kait/guide/testing/index.md): offline tests with `FakeModel`
- [Search for a history that writes twice](https://ryvn-dev.github.io/kait/guide/verify/index.md): `verifyWrites` stops your application at the changes it stores, as far as its budget goes, and loses or delays its outside calls; `verifyEffects` stops a service without a store of Kait at its commits and loses the answers of the calls you wrap (both experimental)
- [Search a service on LangChain4j](https://ryvn-dev.github.io/kait/guide/langchain4j/index.md): a test in Java that stops a booking desk at each commit, two repairs, a refund made twice, and the found histories kept as files (experimental)
- [Test a service on Quarkus or Spring Boot](https://ryvn-dev.github.io/kait/guide/quarkus-spring-boot/index.md): the driver that lets a test stop a service whose framework opens its connections, what a new process is on each, and what to do when it cannot search (experimental)
- [Search the model's moves](https://ryvn-dev.github.io/kait/guide/search-moves/index.md): `searchMoves` plays the model and looks for a sequence of calls and outside events that breaks a rule of yours (experimental)
- [Ktor](https://ryvn-dev.github.io/kait/guide/ktor/index.md): serve an agent over HTTP with JSON and server-sent events
- [Tracing with OpenTelemetry](https://ryvn-dev.github.io/kait/guide/tracing/index.md): one span per run, model call and tool call, and metrics for a dashboard, without content (experimental)
- [Encrypt stored text](https://ryvn-dev.github.io/kait/guide/encrypt-stored-text/index.md): your cipher between the JDBC stores and their tables, and what stays readable (experimental)
- [Go to production](https://ryvn-dev.github.io/kait/guide/production/index.md): the defaults, and what to decide about time limits, retries, budgets and guardrails

## Recipes

- [Retry a tool call](https://ryvn-dev.github.io/kait/recipes/retry-a-tool-call/index.md): run a failed tool again before the model hears of it
- [Approve a tool call](https://ryvn-dev.github.io/kait/recipes/approve-a-tool-call/index.md): stop before a write until a person says yes (experimental)
- [Get a data class from text](https://ryvn-dev.github.io/kait/recipes/data-class-from-text/index.md): structured output with `invoke<T>`
- [A chat endpoint with memory](https://ryvn-dev.github.io/kait/recipes/chat-endpoint-with-memory/index.md): a Ktor route that remembers each user's
  conversation
- [Run on a local model with Ollama](https://ryvn-dev.github.io/kait/recipes/local-model-with-ollama/index.md): the same agent, with no key
- [Test without a network](https://ryvn-dev.github.io/kait/recipes/test-without-a-network/index.md): script the model with `FakeModel`
- [Cap the cost of a run](https://ryvn-dev.github.io/kait/recipes/cap-the-cost-of-a-run/index.md): stop a run when its tokens cost more than you allow
- [Answer from your own documents](https://ryvn-dev.github.io/kait/recipes/answers-from-your-documents/index.md): search as a tool, and the pages an answer
  was given (experimental)
- [Finish the runs a stopped instance left](https://ryvn-dev.github.io/kait/recipes/finish-stopped-runs/index.md): a job that resumes them and settles a
  write that was cut off (experimental)

## Reference

- [Errors](https://ryvn-dev.github.io/kait/errors/index.md): every `KAIT-E` code, what it means, and what to do
- [API by name](https://ryvn-dev.github.io/kait/api-by-name/): every name you import or write in a builder, what it is,
  and the page that explains it
- [Ktor error mapping](https://ryvn-dev.github.io/kait/ktor-errors/index.md): how `kait-ktor` maps errors to HTTP responses
- [Completed tool calls](https://ryvn-dev.github.io/kait/completed-tool-calls/index.md): which tool calls KAIT-E101 says ran before the step limit, and
  what that does not say
- [Limits, retries and middleware](https://ryvn-dev.github.io/kait/production/index.md): what each limit, retry and hook does, budgets, guardrails, tool
  limits, observability, and long conversations
- [Approval turns](https://ryvn-dev.github.io/kait/approval-in-the-loop/index.md): the experimental turns that pause for a person's approval, what is stored
  and what is enforced where
- [Durable steps](https://ryvn-dev.github.io/kait/durable-steps/index.md): experimental durable steps that record work before it runs and do not repeat a
  step whose result was recorded, and [what happened to a run](https://ryvn-dev.github.io/kait/durable-steps/index.md#what-happened-to-this-run) that stopped
- [Conversation and execution stores](https://ryvn-dev.github.io/kait/stores/index.md): the experimental stores, in memory and over JDBC
- [Streamed events](https://ryvn-dev.github.io/kait/events/index.md): the event envelope, ordering, de-duplication, and schema versions
- [Tool call states](https://ryvn-dev.github.io/kait/tool-operation-states/index.md): every state of a call and every move between them
- [Compatibility](https://ryvn-dev.github.io/kait/compatibility/index.md): tested JDK and Kotlin versions, stable and experimental API,
  [the order of an upgrade with JDBC tables](https://ryvn-dev.github.io/kait/compatibility/index.md#upgrading-jdbc-tables), how breaking
  changes are announced
- [API reference](https://ryvn-dev.github.io/kait/api/): every public declaration with its documentation;
  `./gradlew apiDocs` writes it to `build/api-docs/index.html`

## Guarantees

- [Guarantees](https://ryvn-dev.github.io/kait/guarantees/index.md): each guarantee about tool calls, approvals, stores and errors, where it is enforced,
  the tests that exercise it, its evidence level, and what it leaves out
- [Limitations](https://ryvn-dev.github.io/kait/limitations/index.md): what Kait does not do in this release
- [Architecture](https://ryvn-dev.github.io/kait/architecture/index.md): the module graph and the path of one approved write
- [Threat model](https://ryvn-dev.github.io/kait/threat-model/index.md): what Kait defends against, what it trusts, the known holes and bugs
- [Threat model details](https://ryvn-dev.github.io/kait/threat-model-details/index.md): the long form, part by part

### Evidence

- [Coverage ledger](https://ryvn-dev.github.io/kait/coverage-ledger/index.md): what the tests check, section by section, and the known gaps
- [Acceptance scenarios](https://ryvn-dev.github.io/kait/acceptance-scenarios/index.md): the thirteen scenarios the runtime work aims at
