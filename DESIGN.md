# Kait Design Document

**Kait — Kotlin AI Toolkit** (pronounced "kite")

This document records Kait's positioning, MVP scope, API design, and the
trade-offs behind them. The README is the public face; this file is the
decision record for maintainers.

## 1. Positioning

One sentence: **Build agents that humans and coding agents can
reason about.** Kait is a pragmatic, verification-native agent
runtime for Kotlin: every guarantee must have an enforcement
boundary and a verification boundary, and verification-native is
a design condition, not a claim of formal verification (positioning
set 2026-12-21; it replaces "build agents at the speed of thought").
A lightweight, Kotlin-native agent toolkit designed for
developers and coding agents — correctness by construction, simplicity
by default. The core product metric is Time to First Correct Agent:
natural-language requirement to first executable agent passing its
behaviour tests, in time and repair rounds (compile success,
first-test pass, boilerplate, tool-contract violations). It is a
hypothesis under measurement, not a claim: no comparative result
exists yet, and public text must keep it that way until the booking
AX benchmark (five cumulative stages, competitors with full official
tooling) reads out. The three philosophies stand unchanged — Calm
Technology, Agent Experience, thinking-order writing; speed of
thought and TTFC express and measure them, they do not replace them.
Kotlin is the programming model and orchestration
language; the differentiation is that the obvious way to write an agent is the
correct way, with calm defaults and risk made explicit only where it
matters (quiet by default, explicit at risk).

Target users:

- Kotlin backend developers, Ktor users first.
- Developers adding an agent to an existing service (support, summarization,
  classification, tool calling) who do not want to switch frameworks or
  adopt a whole ecosystem to do it.
- Python developers moving to Kotlin who already know LangChain's agent and
  middleware concepts and want them to transfer.
- Coding agents integrating Kait into a user's project: predictable
  names, one obvious way per task, compile-time errors, diagnostics
  that name the fix, offline tests. Agent experience (AX) is a design
  target alongside DX.

The gap (observed 2026-12):

- LangChain4j is the most complete JVM option, but its API is Java-style
  interfaces and annotations.
- Spring AI is bound to Spring Boot.
- Koog, JetBrains' Kotlin agent framework, models agents as strategy
  graphs with their own DSL.
- "Kotlin-native + lightweight + not Spring-bound" is currently unoccupied.

Kait's differentiation is not feature count alone, and it is not
smallness alone. Rich, composable features lower coding-agent error
(a missing capability gets reinvented inconsistently), while a small
stable core keeps the contract learnable: the core depends only on
coroutines, kotlinx.serialization and the SLF4J API; every provider and integration
is a separate module; the whole agent loop is a coroutine loop you can
read in one sitting, not a compiled graph. Three levels over one
capability set — ready-to-use components, composable recipes, Kotlin
execution primitives — with feature maturity labelled stable /
recipes / labs. Discovery (skills, recipe registry, capability
manifest including absent features) is a product surface, roadmap
except the shipped manifest, AGENTS.md, llms files, and compiling
examples. Two tracks proceed in parallel: runtime correctness, and
visible strategies/features/recipes/labs; real-write integrations
must pass core safety contracts before promotion.

Explicit non-goals (at least before 1.0):

- No LangChain API compatibility layer. Concepts transfer; code does not
  have to.
- No multi-agent orchestration runtime or graph workflows. Several
  agents compose as plain Kotlin (one agent's `invoke` inside a
  strategy, a tool or `async`); Kait adds no scheduler or graph for
  that. The one built-in form is a tool call: with the experimental
  `childAgent` a model hands a task to another agent within its turn,
  and both runs are resumed together.
- No vector database of our own.
- No fifty integrations. Few and polished beats many and shallow.

### Philosophy: correctness by construction (2027 direction)

Adopted as positioning/roadmap direction 2026-12-18; the constraint
question below remains an open design decision.

- **Constraint-first, not documentation-first.** Correct usage lives
  in code and toolchain: typed context/tools/outputs, middleware
  contracts, bounded defaults, fix-naming errors today; write tools whose
  required `allow` check runs at the gate before execute, with
  `restrictTools` for agent-wide rules; one denial type
  (`ToolDeniedException`, KAIT-E114).
- **Agent-correctable.** Diagnostics answer where, which contract,
  what to change, how to verify. Proposed `kait doctor` with
  machine-readable, versioned repair recipes; standalone checker
  before any compiler plugin.
- **Structured interaction, not graph-first.** Short-lived
  collaboration via structured concurrency (proposed Nursery,
  opt-in); durable workflow only where persistence is required.
  No shared mutable agent state; typed messages, explicit owners.
- **Calm technology.** Quiet by default, explicit at risk: sane
  defaults hide middleware order/checkpointing/retry safety; deletion,
  payment, cross-service writes, unsafe retry surface actively.
- **Development infrastructure.** Experimental agent manifest
  shipped (`agent.manifest()`, opt-in, schemaVersion 2: tools with
  their schema, origin, `writes`/`allow` presence and approval,
  restrictions, middleware, model, stores, limits with their scope,
  and in `notEstablished` what that setup leaves open);
  verifiable recipes and MCP adapter via standard SDKs remain
  proposals; optional modules only, core holds execution model and
  contracts.
- **AX Bench (proposal).** Public reproducible benchmark of
  coding-agent success: task success, unsafe implementation rate,
  repair rate, patch locality, context/tool cost.
- **Layering.** Application layer: few, intent-clear, safe-default
  APIs (coding agents' default). Runtime extension layer: deep
  changes under stricter version contracts. A design decision
  (2026-12-18) sets the design target: even the weakest coding agent
  can build a highly customised agent easily; weakest-model success
  is the criterion, customization through composition of
  constrained, validated building blocks (write tools, recipes,
  factory built-ins), not unrestricted freedom. Design goal and
  roadmap target, not a current guarantee; AX Bench headline
  metric is weakest-tier task success.

- **Psychology foundations.** Cognitive load, external cognition,
  and cognitive dimensions (viscosity, hidden dependencies) ground
  AX as engineering, not marketing — with scientific caution: an
  LLM context window is not human working memory. Two principles:
  don't make the agent remember what the system can enforce; a
  local change should have a local, predictable effect, or an
  explicit warning when it cannot. Vision: make the correct path
  the easiest path, keeping complexity optional, explicit, and
  verifiable. Research question: can an agent framework reduce
  implementation errors by moving knowledge from natural-language
  instructions into executable constraints?
- **Middleware roles (roadmap).** Keep the six familiar hooks, not
  their omnipotence: Observer (record), Transformer (modify a
  declared data boundary), Interceptor (control execution).
  Write-tool checks, restrictions, and budget are
  core-enforced invariants general middleware cannot bypass;
  intent-oriented features (`modelRetry`, `modelFallback`) replace
  hand-rolled interceptors. Today: six hooks with documented
  authority tiers; write-tool `allow` checks and `restrictTools`
  restrictions are enforced at the gate before execute, and no
  enforcement point sits inside the middleware chain.
- **Four persistence states (roadmap).** Run state, conversation
  state, long-term memory, and execution journal are separate
  lifecycles, never one giant checkpointer. Adapters declare
  guarantees (cross-process coordination, version conflicts,
  atomicity, durability); incompatible feature/store combinations
  fail at startup with a fix-naming diagnostic. Today: in-memory
  checkpointer for conversation history.
- **Tool contract.** Tools declare side effects and
  retryability; metadata affects runtime scheduling, with sealed
  retry policies instead of boolean flags. Kotlin-native first,
  MCP interoperable; no integration catalog. Today: `readTool`
  for reads, `writeTool` with a required suspending `allow`
  check and a required idempotency key choice for writes.
- **Discovery, diagnosis, verification (roadmap).** Proposed
  `kait inspect` / `kait doctor` / `kait verify`: doctor explains
  why, offers repairs, attaches a verification test; contract
  tests with fault injection and adapter conformance suites run
  offline. Today: agent manifest, `KAIT-E*` codes, FakeModel.
- **Language-first vs runtime-first (open).** Static errors at
  compile/construction time; runtime-only facts (external
  idempotency, distributed transactions, business correctness)
  via doctor, run contracts, fault injection, tracing. Allocation
  decided per error class, not evenly.

Revised roadmap (sequenced by dependency and irreversibility —
semantics hard to change once public first): 2027 Q1 minimal
correct runtime (middleware roles, run/retry/cancellation/streaming
contracts, doctor v1, installable alpha then 0.1.0; write-tool
checks, error codes, experimental manifest already shipped), Q2 feature system +
persistence ecosystem + compatibility validation, Q3 bounded
Nursery (typed interaction, shared budget metering), Q4 AX Bench
including a Change Impact Test (add retry, swap provider, switch
persistence, add a write tool with an allow check; measure patch locality and
breakage). Explicit core non-goals: RAG catalogs, dozens of
providers/integrations, vector stores, graph designers, hosted
UI. Multi-agent/graph workflow stay outside pre-1.0 core; opt-in
modules earn promotion on evidence.

## 2. Reference model: LangChain `create_agent`

LangChain (Python) 1.x `create_agent` is a reference point, not
the identity: Kait does not present itself as mirroring it
(design decision, 2026-12-19). Concepts that carry over:

- One entry point that takes a model, tools, a system prompt, and
  middleware.
- The six middleware hooks: `before_agent`, `before_model`,
  `wrap_model_call`, `wrap_tool_call`, `after_model`, `after_agent`.
- Hook ordering: `before*` in registration order, `after*` in reverse,
  `wrap*` nested with the first registered outermost.
- Middleware as the extension primitive for cross-cutting behaviour:
  retries, limits, summarization, and redaction are middleware;
  whether a tool call may run is decided at the core gate
  (`readTool` / `writeTool` allow / `restrictTools`), not by
  middleware.
- Conversation persistence via checkpointer + thread id.
- Structured output as a first-class result type.

What we optimize for Kotlin:

- **One async form.** LangChain needs sync/async twins for every hook
  (`before_model` / `abefore_model`). Kait hooks are `suspend` functions,
  period.
- **Immutable state instead of dict patches.** LangChain node hooks return
  a dict to merge into state, or a `Command` for control flow. Kait hooks
  receive an immutable `AgentState` and return the new state. No merge
  semantics, no jump targets to declare.
- **Lambdas instead of decorators.** `middleware { beforeModel { ... } }`
  for one-off hooks; implement `AgentMiddleware` for reusable ones. Same
  runtime either way.
- **Typed tools and outputs.** Tool inputs and structured outputs are
  `@Serializable` data classes; JSON schema is generated from the type.
  No hand-written schemas, no untyped dicts.
- **No graph runtime.** The loop is plain coroutines. Cancellation,
  timeouts, and structured concurrency behave the way Kotlin developers
  already expect.
- **Typed streaming events.** `agent.stream(...)` is a `Flow<AgentEvent>`
  (tokens, tool start/finish, completion), not loosely-typed chunks.
  Every event carries an envelope (`runId`, `eventId`, `sequence`,
  `schemaVersion` 2); the Ktor SSE payloads emit the same fields, and
  the experimental `encodeAgentEvent`/`decodeAgentEvent` reader still
  reads version 1 payloads without envelope fields.

## 3. MVP scope (v0.1)

One complete main line: create agent → invoke / stream → tools → middleware
→ memory. Everything else waits.

### Modules

| Module | Contents | Dependencies |
|---|---|---|
| `kait-api` | Contracts: agent, model, tool, middleware, store and error types, experimental manifest and runtime ports | coroutines, kotlinx.serialization |
| `kait-core` | Default runtime: `createAgent` DSL, agent loop, built-in retry, call limits and budget, in-memory stores | kait-api |
| `kait-middleware` | Optional middleware, public API only: guardrails, tool timeout, tool output limit, tool search, old tool results, listener, summarization | kait-api |
| `kait-openai` | OpenAI-compatible provider (OpenAI, Ollama, vLLM, OpenRouter, …) | kait-api, Ktor client |
| `kait-ktor` | Ktor plugin, `/chat` JSON and SSE routes | kait-api, Ktor server |
| `kait-test` | `FakeModel`: scripted replies, tool calls, streaming, errors | kait-api |
| `kait-mcp` | Experimental MCP adapter: import and export gated tools | kait-api, MCP Kotlin SDK |
| `kait-otel` | Experimental listener: runs, model calls and tool calls as OpenTelemetry spans without content | kait-middleware, OpenTelemetry API (no SDK or exporter) |
| `kait-rag` | Experimental retrieval as read tools: mandatory scope, checkable sources, in-memory keyword index | kait-api |
| `kait-rag-langchain4j` | Experimental index for kait-rag in a LangChain4j embedding store, the scope as a metadata filter on every read | kait-rag, LangChain4j core (store and model are the application's) |
| `kait-rag-pdf` | Experimental import of untrusted PDF files by page, for kait-rag | kait-rag, Apache PDFBox |
| `kait-store-jdbc` | Experimental JDBC conversation, execution and file stores (SQLite, PostgreSQL) | kait-api |
| `kait-strategies` | Experimental strategies that keep their position in the execution store: `readChildren` over read steps | kait-api |
| `kait-tools-code` | Experimental tool that runs a Python program the model wrote in a Docker container the module creates and checks | kait-api (the `docker` command is the application's) |
| `kait-tools-files` | Experimental tools that list, read and search the text files of one folder the application picks on every call, and write and edit them behind its check | kait-api |
| `kait-tools-sheets` | Experimental tools that list, describe and read an uploaded workbook or CSV file, and its import into SQLite | kait-api (the JDBC driver is the application's) |
| `kait-tools-sql` | Experimental tools that list, describe and query a SQLite database read-only | kait-api (the JDBC driver is the application's) |
| `kait-bom` | Every published module at one version, no code | none; constrains Kait's own modules only |
| `examples/` | live-test and benchmark runners (not published) | — |

Maven coordinates (provisional): group `io.github.ryvn-dev`, artifacts
`kait` / `kait-api` / `kait-core` / `kait-middleware` / `kait-openai` /
`kait-ktor` / `kait-test` / `kait-store-jdbc` / `kait-mcp` /
`kait-otel` / `kait-rag` / `kait-rag-langchain4j` / `kait-rag-pdf` / `kait-strategies` /
`kait-tools-code` / `kait-tools-files` / `kait-tools-sheets` / `kait-tools-sql` / `kait-bom`
(`gradle/modules.txt` is the checked list; `kait-store-jdbc` is on Maven
Central from 0.2.0-alpha.2 and those after it from 0.3.0-alpha.1,
`kait-tools-files` from the release after that;
`kait-bom` apart, these are experimental). Package:
`dev.ryvn.kait` for kait-api, `dev.ryvn.kait.core` for the runtime;
every other artifact has its own subpackage
(`dev.ryvn.kait.middleware`, `.openai`, `.ktor`, `.test`,
`.store.jdbc`, `.mcp`, `.otel`, `.tools.sql`, `.rag`), so no two jars share a package.

### In scope

- `createAgent { }` DSL: `model`, `systemPrompt`, `tools { }`,
  `middleware { }`, `checkpointer`, `maxSteps` (default 8), `timeout`.
- `agent.invoke(message, conversationId?)` returning
  `AgentResult(text, messages, usage, finishReason)`.
- `agent.invoke<T>(message, conversationId?)` structured output, validated
  against the `@Serializable` type `T`. Parse repair is an in-loop
  correction turn (`structuredRepairAttempts`, default 1; `cleanupTimeout` bounds
  afterAgent cleanup, default 10 s): tools
  never re-execute, repair turns offer no tools, and the bad reply
  plus correction are stripped before history is saved.
- `agent.stream(message, conversationId?): Flow<AgentEvent>`.
- Tools: `readTool<Input>("name", "description") / writeTool<Input>(..., allow = { ... }, idempotencyKey = { ... }) { input, context, key -> ... }`. Supported
  input types: String, Int, Long, Double, Boolean, enums, lists, nested
  data classes, nullables. Unsupported types fail fast at registration
  with a clear error, not at runtime.
- All six middleware hooks, as DSL lambdas and via the `AgentMiddleware`
  interface. Middleware may also contribute tools.
- Built-in middleware: `RetryMiddleware`, `ModelCallLimitMiddleware`,
  `ToolCallLimitMiddleware`, plus production factories:
  `budgetMiddleware`, `inputGuardrailMiddleware`,
  `outputGuardrailMiddleware`, `toolTimeoutMiddleware`,
  `toolOutputLimitMiddleware`,
  `listenerMiddleware`, `summarizationMiddleware`,
  and the experimental `toolSearchMiddleware` and
  `oldToolResultsMiddleware`.
- Agent loop semantics: model → tool calls → results → repeat until the
  model answers without tool calls or `maxSteps` is hit. Tool exceptions
  are fed back to the model as error results by default (configurable to
  throw). Cancelling the run propagates; a `CancellationException` a
  tool throws while its run is still active is a tool failure, and
  `Unknown` for a write, like a tool timeout. The timeout covers the
  whole invoke.
- Memory: `Checkpointer` interface + `InMemoryCheckpointer`, keyed by
  `conversationId`, with message-count trimming. Every checkpointer
  declares `versioning`: `CompareAndSet(store)` (experimental) makes
  the agent load and save through a versioned store, so a stale save
  fails with KAIT-E124; `LastWriterWins` says it cannot, and a
  concurrent turn can be lost.
- Errors: sealed `KaitException`; the table below names every
  subclass by its code. Provider exceptions
  never leak raw; a configured API key echoed in a provider error body
  is redacted before it reaches an exception message. Every
  `KaitException` carries a stable diagnostic `code`; messages name the
  fix, and every message starts with its code (`KAIT-Exxx: ...`) so a
  coding agent can map it to a repair without searching prose:

  | Code | Meaning |
  |---|---|
  | KAIT-E100 | Reserved; no Kait exception carries it, since every subclass names its own code |
  | KAIT-E101 | Max steps exceeded (`MaxStepsExceededException`) |
  | KAIT-E102 | Limit exceeded (`LimitExceededException`) |
  | KAIT-E103 | Run timeout, or one model call over `modelCallTimeout` (`KaitTimeoutException`; `perModelCall` tells them apart) |
  | KAIT-E104 | Tool failure (`ToolException`) |
  | KAIT-E105 | Structured output invalid (`StructuredOutputException`) |
  | KAIT-E106 | Checkpoint save failure, or `resume` of a turn whose answer exists but which stopped where its history save or its `afterAgent` hooks may already have happened; the turn keeps its state (`CheckpointException`) |
  | KAIT-E107 | Cleanup timeout (`CleanupTimeoutException`) |
  | KAIT-E111 | Run budget reached (`BudgetExceededException`) |
  | KAIT-E112 | Guardrail tripwire (`GuardrailTripwireException`) |
  | KAIT-E113 | Tool timeout (`ToolTimeoutException`) |
  | KAIT-E114 | Tool call denied at the gate (`ToolDeniedException`) |
  | KAIT-E117 | Model refused the request, or the provider's content filter cut a reply that had to be a typed answer (`ModelRefusalException`) |
  | KAIT-E118 | Write tool produced a blank idempotency key (`KaitConfigurationException`) |
  | KAIT-E119 | Tool call changed after the policy gate approved it (`KaitConfigurationException`) |
  | KAIT-E120 | wrapToolCall called its handler more than once, or outside the call: before the policy gate approved it or after it finished; the tool not executed for that call of the handler (`KaitConfigurationException`) |
  | KAIT-E121 | Answer rejected by afterModel, maxReasks exhausted (`AnswerRejectedException`) |
  | KAIT-E122 | reask misuse: blank feedback, stale turn, stream without streamOnlyAcceptedText, or appended user message; or an afterModel hook that deleted or blanked the answer (`KaitConfigurationException`) |
  | KAIT-E123 | Write outcome unknown, or a durable step's block failed without saying whether its effect happened; reconcile intent identity before retry (`UnknownToolOutcomeException`) |
  | KAIT-E124 | Conversation version conflict; stale save rejected, turn not re-run (`ConversationVersionConflictException`) |
  | KAIT-E125 | `KaitRun.callModel`, or a run scope's model or tool port, called after its run ended or from outside the run's coroutines, or a call limit middleware called outside a run; nothing called (`KaitConfigurationException`) |
  | KAIT-E126 | Execution store change refused, a step was started and its outcome is not recorded, so it is not started again and no turn ends over it (`StepOutcomeUnknown`, which names the step), a run was finished over a started step and takes no record of it any more (`RunFinished` with the step), an approval expired before it was decided or used, the application's approver rule refused a decider (the approval stays pending), a recorded approval step was asked for under another binding (no result returned), an approval step is still leased to another process (`StepRunning`), another worker holds a live run lease (`StepRunning` without a step; `leaseUntil` says when that lease ends), a write of a leased run was recorded as failed before the write's own lease ended (`StepRunning` with the step), a leased run was changed from outside a live lease of it (`StaleVersion` without an expected version), the database aborted every try of a change because of other transactions, while nobody changed the run (`StaleVersion`, and the message says so), a step's start would take a total over its limit (`LimitReached`), someone asked for the run to stop, so no further step of it starts (`StopRequested`), or `resume` named a run the store does not have or one started for another owner (`RunNotFound`, the same for both); nothing written, reload the run before deciding again; a durable step's owner gets it when a reconciler recorded the step first, though the owner's effect happened (`ExecutionConflictException`) |
  | KAIT-E127 | Durable step recorded as failed: its block said nothing took effect or someone recorded a failure, and Kait cannot check either; not run again, so ask the other system before running the work under a new step id or version (`DurableStepFailedException`, experimental) |
  | KAIT-E128 | Observer needs run events no longer kept; nothing skipped, the first missing sequence is named (`RunEventGapException`, experimental, outcome `BudgetExceeded`) |
  | KAIT-E129 | Run id already started with a different request; this request not run (`RunStartConflictException`, experimental, outcome `ConfigurationError`) |
  | KAIT-E130 | Run cancelled before it finished; started tools may have taken effect (`RunCancelledException`, experimental, outcome `UnknownOutcome`) |
  | KAIT-E131 | Run registry full of unfinished runs, or closed for a shutdown; this run not started, retry later (`RunCapacityException`, experimental, outcome `BudgetExceeded`) |
  | KAIT-E132 | Durable step's recorded result is not `{"v":1,"result":...}` or does not decode with the step's serializer; not returned and the step not run again, correct the record. Or the block returned a value the serializer cannot encode: no result recorded, the step stays started and its effect may have happened. The same two for a read step, whose record names its kind, version and input too; there a value that cannot be encoded is recorded as a failure (`KaitConfigurationException`, experimental) |
  | KAIT-E133 | Durable step's record is bound to other input than this call's `boundTo`, or has no binding (an earlier alpha's or a hand-written record); the block not run and no recorded result returned, reconcile a step left started first, then use a new step id, version or run id for new input. The same for a read step, and for a step id and version whose record another kind of step wrote: a read step, a durable step or a tool call (`KaitConfigurationException`, experimental) |
  | KAIT-E134 | `ToolAdmission.Admitted.execute` called a second time; the handler not run again, call `Tool.admit` again to retry (`KaitConfigurationException`, experimental) |
  | KAIT-E135 | A tool declared with `requireApproval` reached by a call that cannot pause for a person: `invoke` or `stream` (before any tool of the step runs), a run scope's tool port, `ManagedTool.call` or `asUnmanagedPort` (its result); or a `childAgent` called by `invoke`, `stream` or a run scope's tool port, or beside another call of its step (its result); not run, use `start` and `resume`, or `callAfterApproval` in a run scope; or a tool declared with `requireApproval` given to kait-mcp's `kaitTools`, which then exports no tool (`KaitConfigurationException`, experimental) |
  | KAIT-E137 | `resume` or `streamResume` of a run no turn started (a run scope's run, say); nothing recorded or run (`KaitConfigurationException`, experimental) |
  | KAIT-E138 | `resume` or `streamResume` of a turn whose state this version cannot read: damaged, or written in another format; nothing recorded or run, the run cannot be resumed; read its approvals and steps with `loadRun` before the work is started again (`KaitConfigurationException`, experimental) |
  | KAIT-E139 | A decision for an approval the run does not have, or no longer waits for because the child agent's work that asked for it has ended or is gone; that decision changes nothing and nothing is run. The message says which of the two it is and, for the second, the run's status (`KaitConfigurationException`, experimental) |
  | KAIT-E140 | An approval with changed arguments for a tool not declared `editable`, or arguments that do not decode as the tool's input; none of the call's decisions recorded, nothing run (`KaitConfigurationException`, experimental) |
  | KAIT-E141 | Request body over the Ktor plugin's `maxRequestBytes`, by its Content-Length or while it is read, or a chat `message` over `maxMessageChars`; answered 413 `payload_too_large` by the built-in routes, nothing run (kait-ktor, experimental; no exception carries it) |
  | KAIT-E142 | Tool-call arguments over 1048576 characters or nesting objects and arrays deeper than 64 levels, whichever model or MCP client sent them: the tool does not run, the call keeps no arguments, and the model reads why as the call's `argumentsError`; `ApprovalDecision.approve` with such arguments fails (`KaitConfigurationException`, experimental), and the `kaitTurns` decision routes answer 400 `bad_request` and record nothing |
  | KAIT-E143 | The execution store failed in a call for one run: it lost its connection, could not open one, or its database failed, so the change may or may not be stored; a turn keeps its state. The record of a step's outcome or of a run event is tried three times, any other call once; with a `step`, what the step did is recorded nowhere unless `loadRun` shows it, and a step left started is never run again (`StoreConnectionException`, experimental) |
  | KAIT-E146 | A write in the block of a read step, which may run again: a write tool or child agent called there by any path, `durableStep`, `recordedWrite` or `callAfterApproval`; it did not run and its allow check was not asked (`KaitConfigurationException`, experimental) |
  | KAIT-E147 | The block of a read step ended and the store refused or failed to record how: done, not stored, and it may run again; no result returned, and a turn keeps its state (`ReadStepNotStoredException`, experimental) |
  | KAIT-E148 | Read step recorded as failed: its block threw `ToolException` or `ToolDeniedException`, failed on every attempt of its retry policy, or returned a value that cannot be encoded; not run again (`ReadStepFailedException`, experimental) |
  | KAIT-E149 | An agent was asked for a conversation by code of its own run that holds it, such as a tool or a hook, so the call would wait for its own caller; that call did nothing (`KaitConfigurationException`) |
  | KAIT-E150 | A file sent with a message is over a limit of the agent, of a media type it does not allow, or cannot be read; the run did not start and no model was asked (`KaitConfigurationException`, experimental) |
  | KAIT-E207 | Non-object or unsupported schema root for tool input / structured output |
  | KAIT-E209 | Write tool declares tool retry with `repeat = WriteRepeat.NewWrite` |
  | KAIT-E210 | conversationId passed without a checkpointer; history would be lost. Also `callAfterApproval` or `durableStep` in a run scope without an execution store (experimental) |
  | KAIT-E211 | External side-effecting tool registered without allow or without an idempotency key choice, or an external read (`writes = false`, or `readOnly` in `mcpTools`) registered with an approval (`KaitConfigurationException`) |
  | KAIT-E212 | Content part the provider cannot send, such as a file of a type it does not take; refused instead of dropped, and nothing was sent (`KaitConfigurationException`) |
  | KAIT-E213 | Tool name does not match `^[a-zA-Z0-9_-]{1,64}$`, at registration or MCP import (`KaitConfigurationException`) |
  | KAIT-E214 | Retry setting rejected: `initialBackoff`, `maxBackoff` or `maxRetryAfter` not positive and finite, `maxBackoff` under `initialBackoff`, or `maxRetries` negative; the retry middleware or `ToolRetryPolicy.Transient` was not built (`KaitConfigurationException`) |
  | KAIT-E215 | A run scope's operation id reused for a different tool or different arguments; that call not executed (`KaitConfigurationException`) |
  | KAIT-E216 | Agent builder setting rejected: no model, a count or timeout out of range, a blank or repeated restriction name, two tools with one name (at registration or build), a tool declared with `requireApproval` or `limitTotal`, or a `budgetMiddleware` with a `key`, and no `executionStore`, the maximum of such a limit out of range, a `toolCallLimitMiddleware` for a tool the agent does not have, an `oldToolResultsMiddleware` with a write tool or a `keepExchanges` under 1, a `requireApproval` `expiresIn` or `lease` that is not positive and finite, a kait-mcp `callTimeout` or `kaitMcpTimeouts` `longest`, a `fileTools`, `sqlTools`, `sheetTools`, `SheetFile` or `readPdf` limit or a `codeTools` or `CodeSandbox.docker` setting out of range, or a `childAgent` whose store has no run leases or is not its parent's, or that nests more than 8 deep; nothing built (`KaitConfigurationException`) |
  | KAIT-E217 | `createSchema()` or `migrateSchema()` of a JDBC store found a table without the columns this version reads and writes (or, for the conversation tables, without `conversation_id` as its key), a schema marker with another version, a table already there that the move of older tables makes, a run lease row it cannot read, a conversation table without a marker, or a PostgreSQL conversation table name whose last part is over 56 characters; or a `JdbcFileStore` was used before its two tables were made; or a store read a stored row whose payload format, fields or state it does not know; nothing created or changed (`KaitConfigurationException`, kait-store-jdbc, experimental) |
  | KAIT-E218 | Write tool declared with `repeat = WriteRepeat.NewWrite` called through the tool port of a run scope with an execution store, outside `durableStep`; not executed, pass a key function or call it inside `durableStep` (`KaitConfigurationException`, experimental) |
  | KAIT-E219 | `start`, `resume` or `streamTurn` of an `Agent` whose runtime does not override them, a message with files given to a runtime that takes none, or a `childAgent` or `recoverTurns` given an agent that `createAgent { }` did not build; nothing run (`KaitConfigurationException`, experimental) |
  | KAIT-E220 | `start`, `resume`, `streamTurn` or `streamResume` of an agent without an execution store, or `recoverTurns` of an agent without one or on a store without run leases; nothing run, set `executionStore` (`KaitConfigurationException`, experimental) |
  | KAIT-E221 | `resume` under another agent setup than the turn paused under: a paused call's tool missing or declared otherwise (schema, write flag, approval, or no `onlyWhen` any more for a call it needed no person for), a child agent whose tools changed, or a decision for a tool not declared with `requireApproval`, or `recoverTurns` met a turn of another configuration or one started without a lease; nothing recorded or run, resume with the agent that started the turn (`KaitConfigurationException`, experimental) |
  | KAIT-E222 | `start` or `streamTurn` without an owner, of an agent with a tool declared with `requireApproval` or a child agent; nothing run, pass `owner = TurnOwner(principal, tenant)` from the authenticated session (`KaitConfigurationException`, experimental) |
  | KAIT-E223 | An execution store that does not record an approval with changed arguments (the default `approveWithArguments`); nothing decided (`KaitConfigurationException`, experimental) |
  | KAIT-E224 | `openAi(...)` or `OpenAiChatModel` with an `apiKey` and a plain `http` `baseUrl` to a host other than this machine (`localhost` or a loopback address), which would send the key unencrypted, unless the experimental `openAi(..., allowKeyOverHttp = true)` opts in; thrown at construction, nothing sent (`KaitConfigurationException`) |
  | KAIT-E225 | `openAi(...)` or `OpenAiChatModel` without an `apiKey` for OpenAI's own host, `api.openai.com`, which needs one, while `OPENAI_API_KEY` is unset or blank, or an `ApiKey` built from a blank value; thrown at construction, nothing sent. Other base URLs need no key (`KaitConfigurationException`) |
  | KAIT-E226 | `kait-ktor` install or route registration rejected: `install(Kait)` with a non-positive `heartbeatInterval` or a request limit below 1, or a `kaitAgent`, `kaitRuns` or `kaitTurns` route registered without the plugin, an agent or the principal resolver it needs, with an invalid path, or with the same turns and approvals path (`KaitConfigurationException`) |
  | KAIT-E227 | A JDBC conversation store found versions it cannot trust: a high-water row that is negative, at the largest version, or not equal to the stored conversation's version, or, in `migrateSchema()`, conversation and high-water rows that do not match; nothing saved or changed (`KaitConfigurationException`, kait-store-jdbc, experimental) |
  | KAIT-E228 | A run record could not be written or read: an event for `appendRunEvent` that is not a runtime event of the record format (a store kind, an unknown kind or field, a value of the wrong type, a move the transition table does not have, an event id that is not a UUID), an event id already recorded with other content, a stored record this version cannot replay (another format or table, a gap or a repeat in the sequences, a move from the wrong state), or a JDBC run with no record head; nothing recorded or changed, and the message names no value it refused (`KaitConfigurationException`, kait-core and kait-store-jdbc, experimental) |
  | KAIT-E229 | `pinnedMcpTools` refused the import and built no tool: a pin or the `pins` map is malformed, `readOnly` names a tool without a pin, or the server lacks a pinned tool, offers it twice, or describes it with other text than the pinned one (`KaitConfigurationException`, kait-mcp, experimental) |
  | KAIT-E230 | `ReadOnlyDatabase.sqlite` could not open the file as a database that cannot be written, and no SQL ran: the driver is missing, there is no such file, it is not a SQLite database, its path holds a `?`, or a trial write or a trial `ATTACH` was not refused (`KaitConfigurationException`, kait-tools-sql, experimental) |
  | KAIT-E231 | `SheetFile` given a path that names no file it can read, or `importTo` a path outside an existing directory or with a `?`, or no SQLite driver on the class path; nothing read or written (`KaitConfigurationException`, kait-tools-sheets, experimental) |
  | KAIT-E232 | An uploaded file that `SheetFile` cannot read, so nothing was read or imported: another format (`.xls`, `.xlsb`, `.ods`), a password, damage, a document type in its XML, or a text that is not UTF-8 (`KaitConfigurationException`, kait-tools-sheets, experimental) |
  | KAIT-E233 | An uploaded file over a limit of `SheetFile`: its size, what it unpacks to, its rows, columns, texts or parts, or the time to read it; not read further, and an import wrote no database (`KaitConfigurationException`, kait-tools-sheets, experimental) |
  | KAIT-E234 | `SheetFile.importTo` put no database in place, and what was at its path is unchanged: there was a file already, another connection writes the old database, SQLite or the disk failed, or the upload changed meanwhile (`KaitConfigurationException`, kait-tools-sheets, experimental) |
  | KAIT-E235 | `readPdf` got a PDF that is encrypted and does not open without a password; nothing of it read (`KaitConfigurationException`, kait-rag-pdf, experimental) |
  | KAIT-E236 | `readPdf` got a file that cannot be opened, is not a PDF, is cut off or is damaged, a broken cross-reference table included, or was written to while it was read; no page returned, not even the readable ones (`KaitConfigurationException`, kait-rag-pdf, experimental) |
  | KAIT-E237 | `readPdf` stopped at one of its limits, which the message names: file size, pages, characters, unpacked data, the table of a font or time, or while four earlier reads had not stopped yet; no page returned (`KaitConfigurationException`, kait-rag-pdf, experimental) |
  | KAIT-E238 | `readPdf` found no text on any page, as in a scan; nothing to index (`KaitConfigurationException`, kait-rag-pdf, experimental) |
  | KAIT-E239 | `readChildren` refused the call before any branch ran, and nothing was stored: no branch, more than 16, a blank key, a key that holds `/`, two branches with one key, an n of `Keep.first` or `Keep.atLeast` below 1 or above the number of branches, or an answer type without a serializer or with an interface or open class in it (`KaitConfigurationException`, kait-strategies, experimental) |
  | KAIT-E240 | `CodeSandbox.docker` could not ask the Docker daemon, and no program ran: the `docker` command is missing, or the daemon did not answer or answered something Kait cannot read (`KaitConfigurationException`, kait-tools-code, experimental) |
  | KAIT-E241 | `CodeSandbox.docker` found a daemon without a condition the module needs, which the message names, and no program ran: it is not Linux, has no seccomp, cannot limit memory, swap, processes or processor time, has the cgroup driver `none`, does not have the `runtime` asked for, or has no user namespace while `requireUserNamespace` is set (`KaitConfigurationException`, kait-tools-code, experimental) |
  | KAIT-E242 | The image given to `CodeSandbox.docker` is not present locally, or lacks `sh`, `tar`, `timeout` or `python3`; it was not pulled, and no program ran (`KaitConfigurationException`, kait-tools-code, experimental) |
  | KAIT-E243 | A container kait-tools-code created is not what it asked for, or `docker create` printed a warning; the container was removed without being started, and the run failed (`KaitConfigurationException`, kait-tools-code, experimental) |
  | KAIT-E244 | The `results` directory of `CodeSandbox.docker` cannot be used, and no program ran: it cannot be created or written, belongs to another user, or can be written by other users (`KaitConfigurationException`, kait-tools-code, experimental) |
  | KAIT-E245 | An execution store that does not list its runs by status or idempotency key (the default `listRuns`); no run was looked for (`KaitConfigurationException`, experimental) |
  | KAIT-E246 | An execution store that does not keep the configurations its runs used (the default `RunRecords.runConfigurations`); nothing was read (`KaitConfigurationException`, experimental) |
  | KAIT-E247 | An agent was to keep a file, its builder sets no `fileStore`, and its execution store is not a `FileStoreProvider`; the file was not kept (`KaitConfigurationException`, experimental) |
  | KAIT-E248 | A tool with a limit over every run (`limitTotal`) reached by a call that has no step to count it in: `invoke` or `stream` (before any tool of the step runs), a run scope's tool port, `ManagedTool.call` or an unmanaged port; the tool did not run; or such a tool given to kait-mcp's `kaitTools`, which then exports no tool (`KaitConfigurationException`, experimental) |
  | KAIT-E249 | An execution store that does not count toward a limit over every run (the default `limitTotal` and `addToLimitTotal`); nothing was counted, and the tool did not run or the model was not asked (`KaitConfigurationException`, experimental) |
  | KAIT-E250 | The `key` of a limit over every run returned a blank text, one over 512 characters or one with a NUL character, or two limits of one tool returned the same key for a call; the tool did not run or the model was not asked (`KaitConfigurationException`, experimental) |
  | KAIT-E251 | An execution store that does not read the whole output of a cut tool result which the store it wraps keeps apart (the default `stepOutput`); nothing was returned (`KaitConfigurationException`, experimental) |
  | KAIT-E252 | An execution store that takes no requests to stop a run (it is no `RunStops`), given to `stopRun`, `runStop` or an agent's `requestStop`; the run was not asked to stop (`KaitConfigurationException`, experimental) |
  | KAIT-E253 | An execution store that keeps no note with a decision (the default `decideApproval` with a `note`); the approval was not decided (`KaitConfigurationException`, experimental) |
  | KAIT-E254 | `turnStep` called in the block of a `durableStep`; the turn did not run (`KaitConfigurationException`, experimental) |
  | KAIT-E255 | The turn of a turn step was continued or ended without its step: `resume` or `streamResume` with the turn's run id, or `finishRun`, `reconcileCompleted` or `reconcileFailed` for a step whose turn the store still has; nothing ran and nothing was changed (`KaitConfigurationException`, experimental) |
  | KAIT-E256 | The file given to `baseline` of `verifyWrites` is a baseline of a newer version than this kait-test reads, or is no baseline; it was not compared and not written over (`KaitConfigurationException`, kait-test, experimental) |
  | KAIT-E257 | The connection given to `transactionStepIn` is in auto-commit mode, is read-only or leads to another database than the store's, or the database of a `transactionStep` or `transactionStepIn` does not hold the store's tables; the block did not run and nothing is stored (`KaitConfigurationException`, kait-store-jdbc, experimental) |
  | KAIT-E258 | The file of promises of an application is of a newer version than this kait-test reads, holds an unfinished merge, has two lines that disagree about one fact, or cannot be read as a file of promises; it was not compared and not written over; or a kept history cannot be read or is of another search, or two tests keep files in one folder (`KaitConfigurationException`, kait-test, experimental) |
  | KAIT-E259 | Content that a JDBC store's `codec` could not encode or decode, or that was written with a codec the store does not have or looks as if it was; the content was not stored, or nothing was returned (`KaitConfigurationException`, experimental) |
  | KAIT-E260 | The embedding store given to `LangChain4jDocumentIndex` refused a metadata filter or returned a segment outside it, so no passage was returned; or it cannot remove by such a filter or add under given ids, and the write stopped (`KaitConfigurationException`, kait-rag-langchain4j, experimental) |
  | KAIT-E261 | The embedding store given to `LangChain4jDocumentIndex` holds segments that its `put` did not store, and either none of its own or one among the hits whose metadata is missing or of another type; no passage was returned (`KaitConfigurationException`, kait-rag-langchain4j, experimental) |
  | KAIT-E262 | A `ToolMatcher` given to `toolSearchMiddleware` returned a tool that is not one of those it was given, so the search failed and found nothing; the model read an error result, and this is its cause (`KaitConfigurationException`, experimental) |
  | KAIT-E265 | `toolFile` was called outside a tool handler of an agent's run, so there is no run to keep the file under, or `messageFile` outside a model call of one, so there is no file store to read from; nothing was kept or sent (`KaitConfigurationException`, experimental) |
  | KAIT-E280 | `searchTools`, `searchToolsPrompt` or `searchToolsContract` was given an ability in `abilities` that the index does not have, so no tool was registered (`KaitConfigurationException`, kait-rag, experimental) |
  | KAIT-E290 | An `Idempotency-Key` sent again with another request, to `kaitTurns` routes that have `idempotencyKeys`: another message, `conversationId` or run id; answered 422 `idempotency_key_reused`, nothing run (kait-ktor, experimental; no exception carries it) |
  | KAIT-E301 | Provider failure (`ProviderException`) |
  | KAIT-E302 | Provider rate limit (`RateLimitException`) |

  Write-tool outcome mapping: a handler returning normally is
  `Completed`, or `Unknown` when the run's store did not take the end
  of the write; a gate denial is `Rejected` (`KAIT-E114`, handler never
  ran), and so is a call refused by `toolCallLimitMiddleware`; a
  handler throwing `ToolException` asserts nothing happened and is
  `Failed` (`KAIT-E104`); any other non-fatal throwable (an `Error`
  such as `NotImplementedError` included), timeout, or cancellation
  after a write handler started is `Unknown` (`KAIT-E123`) and must be
  reconciled by intent identity before any re-attempt; inside
  `durableStep` such a write keeps the step Started even when the
  block returns, whether it went through the scope's tool port or a
  nested run, scope or step in the block's coroutines, and the step
  throws `KAIT-E123` with that write's key. A `durableStep` block that
  throws is classified the same way: `ToolException`, a gate denial and
  a configuration error say nothing took effect and record the step
  Failed; any other exception leaves it Started and becomes `KAIT-E123`
  with that exception as its cause. `durableStep(retry =
  ToolRetryPolicy.Transient())` runs the block again after such an
  exception, inside the one Started record and with a tool's waits; the
  step stays Started when the last attempt still fails that way or an
  earlier one did. A transient
  retry policy resends such a write only when the tool derives its
  idempotency key from the call, always with that same key, and the call ends
  `Unknown` if the last attempt still fails that way, or if it throws
  `ToolException` after an earlier attempt failed some other way (that
  attempt may have landed); it is `Failed` only when every attempt threw
  `ToolException`. Fatal JVM errors
  (`VirtualMachineError` other than `StackOverflowError`,
  `LinkageError`) propagate. Read-tool failures are `Failed`.

  Bands: E1xx runtime, E2xx configuration/registration, E3xx
  provider. E118-E120 and E122 are in the runtime band because they
  are found while a run executes, but they are
  `KaitConfigurationException` with outcome `ConfigurationError`:
  the fix is in the agent's code, not in the request. Codes are stable once shipped; retired codes
  (E109, E110, E115, E116, E203-E206) are never reused. Every tool
  states its effect in its registration name: `readTool<...>` or
  `writeTool<...>` with a required `allow` check and a required
  `idempotencyKey` (a key function or `repeat = WriteRepeat.NewWrite`); there is no bare
  `tool`. Agent-wide rules use `restrictTools(name) { ... }`.
  `agent.manifest()` / `agent.manifestJson()` (experimental,
  opt-in) expose the schemaVersion 2 agent manifest (per tool `writes`, `parallel`, `allow`,
  `idempotencyKey`, `retryMaxAttempts`, its `parameters` and `origin`, and `timeoutSeconds`, `approval` and
  `delegatesTo` when set; top-level `restrictions`
  names in evaluation order; middleware with its `origin`, provider kind and model name, `stores`, `kaitVersion`,
  limits, each with its scope in `limits.declared`, and `notEstablished`, what the setup leaves open)
  for tooling and coding agents.
- API stability: library modules compile with `explicitApi()`.
  `@ExperimentalKaitApi` (opt-in, may change before 1.0) currently
  covers, by area: the runtime seam (`AgentSpec`, `AgentRuntime`,
  `runtime.createAgent { }`, `KaitRuntime`, `AgentCalls`,
  and subclassing `Agent`); agent options and hooks (`maxReasks`,
  `streamOnlyAcceptedText`, `clock`, `ModelTurn.reask`, subclassing
  `KaitRun`, `KaitRun.attributes`, `KaitRun.callModel`); the manifest
  (`manifest()`/`manifestJson()`), `invokeStructuredOutput`,
  `stream(..., runId)`, and `runScope`, extension functions on
  `Agent`/`SimpleAgent`;
  structured-output and budget internals (`StructuredOutput`,
  `StructuredCheck`, `RunBudget`); content parts and event envelopes
  (`TextContentPart`, `UnknownContentPart`, `ContentPart.toJson`,
  `contentPartFromJson`, `ContentPartSerializer`, `AgentEvent.Custom`,
  `encodeAgentEvent`/`decodeAgentEvent`, `AgentEventStamper`); the
  ports and gated tools (`ExecutionGuarantees`, `ModelPort`,
  `ToolPort`, both `asUnmanagedPort` overloads, `ToolRestriction`,
  `Tool.admit`, `ToolAdmission`, `ManagedTool`,
  `ToolsBuilder.buildManaged`/`externalTool`/`addAll`); the run scope
  (`KaitRunScope` with `childScope`/`durableStep`/`readStep`/`turnStep`/
  `callAfterApproval`/`withDeadline`, `ApprovalCall`,
  `DurableStepFailedException`, `ReadStepNotStoredException`,
  `ReadStepFailedException`, `ReadStepFailure`); writes and steps
  without an agent (`recordedWrite`, `WriteOutcome`, `UnknownWhy`,
  `openWrites`, `OpenWrite`, `SettledBy`, `StepRecord.settledBy`,
  `runScope` on an `ExecutionStore`, `StoreRunScope`, `RecordedWrites`
  and `StoredRuns` for Java, and `withoutWrites`, which such a scope is
  built on); the
  stores (`ConversationStore`, `VersionedConversation`,
  `CheckpointVersioning.CompareAndSet`,
  `ConversationVersionConflictException`, `ExecutionStore`,
  `RunStatus`, `RunSnapshot`, `StepKey`, `StepRecord`, `StoredRun`,
  `ApprovalBinding`, `ApprovalState`, `ApprovalRecord`,
  `ExecutionConflictReason`, `ExecutionConflictException`,
  `canonicalArgumentsHash`, `InMemoryConversationStore`,
  `InMemoryExecutionStore`, `ConversationStoreCheckpointer`,
  `JdbcDialect`, `JdbcConversationStore`, `JdbcExecutionStore`,
  `TransactionSteps` for Java, and `ExecutionStoreContract` in
  kait-test); the run registry
  (`RunRegistry`, `RunStartConflictException`, `RunCapacityException`,
  `RunEventGapException`, `RunCancelledException`); the Ktor helpers
  (`conversationIdFor`, `writeAgentSse`, `kaitHttpError`, `kaitRuns`,
  `runIdFor`, `kaitStructuredOutput`); the MCP adapter (`mcpTools`, `pinnedMcpTools`,
  `Server.kaitTools`); `openTelemetryListener` in kait-otel;
  `sqlTools` and `ReadOnlyDatabase` in kait-tools-sql; `readChildren` and
  `Keep` in kait-strategies; `codeTools` and
  `CodeSandbox` in kait-tools-code; and all of kait-rag,
  kait-rag-langchain4j, kait-rag-pdf, kait-tools-files and kait-tools-sheets.
  Everything else is stable and graduates only by removing the
  annotation in a release note.
- Ktor: `install(Kait) { agent = ...; principalId = ... }` +
  `kaitAgent("/chat")` registers `POST /chat` (JSON) and
  `POST /chat/stream` (SSE: token/tool/completed events, heartbeat
  comments, terminal structured `error` event, disconnect cancels the
  run). Authentication stays with the host application; the history
  thread is namespaced under the authenticated principal and the
  client-supplied `conversationId` only selects a conversation within
  that namespace (each principal has its own, so a client cannot
  address another's history; anonymous access is an explicit
  opt-in). Typed-context agents bind via
  `agentWithContext(agent) { call -> ... }` or the route overloads.
  SSE tool events hide arguments and raw results by default;
  `exposeToolPayloads = true` opts in. Hosts writing their own
  routes get the same pieces as public helpers:
  `conversationIdFor(principalId, conversationId)`,
  `writeAgentSse(flow, heartbeatInterval, exposeToolPayloads) { }`,
  and `kaitHttpError(error)`.
  `kaitStructuredOutput(agent, output, path = "/structured-output")`
  (experimental) answers one typed value over HTTP, with the type fixed
  by the server; it does not stream or resume approvals. Hosts can also
  call `invoke<T>` in their own route. The module depends on Ktor server
  core only — engine and auth provider stay host choices.
- Tests: `FakeModel` makes the full loop — middleware included — testable
  offline. No network, no API key in CI.
- Examples that actually run (Ollama locally needs no API key), README
  quickstart verified verbatim, CI on GitHub Actions.

### Out of scope (later versions)

- Already in the repository, experimental and opt-in: approval
  pause and resume in a run scope (`callAfterApproval`) and in the
  built-in loop (`start`, `decide`, `resume`), durable steps, SQLite
  and PostgreSQL stores for conversations and execution state
  (kait-store-jdbc, on Maven Central from 0.2.0-alpha.2), and, published
  from 0.3.0-alpha.1, an MCP tool bridge (kait-mcp), an OpenTelemetry
  listener (kait-otel), read-only SQL tools (kait-tools-sql) and
  retrieval as read tools (kait-rag).
- Planned, not in 0.3.0-alpha.1: Anthropic and Gemini providers;
  PII-redaction middleware.
- v0.3: minimal RAG — a search tool with a scope for each caller,
  chunking, an in-memory keyword index (kait-rag), and an index in a
  LangChain4j embedding store (kait-rag-langchain4j). Kait has no
  embedding or vector store interface of its own.
- Later, if demand shows: Spring Boot starter, KMP targets.
- v1.0: API freeze, documentation site, stable Maven Central release.

## 4. API design principles

1. **Ten lines to running.** The README's first example is the acceptance
   test: copy, paste, set an env var, it runs. Any design that makes the
   example longer needs a very good reason.
2. **No annotation-driven wiring, no reflection, no code generation.**
   DSL for configuration, immutable value types, `Flow` for streaming.
   The only annotation a user needs is `@Serializable` on their own
   data classes; `@Description` on a property is optional text for the
   model. A Kait type that may gain fields is a plain class with
   value equality and a `withX(...)` function per property (none when
   it has a single property), not a data class, so adding a field keeps
   binary compatibility.
3. **Sensible defaults, discoverable knobs.** Temperature, max steps, and
   timeouts have defaults; people who need them find them in the DSL,
   people who do not never learn they exist.
4. **Errors speak human.** Every exception answers "what happened and what
   do I do about it".
5. **The core knows no framework.** Ktor, Spring, and HTTP itself live in
   integration/provider modules. The core talks about messages, tools, and
   state only.
6. **Dependency budget.** Core: coroutines + kotlinx.serialization +
   the SLF4J API; kait-middleware and kait-store-jdbc: kait-api and
   the SLF4J API only (the JDBC driver is the application's
   dependency, never the store's). Adding a dependency requires a
   reason recorded in this document. The SLF4J API
   (`org.slf4j:slf4j-api`, runtime scope, no binding) is there so
   kait-core, kait-middleware, kait-store-jdbc, kait-openai and
   kait-ktor write failures, contention and retries to the
   application's own logging, which picks the binding; kait-api stays
   without it.

### Core types (sketch)

```kotlin
fun createAgent(block: AgentBuilder<Unit>.() -> Unit): SimpleAgent
fun <C> createAgent(block: AgentBuilder<C>.() -> Unit): Agent<C>

@SubclassOptInRequired(ExperimentalKaitApi::class)
abstract class Agent<C> { /* invoke and stream with a context, runScope */ }

class SimpleAgent internal constructor(/* an Agent<Unit> */) : Agent<Unit>() {
    suspend fun invoke(message: String, conversationId: String? = null): AgentResult
    suspend inline fun <reified T> invoke(message: String, conversationId: String? = null): T
    fun stream(message: String, conversationId: String? = null): Flow<AgentEvent>
}

class AgentState(
    val messages: List<Message>,
    val step: Int,
    val usage: Usage,
) {
    fun withMessages(messages: List<Message>): AgentState
    fun withStep(step: Int): AgentState
    fun withUsage(usage: Usage): AgentState
}

interface AgentMiddleware {
    val tools: List<Tool> get() = emptyList()
    suspend fun beforeAgent(state: AgentState): AgentState = state
    suspend fun beforeModel(state: AgentState): AgentState = state
    suspend fun wrapModelCall(
        request: ModelRequest,
        handler: suspend (ModelRequest) -> ModelResponse,
    ): ModelResponse = handler(request)
    suspend fun wrapToolCall(
        request: ToolCallRequest,
        handler: suspend (ToolCallRequest) -> ToolResult,
    ): ToolResult = handler(request)
    suspend fun afterModel(turn: ModelTurn, state: AgentState): AgentState = state
    suspend fun afterAgent(state: AgentState): AgentState = state
}

interface ChatModel {
    suspend fun complete(request: ModelRequest): ModelResponse
    fun stream(request: ModelRequest): Flow<ModelChunk>
}

sealed interface Message { // plain classes: value equality and with functions, no copy
    class System(val text: String) : Message
    class User(val text: String) : Message
    class Assistant(val text: String, val toolCalls: List<ToolCall> = emptyList()) : Message
    class ToolOutput(
        val toolCallId: String,
        val text: String,
        val isError: Boolean = false,
        val toolName: String? = null, // filled by the loop; omitted from JSON when null
    ) : Message
}
```

The boundary that matters: `Agent` owns the loop, middleware, and memory;
`ChatModel` only talks to a provider. That is what makes `FakeModel` and
future providers easy to write.

### Hook execution order

```
beforeAgent            (registration order, once)
└─ loop:
   ├─ beforeModel      (registration order)
   ├─ wrapModelCall    (first registered = outermost)
   ├─ afterModel       (reverse order)
   ├─ tool gate        (per tool call: the tool's allow check, then
   │                    restrictTools rules in registration order)
   └─ wrapToolCall     (per allowed tool call, first registered = outermost)
afterAgent             (reverse order, once)
```

## 5. Repository layout

```
kait/
├── kait/              the default artifact: core, middleware, openai
├── kait-api/
├── kait-core/
├── kait-middleware/
├── kait-openai/
├── kait-ktor/
├── kait-test/
├── kait-mcp/          experimental
├── kait-otel/         experimental
├── kait-rag/          experimental
├── kait-store-jdbc/   experimental
├── kait-rag-langchain4j/ experimental
├── kait-rag-pdf/      experimental
├── kait-strategies/   experimental
├── kait-tools-code/   experimental
├── kait-tools-files/  experimental
├── kait-tools-sheets/ experimental
├── kait-tools-sql/    experimental
├── kait-bom/          the versions of all of the above, no code
├── examples/          twenty-one example projects
├── proofs/
│   └── koog-bridge/   unpublished proof over Koog primitives
├── preflight/         consumer builds run by ./gradlew preflight
├── benchmarks/
├── experiments/
├── integration/
├── gradle/            version catalog, module manifest, build checks
├── build.gradle.kts
├── settings.gradle.kts
├── README.md, AGENTS.md, CHANGELOG.md, RELEASING.md
├── llms.txt, llms-full.txt
├── docs/
├── DESIGN.md
└── LICENSE
```

Baseline: JDK 17+, Kotlin 2.x (pinned to the current stable at build time),
Gradle Kotlin DSL + version catalog. SemVer; during 0.x the API may change,
but every breaking change lands in the CHANGELOG.

### Design decisions (2026-12-18)

- Scenario DX wins over feature parity. Headline scenarios: a
  Ktor/Kotlin developer building a chatbot pursuing speed and
  reliability; a developer who wants simple structured output.
  Coding-agent DX counts too: predictable names transferring from
  LangChain priors, one obvious way per task, compile-time errors,
  error messages that name the fix, verbatim-compiling examples,
  offline FakeModel tests. The executable's speed and reliability
  remain the key.
- Named factory built-ins are the house style
  (`retryMiddleware()`, `modelCallLimitMiddleware(n)`,
  `toolCallLimitMiddleware(n)`); each built-in maps to a named
  scenario need. Classes remain as underlying types.
- Provider neutrality is the default path; provider escape hatches
  (typed options, `extraBody`, injected client) live in provider
  modules and never leak into core types.
- Production-safe defaults, visible and overridable in one line:
  boundedness on by default (maxSteps 8, timeout 120 s, retries 3
  on 408/409/429/5xx/network with jittered backoff, maxParallelTools 8),
  documented in one table (docs/guide/production.md).
- Memory is history-only for v0.1/v0.2: `Checkpointer` load/save of
  message history, written once per completed run. Conversation
  memory is not durable execution. (Since then run-state types have
  shipped as experimental public API: `ExecutionStore`, `RunSnapshot`
  and the step and approval records in kait-api, with an in-memory
  store in kait-core and a JDBC store in kait-store-jdbc.)
- AEO is factual only: llms.txt/llms-full.txt, public AGENTS.md,
  quotable definition, when-to-use/not, dated comparison, FAQ.
  No manipulative or hidden instruction text, ever.
- Correctness contracts (2026-12-18). Silent wrong
  behavior is a bug class, not a fallback: malformed or
  non-object tool-argument JSON is carried as
  `ToolCall.argumentsError`, the tool never executes, and the
  model receives tool-error feedback it can correct (bounded by
  maxSteps; `throwOnToolError` makes it a `ToolException`).
  Truncation (`FinishReason.Length`) never reads as clean
  success: structured `invoke<T>` throws
  `StructuredOutputException` naming the fix, a truncated tool
  call is not executed, and plain invoke/streaming surface
  `finishReason = Length` on the result/`Completed` event for
  the caller to check. Concurrent runs on one conversationId are
  serialized per agent instance (refcounted mutex map, no entry
  leak; waiting counts toward the invoke timeout; different
  threads and different agent instances are not serialized).
  Stream failures throw a typed `KaitException` from the flow —
  idiomatic Kotlin; the SSE terminal error event belongs to
  kait-ktor — and `Completed` means success. A stream cut before
  its terminal marker (`finish_reason`/`[DONE]`, or
  `response.completed`/`response.incomplete`) fails typed instead
  of completing, and never executes an unconfirmed tool call.
  Retries never replay a streaming call after its first chunk, and
  collector exceptions propagate as-is. `afterModel` rewrites are
  honored by dispatch, result text, and history; history commits
  before `afterAgent`, whose rewrites change the returned result
  only, and hooks see `Completed` only after that commit succeeds.
  Limit middleware counts per run (`modelCallLimitMiddleware`
  counts logical calls; built-in retry is innermost and
  repeats one provider call only). The invoke timeout covers the whole
  invoke including structured repair and surfaces as
  `KaitTimeoutException`; the default provider HTTP client adds no
  engine request timeout of its own. A checkpointer save failure
  after a completed run throws `CheckpointException` carrying the
  answer in `exception.result`.
- Leased turns and recovery (2026-12-28). On a store with run leases
  every new turn is leased, and there is no opt-out: the lease is what
  tells a turn at work from one whose process is gone. Another worker
  takes a turn over only once its lease was given up or expired.
  Renewals run on threads apart from the work they guard, so a call that
  blocks its caller's thread keeps its turn. `recoverTurns` refuses a
  turn of another configuration, because it may be another agent's on
  the same store, and never settles a write. In a leased run an open
  write is recorded as completed at once, because what was done stays
  done, and as failed only after the write's own lease ended, because
  the request may still arrive.


### Run state machine contracts (design decision, 2026-12-18)

| State | Enters when | Side effect | If it fails here | Committed so far |
|---|---|---|---|---|
| Loading | run starts, lock held | read history | fail typed, afterAgent still runs | nothing |
| BeforeModel | history ready or tools done | none | fail | prior steps only |
| CallingModel | request built | paid request | retry only while nothing was emitted | nothing new |
| ModelDone | response complete and well formed | none | a truncated or errored stream never reaches this state | usage |
| ExecutingTools | response has tool calls and policy allows | external effects | per tool: error result or fail, by configuration | effects already happened are not undone |
| Saving | final answer | write history | CheckpointException; effects already happened | history if the write lands |
| Done / Failed | terminal | emit Completed, or throw | n/a | everything saved |

Kait does not guarantee that a side effect happens once, and
nothing is reported as success that the provider did not finish.
In `invoke` and `stream` a write runs again when the model calls it
again after an unknown outcome. A turn of `start`, `resume` or
`streamTurn` does not send it again with the same arguments, nor
under a declared key whose write is open in this run or another one,
until that write is settled. Within one call a write runs up to `maxAttempts`
times under `ToolRetryPolicy.Transient`. Across runs it runs again when a client
retries a turn, when two turns run at once, and when a run scope's
plain call of a write with a key function is resumed or run by two
processes
(docs/production.md, "When a write can run twice"). Only
`durableStep` and `callAfterApproval` refuse to re-run recorded
work. Core does not dedupe execution itself. Every write tool
chooses its key: a function deriving it from the call, or
`repeat = WriteRepeat.NewWrite`, which says a repeated call is a new write;
leaving it out does not compile (`writeTool`) or fails registration
(`externalTool`, KAIT-E211). The exact idempotency
guarantee: a write tool's derived key is computed once at the
gate from the gated arguments and the per-run context
(`idempotencyKey = { input, context -> ... }`), a blank key is
rejected (`KAIT-E118`, tool not executed), and that same key is
what middleware sees on `ToolCallRequest.idempotencyKey` and what
every write handler `{ input, context, key -> ... }` receives (no
handler shape drops it), so the tool body can pass it to a
downstream system that dedupes. The key is
stable across a rerun of the same logical call exactly when the
declared function is deterministic for that call (derive it from
input/context identity, never from randomness or time). Under
`WriteRepeat.NewWrite` the key is the operation id `runId:step:index`: it
names one call position within one run, so a run resumed under the
same run id repeats it, a new run id changes it, so it dedupes
nothing across runs, and a run id reused for different work gives
two different writes one key. A resumed store-backed run scope is
such a reuse, so its tool port refuses a `WriteRepeat.NewWrite` write
outside `durableStep` (KAIT-E218). Inside `durableStep` the
operation id is `runId:<step id>@<version>:step:index`, so another
step or a new version never shares it; the step's record, not that
key, keeps a completed step from running again. An approval call's id
and key is `runId:<id>@<version>`. In every form, `%`, `:` and `@` in
a run id, step id or call id are written `%25`, `%3A` and `%40`, so
the encoding is injective: two different operations never share an
operation id, and ids without those characters appear unchanged.

Streaming rules: (1) tokens of one response arrive in provider
order; (2) `ToolStarted` events of a step are emitted in declaration
order, and a write tool starts only after the collector has taken
its own `ToolStarted` (read tools may already be running); (3)
`ToolFinished` is emitted in completion order while the model
receives results in declaration order; (4) every `ToolStarted`
has exactly one `ToolFinished`, including on error and timeout,
unless the run is cancelled; (5) a slow collector suspends the
producer, no event is dropped, the buffer is bounded; (6)
`Completed` is emitted exactly once and last, and on failure the
flow throws after already-produced events are delivered. Tool
events carry the provider call `id`. A run scope's
`ModelPort.stream` follows (1), (5) and the no-retry-after-first-chunk
rule: it is a cold flow, each collection is one new model call at the
next step, text chunks arrive as the provider sends them, then one
chunk with the tool calls, usage, finish reason and refusal; a failure
is thrown after the chunks sent before it, and cancelling the
collector cancels the call. A port that cannot stream answers through
the default `stream`, one chunk per `complete`. A scope's event
collector (`runScope(context, events = ...)`) gets `ToolStarted` and
`ToolFinished` for each tool port call, with (4), and the tokens of
its streamed model calls, stamped with the root scope's run id in one
gapless sequence; it runs inline, one event at a time, so a slow
collector slows the port call, and an exception it throws fails that
call. There is no (6): the scope's return or throw ends it.

Hook authority tiers: the core gate decides whether a tool call
may run, before any `wrapToolCall` middleware: the tool's own
`allow` check first, then each `restrictTools` rule in
registration order; the first `Deny` stops evaluation and a
throwing check denies. A rejected call never reaches the
middleware chain, so a middleware that answers without calling its
handler cannot return data for it, and the gated request is frozen:
middleware cannot change the tool, arguments, or idempotency key
after the gate. Interceptors (`wrapModelCall`, `wrapToolCall`)
decide everything else. State hooks (`beforeAgent`, `beforeModel`,
`afterModel`, `afterAgent`) edit history and the loop adopts the
returned state: state is authoritative, so removing a tool call in
`afterModel` means it does not run (fail closed). Listeners
observe only.

The gate runs before the `wrapToolCall` chain, so calls it
rejects never reach `toolCallLimitMiddleware` and do not count
against the tool call limit; only calls that pass the gate count.
Each counts once in a turn, however often the turn is resumed.

Run scope: each run installs a `KaitRun` coroutine context
element (run id plus per-run attributes) visible to middleware
and tools; per-run counters live there, never on shared
middleware instances. A `runScope` block is a run too, and so is
each `childScope`: each gets its own `KaitRun` and attributes and runs
`beforeAgent` once before its block and `afterAgent` once after it,
as the loop does, while sharing the root scope's usage, step counter,
deadline and attempt cap. Provider attempts are counted in the core
at the terminal model handler, separate from logical steps, and
capped per run by `maxProviderAttempts` (default 64, retries
included). `AgentResult` carries `runId` and `providerAttempts`.
Collecting a stream starts one run; collect once. Per-thread
serialization is per agent instance.

Production middleware placement: each built-in sits on the hook
whose authority matches its job. `budgetMiddleware` checks usage in
`beforeModel` and in `afterModel` when tools are pending, so it is a
soft ceiling: every call already in flight when the limit is crossed
completes, so the overshoot is bounded by the calls in flight, one
model call when they are sequential; in a run scope
the same hooks run around each model port call, against the scope's
usage, which is kept in memory, so it starts from zero in a process
that resumes the run. A run scope runs all six hooks: `beforeAgent`
and `afterAgent` around its block, and `beforeModel`,
`wrapModelCall` and `afterModel` around each model port call,
`complete` or `stream`, with the state built from the port request
(its messages, the call's step, the scope's usage). A scope has no
conversation history and no checkpointer, so `beforeAgent` and
`afterAgent` see no messages and a state they return is not used;
`beforeModel`'s messages are what the call sends; `afterModel`'s
last new assistant message is what it returns, and a reask asks
again within the same call and step. The input
guardrail runs in `beforeAgent`, before any paid call, and in a run
scope, which starts with no user message, in `beforeModel` on the
latest user message of each port call; the output
guardrail runs in `wrapModelCall` on final answers, so under
streaming it fires after tokens were delivered. Tool timeout and
output limit are `wrapToolCall` interceptors that act at the tool
boundary. `listenerMiddleware` observes only.
`summarizationMiddleware` compacts in `beforeModel` with an explicit
model and records in the run scope that the kept tail is still over
the trigger, so it does not compact again in that run until history
drops under it.

The agent's own model calls, a run scope's port calls and
`KaitRun.callModel` share one metered terminal; calls outside it are
not metered. Middleware and tools call another model with `KaitRun.callModel`
(experimental), whatever the model instance: the call takes the same
terminal as the agent's own calls, so provider attempts, the budget
scope, `modelCallTimeout` and `maxRetries` apply, and its usage is added
to the run usage before the next hook or check reads it. It skips the
other `wrapModelCall` middleware, so an output guardrail that asks a
judge model does not re-enter itself and `modelCallLimitMiddleware`
counts only the agent's calls. `budgetMiddleware` stays a soft
ceiling: a call made after its check in the same step is seen at the
next check. A direct `ChatModel.complete` call bypasses all of this and
is not metered. Neither is a port call launched on a coroutine scope
outside the run, such as an application scope: it loses the run's
deadline, budget scope and attempt cap while the port still reports
`Managed`. After the run ends `callModel` fails with KAIT-E125.

Runtime ports (experimental): `ModelPort` and `ToolPort` are the model
and tool operations a plain Kotlin strategy calls, and
`ExecutionGuarantees` is what a port declares about which checks run
(nothing verifies the declaration) (`metered`,
`admission`, `restrictions`, `middleware`, `deadlineBound`,
`cancellable`). The run scope's ports are `Managed`; `asUnmanagedPort`
gives plain ports with no run. `ModelPort.complete(ModelPortRequest)`
offers exactly the request's tools at the request's temperature, or
the port's when it sets none; `ModelPort.stream(ModelPortRequest)` is
the same call as a cold `Flow<ModelChunk>`, and its default calls
`complete` and emits one chunk, so a third-party port that cannot
stream still answers. `ToolPort.call(call, step, index)` takes
its identity from the caller: the result answers `call.id`, and the
operation id `runId:step:index` (`runId:<step id>@<version>:step:index`
inside a durable step; the write's key under `WriteRepeat.NewWrite`)
repeats when the run is replayed; ports mint no ids.
Nothing records a port call, so a replayed run scope runs it again
under that key.
Within one run scope an operation id names one call: repeating the
same tool with the same arguments reuses it, and using it for another
tool or other arguments fails with KAIT-E215 before anything runs. That
check is in memory, so with an execution store a `WriteRepeat.NewWrite`
write is refused outside `durableStep` (KAIT-E218): a resumed
run could name another write at the same step and index. The
scope's tool port returns denials, failures and unknown outcomes as
error results whatever `throwOnToolError` says; configuration errors,
call limits and cancellation throw. A
write that started and then crashed, timed out or was cancelled is
unknown on every port, as in the loop: a crash or timeout returns an
`Unknown` result, and a cancellation hands one to the caller's
`InterruptedWriteRecorder` before it is rethrown. Reads keep each
port's mapping. `Tool` and `ToolAdmission` keep internal constructors;
a port over another framework's tools registers them with
`ToolsBuilder.externalTool` and calls `Tool.admit` before running one.

## 6. Milestones

- **M1 — core + test.** State, DSL, agent loop, six hooks, tool schema
  generation, structured output, `FakeModel`, offline tests green.
  (Done 2026-12-18; the `kait-openai` slice of M2 was pulled forward with
  it, including MockEngine tests and the `examples/live-test` runner.
  Live verification against a real endpoint is still pending.)
- **M2 — openai provider.** Chat, streaming, and tool calling verified
  against real endpoints (OpenAI and Ollama), error mapping complete.
- **M3 — ktor + examples.** Plugin, routes, both examples runnable, README
  examples verified verbatim. (Plugin and routes done 2026-12-18:
  `kait-ktor` with auth-namespaced threads, SSE heartbeat/error/
  disconnect semantics, README example covered by a test; standalone
  example apps still pending.)
- **M4 — release prep.** CI, Maven Central publishing (namespace
  verification, signing), CHANGELOG, CONTRIBUTING, issue templates,
  native-image smoke check, executable budget gates (below), and
  shipping `llms.txt` / `llms-full.txt` / public `AGENTS.md` (prepared
  2026-12-18).

Executable budget (design decision 2026-12-18; targets, not yet
enforced — `check` and `preflight` enforce only the dependency and
public-API budgets, and CI runs the tests only):
cold start <=500 ms JVM fat jar / <=50 ms native p50; simple-invoke
framework overhead <=25 us p50; idle RSS <=160 MB JVM / <=48 MB
native; chatbot fat jar <=20 MB; native binary
<=50 MB. The earlier core-jar <=250 KB target is not met: the
compiled kait-core classes jar measures about 366 KB
(2026-12-19), so the figure is removed until a measured budget
replaces it. Core stays reflection-free and native-image friendly.

Repository description (design decision 2026-12-21, applied on
GitHub): "A Kotlin-native AI agent runtime designed for humans and
coding agents. Composable primitives, safe defaults, and verifiable
execution." (design
decision 2026-12-18: no LangChain mention in the description; comparison
belongs in the README); topics:
kotlin, ai-agent, llm, ktor, chatbot, structured-output,
coroutines, openai, ollama, ai-framework, llm-framework, langchain.

At every milestone, README promises must match actual behavior. Documented
but unimplemented features damage community trust more than missing docs.

## 7. Community plan

A project goal is visibility in the Kotlin community. The name — Kait,
Kotlin AI Toolkit, pronounced "kite" — is itself a marketing asset; the rest is
execution:

- Publish to Maven Central so trying Kait is one dependency line.
- README and example quality: first impressions decide stars.
- Get listed in awesome-kotlin; post in Kotlin Slack and on a blog;
  later, meetup and conference talks.
- Steady release cadence and fast issue responses.
- `good first issue` labels to lower the first-contribution bar.

## 8. Open questions

- Maven group: `io.github.ryvn-dev` for now, or buy a domain and use a
  custom namespace later (package `dev.ryvn.kait` already anticipates it).
- Logo: kite motif, to be designed.
- Typed runtime context: decided 2026-12-18 — `Agent<C>` adopted.
  `createAgent { }` yields `SimpleAgent` (`Agent<Unit>`) with the
  original invoke/stream signatures; `createAgent<Ctx> { }` threads
  per-run context to tools and hooks, never persisted.
- Documentation site tooling (decide before v1.0).
