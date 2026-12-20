# Changelog

All notable changes to Kait are recorded here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/). Kait is
pre-release: the API may change in any 0.x version.

## [Unreleased]

Nothing has been released or published yet; this section describes
the first release as it stands. Artifacts: `io.github.ryvn-dev:kait`,
`kait-api`, `kait-core`, `kait-middleware`, `kait-openai`, `kait-ktor`,
`kait-test`. JVM 17 bytecode; built with Kotlin 2.5.0; consumer Kotlin
2.2.0 and 2.5.0 tested (docs/compatibility.md). The owner cuts the version
section at tag time (RELEASING.md).

### Added

- Experimental run observation (`RunRegistry`, `kaitRuns`,
  `runIdFor`, docs/events.md): a run starts once under a run id the
  caller chooses and any number of observers watch it by that id;
  observing never runs anything. A late or reconnecting observer
  replays from a sequence (`Last-Event-ID` or `?from=` over SSE, with
  an `id:` line per event), then gets live events and the terminal
  event once. An event the registry no longer keeps raises
  `RunEventGapException` (KAIT-E128, Ktor 410 `event_gap`) naming the
  first missing sequence. A second start with the same request
  attaches; a different one throws `RunStartConflictException`
  (KAIT-E129, Ktor 409 `run_conflict`). The run completes with nobody
  observing; only `RunRegistry.cancel` or the registry's scope cancel
  it (`RunCancelledException`, KAIT-E130). Run routes scope run ids
  to the principal, so another principal's run is 404. Defaults:
  1024 events per run, 5 minutes retention, 1000 runs.
- Experimental `Agent.stream(message, conversationId, context,
  runId)` streams one run under the caller's run id; the built-in
  runtime uses it for the run's events, scope and default tool
  idempotency keys.
- Experimental approval that survives a restart
  (`KaitRunScope.callAfterApproval`, `ApprovalCall`, `clock` on the
  agent builder, docs/stores.md): on a store-backed run scope a write
  tool runs only once a person approved exactly that call. The first
  call records a pending approval bound to run, step, tool, argument
  hash, principal, tenant, domain version and expiry, saves the run as
  waiting and returns `ApprovalCall.Waiting`. Any process that resumes
  the run id re-checks the tool's allow check and restrictions with
  its own context, runs the tool once if the approval still permits
  the current call, and records the result; a denial is final; an
  expired approval or changed arguments, principal, tenant or domain
  version asks for a new approval. A tool that ran without a saved
  result throws `ExecutionConflictException` (`StepOutcomeUnknown`) on
  resume.
- `kait-api` split out of `kait-core`: the contracts (agent, model, tool,
  middleware, store and error types, plus the experimental runtime ports)
  are their own published artifact, and providers, middleware, stores and
  third-party runtimes depend on it alone. `kait-core` is the default
  runtime and brings `kait-api` in. No package changed: contracts stay in
  `dev.ryvn.kait`, the runtime in `dev.ryvn.kait.core`.

- Conversation version conflicts surface end to end: the agent holds
  the loaded version, saves once per successful run against it (the
  default in-memory checkpointer is version-checked too), and a stale
  save throws the typed `ConversationVersionConflictException`
  (KAIT-E124, Ktor 409 `conversation_version_conflict`, not
  retryable) instead of overwriting another run's turn or wrapping
  the conflict as an uncertain checkpoint failure. The turn is never
  re-run.
- Experimental execution store (`ExecutionStore`,
  `InMemoryExecutionStore`, `JdbcExecutionStore` (experimental, unpublished) for SQLite and
  PostgreSQL, docs/stores.md): versioned run snapshots, step records
  whose intent is persisted before the external call (a started step
  reads as an unknown outcome and is never started again), and
  pending approvals bound to run, step, tool, canonical argument
  hash, principal, tenant, expiry and domain version, decided
  exactly once. Every change is a compare-and-set on the run
  version; a stale write throws `ExecutionConflictException`
  (KAIT-E126). Payloads are opaque JSON in a versioned envelope.
  `ExecutionStoreContract` in kait-test checks any implementation.
  `durableStep` and `callAfterApproval` on a store-backed run scope
  write to it (docs/durable-steps.md); the built-in loop does not.
- Experimental managed run scope (`Agent.runScope` /
  `SimpleAgent.runScope`): plain Kotlin strategies call managed model
  and tool operations with the same gate, `withBudget` and
  `budgetMiddleware` limits, timeout, retry, and usage accounting as
  the built-in loop; child scopes and deadlines included. Agent-level
  before/after hooks (guardrails, summarization) do not run in a
  scope.
- Experimental external-tool factory (`ToolsBuilder.externalTool`,
  `addAll`, `buildManaged`): external tools are side-effecting by
  default and fail registration without an allow check (KAIT-E211);
  `kait-mcp` now uses only this public boundary, no friend module.
- Explicit failure instead of silent loss: a conversationId without a
  checkpointer fails (KAIT-E210), a blanked or deleted answer fails
  (KAIT-E122), and a write whose outcome is unknown is
  `ToolCallOutcome.Unknown` / `UnknownToolOutcomeException`
  (KAIT-E123, Ktor 409 `unknown_outcome`, not retryable).

- Experimental `kait-mcp` module on the official MCP Kotlin SDK
  (0.16.0): import external MCP tools as Kait tools (read-only only
  when declared in code, other tools write-gated and deny-by-default)
  and export gated Kait tools on an MCP server. Not in the default
  `kait` artifact; by maintainer decision it stays experimental and
  unpublished for the alpha (no `kait-mcp` artifact, no ABI dump).

- `io.github.ryvn-dev:kait`: the default dependency. It has no code
  of its own and brings `kait-core`, `kait-middleware`, and
  `kait-openai` as `api` dependencies. `kait-ktor` and `kait-test`
  stay separate artifacts.
- `kait-api`: the contracts (agent, model, tool, middleware, store
  and error types, package `dev.ryvn.kait`) split out of `kait-core`.
  `kait-core` is now only the default runtime (package
  `dev.ryvn.kait.core`: `createAgent`, the loop, built-in retry,
  call-limit and budget middleware, in-memory stores) and brings
  `kait-api` in as an `api` dependency. Providers, middleware,
  stores, Ktor routes and the test kit depend on `kait-api` alone in
  their main code (checked by `checkApiOnly` in `preflight`), so a
  third-party provider, middleware, store or runtime needs no
  `kait-core`; `preflight/api-consumer` builds a toy runtime against
  `kait-api` alone.
- Positioning and docs: "build agents at the speed of thought, in
  Kotlin"; Time to First Correct Agent as the product metric under
  measurement (hypothesis, not a comparative claim); three levels
  (ready-to-use, composable recipes, Kotlin primitives) and feature
  maturity labels (stable, recipes, labs) in README, DESIGN,
  AGENTS, and llms files, with shipped vs roadmap stated for
  discovery surfaces. Booking-agent example in the README, mirrored
  in tests. No API change.

- Library modules compile with Kotlin `explicitApi()`. The manifest,
  re-ask (`reask` / `maxReasks` / `streamOnlyAcceptedText`),
  `KaitRun.attributes` and `KaitRun.callModel`, the Ktor route
  helpers (`conversationIdFor` / `writeAgentSse` / `kaitHttpError`),
  run observation (`RunRegistry` / `kaitRuns` / `runIdFor`, and the
  `Agent.stream(..., runId)` overload), the run scope with
  `durableStep` and `callAfterApproval`, the stores and their
  exceptions (`ConversationVersionConflictException`,
  `ExecutionConflictException`, `DurableStepFailedException`), the
  external-tool factory, `Tool.admit` / `ToolAdmission` /
  `ManagedTool`, the runtime seam (`AgentRuntime` / `AgentSpec` /
  `KaitRuntime` / `createAgent(runtime, ...)`), the ports
  (`ModelPort` / `ToolPort` / `ExecutionGuarantees` /
  `asUnmanagedPort`), the content-part helpers and built-in parts,
  the event-envelope codec (`encodeAgentEvent` /
  `decodeAgentEvent` / `AgentEventStamper`) and `AgentEvent.Custom`,
  `invokeStructuredOutput` / `StructuredOutput` / `StructuredCheck`,
  `ToolRestriction`, `ExecutionStoreContract`, and `kait-mcp` are
  `@ExperimentalKaitApi`: opt-in required, may change before 1.0.

- `kait-core`: the default runtime behind the `kait-api` contracts:
  `createAgent { }` DSL (`dev.ryvn.kait.core.createAgent`) with model,
  system prompt, typed tools (`@Serializable` input classes with
  generated JSON schemas), six middleware hooks, and typed per-run
  context `Agent<C>`.
- `invoke`, structured `invoke<T>` with in-run parse and domain-validation
  repair, and `stream` returning `Flow<AgentEvent>` with token, tool,
  and completion events.
- Production-safe defaults: 120 s run timeout, 3 retries on 429, 5xx,
  and network errors with jittered backoff, `maxSteps = 8`, bounded
  `afterAgent` cleanup.
- Built-in middleware in `kait-core` (package `dev.ryvn.kait.core`):
  retry, model and tool call limits, and `budgetMiddleware`.
  `withBudget` stays with the contracts in `dev.ryvn.kait`.
- `kait-middleware`: optional module with input and output
  guardrails, `toolTimeoutMiddleware`, `toolOutputLimitMiddleware`,
  `listenerMiddleware`, and `summarizationMiddleware`, in package
  `dev.ryvn.kait.middleware`, built only on `kait-api`'s public API;
  use `kait-middleware` and `kait-core` at the same version.
  `GuardrailTripwireException` and `ToolTimeoutException` live with
  the contracts in `kait-api` (package `dev.ryvn.kait`), because
  `KaitException` is sealed.
- Idempotency guarantee: a write tool's declared key is computed once
  at the gate from the input and per-run context
  (`idempotencyKey = { input, context -> ... }`), is the
  `ToolCallRequest.idempotencyKey` middleware sees, and is passed to
  the handler as its third parameter (`{ input, context, key -> ... }`). A blank key fails the call
  with KAIT-E118 and the tool does not run. Core does not dedupe
  execution; without a declared key the fallback is the
  Kait-assigned operation id (`runId:step:index`), stable when the
  same step is replayed.
- Model refusals: `ModelResponse.refusal` and `ModelChunk.refusalDelta`
  carry a provider refusal separately from answer text (Chat
  Completions and Responses, streaming and non-streaming). The run
  throws `ModelRefusalException` (KAIT-E117, `RunOutcome.ModelRefusal`,
  text on `refusal`) without structured repair; kait-ktor answers 422
  `model_refusal`. `FakeStep.Reply` takes a `refusal`.
- Tool retry in the tool contract: `ToolRetryPolicy.Never` (default) or
  `ToolRetryPolicy.Transient(maxAttempts, initialBackoff)`, set with
  `retry = ...` on `readTool` or `writeTool`, waiting
  `initialBackoff * n` before retry n (no jitter).
  Retries reuse the same idempotency key; a write tool declaring
  retry without an idempotency key fails registration with KAIT-E209.
  A keyed write is retried on any non-fatal failure and ends Unknown
  (KAIT-E123) when its last attempt failed with anything but
  `ToolException`; a write without a declared key runs once.
  Denials, configuration errors, argument decode errors, cancellation
  and fatal JVM errors are never retried.
- Dynamic system prompt: `systemPrompt { context, state -> }` adds a
  per-request system message after the static `systemPrompt`; it is not
  saved to history and a blank result adds nothing.
- Manifest: each tool lists `retryMaxAttempts`;
  `AgentMiddleware.middlewareName` names middleware entries, DSL hooks
  report their hook name, and repeated names get a `#n` suffix.
- Tool-call outcome: `ToolResult.outcome` and
  `AgentEvent.ToolFinished.outcome` (`ToolCallOutcome.Completed`,
  `Failed`, `Rejected`, `Cancelled`, `Unknown`). Every `ToolStarted` gets exactly
  one terminal `ToolFinished`, also when the tool throws under
  `throwOnToolError`, is rejected, or is cancelled. The kait-ktor
  `tool_finished` event carries `outcome`.
- KAIT-E207: a tool input or a structured output type
  whose schema root is not a JSON object fails with
  `KaitConfigurationException` naming the fix.
- `StructuredOutputException.kind`, `causeKind`, and `attempts`
  (`StructuredOutputFailure`: `Parse`, `Schema`, `Domain`, `Truncated`,
  `RepairsExhausted`); the message no longer echoes the model reply.
- `CheckpointException.uncertain`: a save failure after tools ran is
  reported as an uncertain outcome that is not safe to rerun blindly.
- Versioned agent manifest (experimental, opt-in): `agent.manifest()`
  and `agent.manifestJson()` describe tools, restrictions, middleware,
  provider kind, and limits for tooling and coding agents.
- Listener failure isolation: a failing `AgentListener` callback no
  longer changes the run by default
  (`onListenerFailure = ListenerFailureBehavior.Continue`, reported to
  `onListenerError`); `ListenerFailureBehavior.Throw` opts in to failing the run. A listener
  failure after a failed call is attached as suppressed to the
  original error.
- `Checkpointer` interface and `InMemoryCheckpointer` bounded by
  message count and LRU thread count; same-thread runs serialize.
- Sealed `KaitException` hierarchy with a `RunOutcome` and a stable
  `code` on every failure: KAIT-E1xx runtime, KAIT-E2xx configuration
  and registration (`KaitConfigurationException`), KAIT-E3xx provider.
- `kait-openai`: OpenAI and OpenAI-compatible provider with Chat
  Completions by default and an opt-in Responses API mode, streaming,
  native structured output with prompt fallback, and API key redaction
  in error messages. `ktor-client-core` is an `api` dependency.
- `kait-ktor`: `install(Kait)` plugin with JSON and SSE chat routes,
  heartbeat comments, a terminal structured `error` event, disconnect
  cancellation, and history namespaced under the authenticated
  principal. Errors map by `KAIT-E*` code, carry it in `code`, and
  denials answer 403.
- `kait-test`: `FakeModel` for scripting replies, tool calls, chunks,
  and errors in offline tests.
- Runnable examples: Ktor chat, structured output, FakeModel
  testing, Ktor streaming with production middleware, booking agent,
  plan-and-execute, durable approval, two-tenant Ktor, and a React
  chat front end.

- `examples/plan-and-execute`: plan-and-execute as one plain Kotlin
  function on the public API (typed plan, allow-gated write tool,
  bounded replan, one shared `withBudget`).
- `RunEnd` (`Completed` / `Failed` / `Cancelled`) reaches
  `afterAgent { state, end, context -> ... }` and `RunSummary.end`; state
  replacements are adopted only on completion.
- `ModelCallRecord.attempts` counts provider attempts behind the
  logical call, retries and the final attempt included.
- `withBudget(maxTokens, maxCost, pricing) { ... }` caps the total
  across every invoke in the block, parallel children and nested
  scopes included; soft ceiling, composes with `budgetMiddleware`.
- `invokeStructured<T>(...)` returns `StructuredResult` (`value`,
  `usage`, `runId`); `invoke<T>` is unchanged.
- `reask(feedback)` inside `afterModel` rejects the model's answer
  and asks again; the rejected answer is not returned, saved, or
  executed. Bounded by `maxReasks` (default 2), then
  `AnswerRejectedException` (KAIT-E121). On streams it requires
  `streamOnlyAcceptedText = true`, which holds each answer's text
  until `afterModel` accepts it. `AgentMiddleware.afterModel` now
  takes a `ModelTurn` first parameter; DSL lambdas are unchanged.
- Experimental `KaitRun.callModel(request)`: middleware and tools
  call any model during a run through the agent's own metered path,
  so usage, `withBudget`, `budgetMiddleware`, `maxProviderAttempts`,
  `modelCallTimeout`, and `maxRetries` count it; other `wrapModelCall`
  middleware does not run on it. A direct `ChatModel.complete` call is
  not metered. Called after its run ended it throws
  `KaitConfigurationException` (KAIT-E125) without calling the model.
- kait-ktor helpers for routes you write yourself:
  `conversationIdFor(principalId, conversationId)` namespaces a
  client conversation id under the authenticated principal,
  `writeAgentSse(flow, heartbeatInterval, exposeToolPayloads, write)`
  writes the built-in SSE events, and `kaitHttpError(error)` returns
  the built-in status and `KaitErrorResponse` for a failure.
- Experimental versioned conversation store: `ConversationStore`
  with compare-and-set saves that throw
  `ConversationVersionConflictException` (KAIT-E124) and never
  re-run a turn, `InMemoryConversationStore`,
  `ConversationStoreCheckpointer` for today's `checkpointer`, and an
  unpublished `kait-store-jdbc` module with SQLite and PostgreSQL
  over plain JDBC (docs/stores.md).

- Extensible content parts: `Message.User.parts` and
  `Message.Assistant.parts` carry `ContentPart`s beyond plain text.
  Third parties implement `ContentPart` (stable `type` plus JSON
  `payload()`); unknown types round-trip as `UnknownContentPart` and
  are never dropped. `ContentPart`, `TextContentPart`,
  `UnknownContentPart` and `ContentPartSerializer` (the
  `{type, payload}` envelope) are stable; `ContentPart.toJson()` and
  `contentPartFromJson(...)` are `@ExperimentalKaitApi`. A provider
  that cannot send a part fails with KAIT-E212 instead of dropping it.
- Experimental event envelope: every `AgentEvent` carries the
  experimental properties `runId`, `eventId`, `sequence` and
  `schemaVersion` (current version 2).
  `encodeAgentEvent` / `decodeAgentEvent` write and read the envelope
  as JSON (version 1 payloads decode with empty ids and sequence 0),
  and `AgentEventStamper` numbers one run's events for runtime
  authors. The kait-ktor SSE DTOs carry the same envelope fields.
- Experimental runtime ports: `ModelPort` and `ToolPort` are the
  managed model/tool operations a capability calls, with
  `ExecutionGuarantees` (`Managed` / `Unmanaged`) stating what the
  runtime enforces per call. `ChatModel.asUnmanagedPort()` and
  `List<Tool>.asUnmanagedPort(context)` give plain-Kotlin ports with
  no run; the tool port still passes the allow gate.
- Experimental third-party runtime seam: implement `AgentRuntime`
  (`agent(spec: AgentSpec<C>)`) and pass it to
  `createAgent(runtime) { ... }`; `KaitRuntime` is the built-in
  runtime. `AgentBuilder` collects the spec, `MiddlewareBuilder`
  the hooks.
- Experimental structured-output seam:
  `Agent.invokeStructuredOutput(message, conversationId, context,
  output)` with `StructuredOutput` (serializer, validator, schema)
  and `StructuredCheck` (`Accepted` / `Rejected`) is the non-reified
  entry point runtimes implement; `invoke<T>` and
  `invokeStructured<T>` delegate to it.
- Experimental `Tool.admit(arguments, context)` runs the allow check
  and idempotency-key derivation exactly as the loop gate and returns
  `ToolAdmission.Denied` (never runs) or `ToolAdmission.Admitted`
  (runs the handler with a caller-supplied key); `ManagedTool` and
  `ToolsBuilder.buildManaged()` build on it.
- `kait-openai` entry point: `openAi(apiKey, model, baseUrl, api,
  reasoningEffort, structuredOutputStrict, extraBody, httpClient,
  configureClient)` returns an `OpenAiChatModel`, a `ChatModel` whose
  `close()` closes a client it created; `api` is `OpenAiApi`
  (`ChatCompletions` by default, `Responses` opt-in). A null or blank
  `apiKey` sends no Authorization header.
- `kait-ktor` routes: `kaitAgent(path)` serves the installed agent,
  `kaitAgent(agent, path)` a `SimpleAgent`, and
  `kaitAgent(agent, context, path)` a typed-context agent;
  `KaitConfig.agentWithContext(agent) { call -> ... }` binds one at
  install time. `allowAnonymous` serves unauthenticated requests
  under a shared anonymous namespace instead of 401. `ChatRequest`
  is the JSON request body.
- `inputGuardrailMiddleware` / `outputGuardrailMiddleware` take a
  check returning `GuardrailResult.Pass` or
  `GuardrailResult.Tripwire(reason)`; a tripwire throws
  `GuardrailTripwireException` with `GuardrailStage.Input` or
  `Output`. Under `stream()` an output tripwire throws after the
  text was already streamed unless `streamOnlyAcceptedText = true`
  (experimental, opt-in) holds it back.
- `TokenPricing(inputPerMillionTokens, outputPerMillionTokens)`
  converts `Usage` to cost for `withBudget` and `budgetMiddleware`;
  `TokenEstimator` estimates message tokens for budgeting and
  summarization, with `TokenEstimator.Approximate` built in.
- Agent builder options: `maxParallelTools` (default 8),
  `cleanupTimeout` (default 10 seconds, null disables),
  `structuredRepairAttempts` (default 1), and `temperature`
  (default null, provider default).
- `kait-test`: `FakeStep.reply` / `replyChunks` / `toolCall` /
  `error` factories, `FakeModel.scripted(...)` and
  `FakeModel.ofSteps(...)`, a handler constructor
  `FakeModel { request -> ... }`, and `FakeModel.requests` recording
  every request received, including failed and exhausted calls.

### Changed

- Published modules compile with Kotlin `languageVersion` and
  `apiVersion` 2.2 and declare kotlin-stdlib 2.2.0 instead of 2.5.0, and
  kotlinx-serialization 1.11.0 instead of 1.13.0, so a project on
  Kotlin 2.2.0 can compile against them (tested); before, Kotlin 2.3
  and older could not read their metadata. `preflightKotlinFloor`
  compiles and runs the quickstart with Kotlin 2.2.0 in `preflight`.
- Renamed and reordered before alpha, so the first release ships one
  naming and parameter-order convention and nobody migrates twice.
  Behaviour is unchanged. `Agent<C>` has one `invoke`, `stream` and
  structured `invoke<T>` signature, `(message, conversationId = null,
  context)`; the two-argument `(message, context)` overloads are gone,
  so a turn without history names the context (`context = ctx`), and
  `SimpleAgent` keeps its conveniences. Identifiers lead and options
  trail: `runScope(executionStore, runId, context)`,
  `requestApproval(runId, approvalId, binding, expiresAt,
  expectedVersion)` (a binding for another run is rejected),
  `RunSnapshot(runId, status, state, version)`,
  `RunRegistry.start(message, conversationId, context, runId)`,
  `kaitAgent(agent, path)`, `kaitAgent(agent, context, path)` and
  `kaitRuns(runs, context, path)`, `listenerMiddleware(listener,
  onListenerFailure, onListenerError, timeSource)`, and in kait-test
  `FakeStep.ToolCallStep(id, name, arguments, argumentsError, text,
  usage, finishReason)` and `FakeStep.Reply(text, usage, finishReason,
  refusal, chunks)`. Exception constructors take domain fields first,
  then `message`, `cause` and extras: `BudgetExceededException(usage,
  cost, maxTokens, maxCost)` and `StructuredOutputException(kind,
  message, cause, causeKind, attempts, field, rawReply)`. Limits say
  what they bound and whether the first attempt counts:
  `maxModelCalls`, `maxToolCalls`, builder and `AgentSpec`
  `maxRetries`, `InMemoryCheckpointer(maxMessages, maxConversations)`,
  `RunRegistry(maxEventsPerRun)`. Renamed: `Message.ToolResult` to
  `Message.ToolOutput` (history JSON is byte-identical),
  `KaitRun.id` to `runId`, `ExecutionGuarantees.deadline` and
  `cancellation` to `deadlineBound` and `cancellable`,
  `KaitRunScope.usage()` to the property `usage`, `child` to
  `childScope`, `StoredRun.step` and `approval` to `stepRecord` and
  `approvalRecord`, the `callAfterApproval` parameter `name` to
  `toolName`, and the `decodeAgentEvent` parameter to `envelope`.
  `UnknownContentPart` is read through `payload()` only;
  `KaitRun.counter` and `AgentSpec.manifest` are experimental; the
  middleware builder gains `onToolRejected { request, error -> }`.
  The Upgrading table below maps every old form to the new one.

- The README keeps the path to a first working agent; middleware
  hooks, production middleware, and the full retry and timeout
  contract moved to `docs/production.md`, and the README's
  "Production controls" section links to each part.
- Before any release, the tool guard model was reduced to one answer
  to "may this tool call run?": `readTool` for reads, `writeTool` with
  a required suspending `allow` check for writes, and
  `restrictTools(name) { ... }` for agent-wide rules, all checked in
  the core gate before any `wrapToolCall` middleware. Removed
  `capability<...>`, `policy()` / `PolicyDecision`,
  `approvalMiddleware`, and the bare `tool<...>` form. Every denial
  is `ToolDeniedException` (KAIT-E114, `RunOutcome.Rejected`; kait-ktor
  answers 403 `tool_denied`). Retired codes E109, E110, E115, E116,
  and E203-E206 are never reused. The manifest is now
  `kait.agent-manifest`: per tool `writes`, `allow`,
  `idempotencyKey`, `retryMaxAttempts`; top-level `restrictions`.
- Every published jar declares a fixed `Automatic-Module-Name`:
  `kait` is `dev.ryvn.kait`, the others `dev.ryvn.kait.<suffix>`
  (`dev.ryvn.kait.api`, `dev.ryvn.kait.core`,
  `dev.ryvn.kait.middleware`, `dev.ryvn.kait.openai`,
  `dev.ryvn.kait.ktor`, `dev.ryvn.kait.test`). A `module-info.java`
  that used the names derived from the file names (`kait.core`,
  `kait.api`, ...) must require the new names.
- The `kait-middleware` declarations now live in package
  `dev.ryvn.kait.middleware`, so `kait-core` and `kait-middleware` no
  longer share a package and both jars work on the Java module path.
- `summarizationMiddleware` sends its summary request through
  `KaitRun.callModel`: the agent's `maxRetries`, `modelCallTimeout`, and
  `maxProviderAttempts` now govern it and `providerAttempts` counts
  it. Its own `retries` and `modelCallTimeout` parameters are removed,
  and `kait-middleware` is no longer a friend module of `kait-core`.
- `ManagedTool.call` (experimental, used by `kait-mcp` exported tools)
  now goes through the same gate as the agent loop, the new
  experimental `Tool.admit`: a blank idempotency key fails with
  KAIT-E118 and an exception from the key function surfaces as
  `ToolException`. In both cases the tool does not run.
- Public types that will gain fields are ordinary final classes
  instead of data classes, so adding a field later does not break
  binary compatibility: they have no `copy` or `componentN`, and keep
  value `equals`, `hashCode` and `toString`. Fields added after the
  first release are set, and a changed copy derived, with a
  `withX(...)` function instead of a constructor parameter. Converted: `AgentState`, `AgentResult`,
  `StructuredResult`, `ModelRequest`, `ModelResponse`, `ModelChunk`,
  `ToolCallRequest`, `ToolResult`, `Usage`, `TokenPricing`, `ToolSpec`.
  The data classes that remain say why in `gradle/data-classes.txt`.
  `Usage` keeps its JSON and its `(inputTokens, outputTokens)`
  constructor with defaults. The listener records
  `ModelCallRecord`, `ToolCallRecord` and `RunSummary` are plain
  classes too, created only by `listenerMiddleware`, and so are the
  kait-ktor response DTOs `ChatResponse`, `KaitError`,
  `KaitErrorResponse`, `ChatTokenEvent`, `ChatToolStartedEvent` and
  `ChatToolFinishedEvent`, created only by the routes and
  `kaitHttpError`; their JSON is unchanged.

Plain-class conversions (source changes needed when moving from a
pre-release build; see also Upgrading below):

- `state.copy(messages = m)` becomes `state.withMessages(m)`;
  likewise `withStep(n)` and `withUsage(u)`. Chain them to change
  several fields.
- `AgentResult(text, messages, usage, finishReason, runId = id,
  providerAttempts = n)` becomes `AgentResult(text, messages, usage,
  finishReason).withRunId(id).withProviderAttempts(n)`;
  `result.copy(runId = id)` becomes `result.withRunId(id)`.
- `StructuredResult(value, usage, runId)` becomes
  `StructuredResult(value, usage).withRunId(runId)`.
- `ModelRequest(model, messages, tools = t, step = n)` becomes
  `ModelRequest(model, messages).withTools(t).withStep(n)`; likewise
  `withTemperature(x)`, and `withResponseSchema(schema, name)` sets
  both schema fields. `request.copy(model = m)` becomes
  `request.withModel(m)`.
- `ModelResponse(message, usage, finishReason, refusal = r)` becomes
  `ModelResponse(message, usage, finishReason).withRefusal(r)`;
  `response.copy(usage = u)` becomes `response.withUsage(u)`.
- `ModelChunk(refusalDelta = r)` becomes
  `ModelChunk().withRefusalDelta(r)`.
- `ToolResult(id, text, isError = true, outcome = o)` becomes
  `ToolResult(id, text, isError = true).withOutcome(o)`;
  `result.copy(text = t)` becomes `result.withText(t)`.
- `ToolCallRequest(call, tool, runId, operationId = op)` becomes
  `ToolCallRequest(call, tool).withRunId(runId).withOperationId(op)`;
  `request.copy(tool = t)` becomes `request.withTool(t)`.
- `usage.copy(outputTokens = n)` becomes `usage.withOutputTokens(n)`
  (likewise `withInputTokens`), and `val (input, output) = usage`
  becomes `usage.inputTokens` and `usage.outputTokens`.
- `pricing.copy(inputPerMillionTokens = p)` becomes
  `pricing.withInputPerMillionTokens(p)` (likewise
  `withOutputPerMillionTokens`).
- `spec.copy(description = d)` becomes `spec.withDescription(d)`
  (likewise `withName` and `withParameters`), and
  `val (name, description, parameters) = spec` reads the properties.
- `ModelCallRecord`, `ToolCallRecord` and `RunSummary` have internal
  constructors and no `copy`: a listener reads their properties, and a
  test compares properties instead of building an expected record.
- The kait-ktor response DTOs have internal constructors and no
  `copy`: decode them from JSON (clients) or take them from
  `kaitHttpError` (servers).
- Destructuring a converted type (`val (text, messages) = result`)
  no longer compiles; read the properties instead.
- `RetryMiddleware` and `retryMiddleware(...)` reject a zero or
  negative `initialBackoff` or `maxBackoff` at construction with
  `KaitConfigurationException` (KAIT-E214) instead of retrying with
  no wait.
- `RateLimitException.retryAfter` is a `Duration?` and defaults to
  null: an unknown provider delay is no longer reported as 1 s. The
  retry middleware honours a positive hint (capped by
  `maxRetryAfter`) and otherwise uses its normal jittered backoff;
  the OpenAI model reports a missing or unreadable `Retry-After` as
  null. kait-ktor still sends no `Retry-After` header.
- `Message.ToolOutput` has an optional `toolName`, null by default.
  The loop fills it with the name the model called, including for
  results it reports as not executed. JSON is unchanged for a result
  without a name (the field is omitted, also with
  `encodeDefaults = true`), and JSON written before the field existed
  still decodes; `kait-store-jdbc` stores and loads the name the same
  way.
- `ExecutionGuarantees.gated` is split into `admission` (the tool's
  own `Tool.admit`), `restrictions` (the agent's `restrictTools`
  rules) and `middleware` (`wrapToolCall`, or `wrapModelCall` on a
  model port), so a port that runs only admission can say so. The
  unmanaged tool port from `List<Tool>.asUnmanagedPort` now declares
  `admission = true` and no longer equals `ExecutionGuarantees.Unmanaged`.
- `ToolPort.call` takes the caller's `ToolCall`, model step and index
  within the step instead of a name and arguments. The result answers
  the call's id, and the operation id is `runId:step:index`, which a
  write without a declared idempotency key uses as its key, so a
  replayed run repeats the key. Ports mint no ids: the run scope's
  port no longer makes up `scope-<uuid>` call ids or counts calls,
  and `List<Tool>.asUnmanagedPort(context, runId)` takes the run id.
  A call whose arguments were not valid JSON is rejected without
  running, as in the loop.
- `ModelPort.complete` takes a `ModelPortRequest` (messages, then
  `withTools` and `withTemperature`) instead of messages or a prompt,
  so a capability picks the tools and temperature of each call. A
  request offers no tools until `withTools`; before, the run scope's
  port offered every agent tool on every call and
  `ChatModel.asUnmanagedPort` offered none. A null temperature uses the
  port's own: the agent's, or the one passed to `asUnmanagedPort`.
- Every tool port reports an interrupted write as `Unknown`, as the
  loop does. `List<Tool>.asUnmanagedPort` now reports a write that
  crashed or timed out inside the tool as `Unknown` instead of
  `Failed`; only `ToolException` means nothing took effect. A started
  write cancelled with its caller is handed, as an `Unknown` result, to
  the new experimental `InterruptedWriteRecorder` in the caller's
  coroutine context, and then the cancellation is rethrown. Reads keep
  their mapping.
- `conversationIdFor(principalId, conversationId)` returns `String?`:
  a null or blank conversation id returns null, a stateless turn, as
  the built-in routes treat it. It no longer maps to a shared
  `"default"` history.
- `ToolResult.withIsError` derives the outcome again when it was
  derived (`Completed` or `Failed`), so `withIsError(true)` can no
  longer produce an error result whose outcome is `Completed`. An
  outcome set with `withOutcome` (`Unknown`, `Rejected`,
  `Cancelled`) is kept.
- `ManagedTool.call` (and so `Server.kaitTools`) gives a write that
  declares no idempotency key `external:<toolName>:<random UUID>`,
  new on every call, instead of the constant `external:<toolName>`
  shared by every call. Declare `idempotencyKey` when a caller may
  retry.
- `RunStartConflictException` (KAIT-E129) has outcome
  `ConfigurationError` instead of `Rejected`: reusing a run id for a
  different request is API misuse, and `Rejected` means a tool call
  or guardrail rejected the work. `RunEventGapException` keeps
  `BudgetExceeded` (the event limit stopped the observer) and
  `RunCancelledException` keeps `UnknownOutcome` (started tools may
  have taken effect); their KDoc and docs/events.md now say why. The
  Ktor mapping is by code and does not change.
- `RetryMiddleware` and `retryMiddleware` reject a negative
  `maxRetries` or `maxRetryAfter` with `KaitConfigurationException`
  (KAIT-E214), like a zero or negative backoff, instead of
  `IllegalArgumentException`.
- A run scope's tool port refuses a call to a tool that the model
  request of the same step did not offer, as the agent loop does: the
  result is `Rejected`, `onToolRejected` runs, and the tool never
  runs. A step with no model call still accepts every agent tool.
- Listener records carry the run: `ModelCallRecord.runId`,
  `ToolCallRecord.runId` and `RunSummary.runId` (empty outside a Kait
  run), so records of concurrent runs can be correlated.
  `ToolCallRecord.outcome` says how the call ended: the result's
  `ToolCallOutcome`, or for a thrown exception `Unknown`
  (`UnknownToolOutcomeException`), `Rejected` (`ToolDeniedException`)
  or `Failed`.
- The `KaitException` base constructor requires `outcome` and `code`;
  the `ProviderFailure` and KAIT-E100 defaults are gone, so a
  subclass cannot inherit a wrong classification. The class is
  sealed, so no code outside Kait changes; KAIT-E100 is reserved and
  no exception carries it.
- `openAi(...)` returns `OpenAiChatModel` instead of `ChatModel`, so
  a caller that let it create the HTTP client can `close()` it.
- `ConversationVersionConflictException` (KAIT-E124) is stable:
  `invoke` with the default checkpointer throws it, so it can be
  caught by type without opt-in. `ConversationStore` stays
  experimental.
- `AgentEvent.runId`, `eventId`, `sequence` and `schemaVersion` are
  `@ExperimentalKaitApi`, like the `encodeAgentEvent` /
  `decodeAgentEvent` codec that writes them. Collecting a stream and
  reading event content needs no opt-in. The kait-ktor SSE payloads
  and `ChatResponse` keep these fields as stable JSON fields.
- `TextContentPart`, `UnknownContentPart` and `ContentPartSerializer`
  are stable, like `ContentPart` and the stable `parts` of
  `Message.User` and `Message.Assistant` that hold them.
  `ContentPart.toJson()` and `contentPartFromJson(...)` stay
  experimental.

### Fixed

- Every published javadoc jar except `kait`'s holds that module's
  Dokka HTML reference, so IDEs and javadoc.io show the API docs; they
  held only a manifest. `kait` has no code, so its javadoc jar stays
  empty.
- `kait-test` declares JUnit Jupiter API as an `api` dependency in its
  POM and Gradle module metadata. `ExecutionStoreContract` is a JUnit 5
  test class, so a store's contract test now compiles with `kait-test`
  alone; add a JUnit 5 engine to run it, as for any JUnit 5 test.
- `kait-ktor` declares `kotlinx-serialization-json` as an `api`
  dependency (POM `compile` scope, was `runtime`), because its public
  event types expose `JsonObject`.

- `mcpTools` follows `tools/list` pagination to the last page instead
  of importing only the first, so `expose` can name a tool on any
  page. A server that repeats a cursor or still pages after 100 pages
  fails the import with `ToolException` (KAIT-E104) naming that
  behaviour.
- `kait-openai` reports a content part it cannot send as
  `KaitConfigurationException` (KAIT-E212) before any HTTP call, on
  both `complete` and `stream`, instead of wrapping it as
  `ProviderException` (KAIT-E301, "Could not reach provider").
- Tool names are checked at registration: `readTool`, `writeTool`,
  `externalTool`, `add`, and therefore `mcpTools`, throw
  `KaitConfigurationException` (KAIT-E213) naming the tool when its
  name does not match `^[a-zA-Z0-9_-]{1,64}$`, instead of registering a
  name a provider may reject at call time. This is Kait's own rule,
  chosen so a tool registers the same way on every provider. An MCP
  import names the fix: leave the tool out with `expose`, or rename it
  on the server.
- A run scope's `timeout` is one deadline for everything inside it.
  An `invoke`, `invokeStructured` or `stream` of any agent called in
  the scope, a child scope, or a nested run scope gets the time left,
  not a fresh timeout of its own. When the deadline passes, the nested
  run is cancelled first and ends like a run that hit its own
  `timeout`: it throws `KaitTimeoutException` (KAIT-E103) with the
  scope's timeout, `afterAgent` sees `RunEnd.Failed` even when that
  agent has no `timeout` of its own (it saw `RunEnd.Cancelled`), and a
  stream reports a write in flight as `ToolCallOutcome.Unknown` (its
  `ToolFinished` event was lost). The scope is cancelled after the
  nested run returns, so a strategy that catches the timeout is still
  stopped.

- Tool argument decode errors are never retried, so a tool with a
  transient retry policy no longer waits out the backoff on arguments
  that cannot parse.
- Stamping an event returns a stamped copy instead of rewriting the
  shared instance, and the default `stream(..., runId)` numbers the
  events it stamps 0, 1, 2, ... instead of keeping their own
  sequence, so SSE ids and `Last-Event-ID` resume work for a runtime
  that does not number its events.
- The stable inline `invoke<T>` and `invokeStructured<T>` compile to a
  call to a stable bridge, so consumer bytecode no longer embeds the
  experimental `StructuredOutput` and `invokeStructuredOutput`.
- `modelCallLimitMiddleware` and `toolCallLimitMiddleware` keep each
  instance's per-run counter under a unique key, so two instances can
  never share one.
- A run-ended cancellation or `modelCallTimeout` that arrives while
  `kait-openai` reads an error body is rethrown instead of becoming a
  `ProviderException`; the same cancellation fix applies to
  `ExecutionStoreContract` and the react-chat example.
- Experimental `anonymousRunIdFor(runId)` gives custom routes the
  registry id of a run started without a principal under
  `allowAnonymous`.

### Upgrading

Nothing has been tagged or published yet, so there is no released
version to upgrade from. This list records the source and binary
breaks made while the first release was being built, for anyone
tracking the repository directly. Recompile against the new
artifacts in every case; binary-only consumers must not mix old and
new jars.

Renamed and reordered before alpha (source breaks; see Changed):

| Old | New |
| --- | --- |
| `agent.invoke(message, ctx)`, `stream(message, ctx)`, `invoke<T>(message, ctx)` on `Agent<C>` | `invoke(message, context = ctx)` (or `invoke(message, conversationId, ctx)`); same for `stream` and `invoke<T>` |
| `runScope(context, executionStore, runId) { }` | `runScope(executionStore, runId, context) { }` |
| `BudgetExceededException(usage, maxTokens, cost, maxCost)` | `BudgetExceededException(usage, cost, maxTokens, maxCost)` |
| `StructuredOutputException(message, cause, kind, causeKind, attempts, field, rawReply)` | `StructuredOutputException(kind, message, cause, causeKind, attempts, field, rawReply)` |
| `requestApproval(approvalId, binding, expiresAt, expectedVersion)` | `requestApproval(runId, approvalId, binding, expiresAt, expectedVersion)` |
| `RunSnapshot(runId, version, status, state)` | `RunSnapshot(runId, status, state, version)` |
| `Message.ToolResult` | `Message.ToolOutput` (stored JSON unchanged) |
| `KaitRun.id` | `KaitRun.runId` |
| `ExecutionGuarantees(..., deadline = , cancellation = )`, `.deadline`, `.cancellation` | `ExecutionGuarantees(..., deadlineBound = , cancellable = )`, `.deadlineBound`, `.cancellable` |
| `RunRegistry(..., bufferCapacity = n)` | `RunRegistry(..., maxEventsPerRun = n)` |
| `runs.start(runId, message, conversationId, context)` | `runs.start(message, conversationId, context, runId)` |
| `usage()`, `child { }` in `KaitRunScope` | `usage`, `childScope { }` |
| `modelCallLimitMiddleware(limit = n)`, `ModelCallLimitMiddleware.limit` | `modelCallLimitMiddleware(maxModelCalls = n)`, `.maxModelCalls` |
| `toolCallLimitMiddleware(limit = n)`, `ToolCallLimitMiddleware.limit` | `toolCallLimitMiddleware(maxToolCalls = n)`, `.maxToolCalls` |
| `createAgent { retries = n }`, `AgentSpec.retries` | `createAgent { maxRetries = n }`, `AgentSpec.maxRetries` |
| `InMemoryCheckpointer(maxThreads = n)` | `InMemoryCheckpointer(maxConversations = n)` |
| `kaitAgent(path, agent)` | `kaitAgent(agent, path)` |
| `kaitAgent(path, agent) { call -> ctx }` | `kaitAgent(agent, context = { call -> ctx }, path = path)` |
| `kaitRuns(path, runs) { call -> ctx }` | `kaitRuns(runs, context = { call -> ctx }, path = path)` |
| `listenerMiddleware(listener, timeSource)` | `listenerMiddleware(listener, timeSource = timeSource)` |
| `FakeStep.ToolCallStep("tool", args)` (positional) | `FakeStep.ToolCallStep(name = "tool", arguments = args)`, or `FakeStep.toolCall("tool", args)` |
| `FakeStep.Reply(text, usage, chunks)` (positional) | `FakeStep.Reply(text, usage, chunks = chunks)` |
| `unknownPart.payload` | `unknownPart.payload()` |
| `KaitRun.counter(name)`, `AgentSpec.manifest(...)` | the same, inside `@OptIn(ExperimentalKaitApi::class)` |
| `storedRun.step(key)`, `storedRun.approval(id)` | `storedRun.stepRecord(key)`, `storedRun.approvalRecord(id)` |
| `callAfterApproval(..., name = "tool", ...)` | `callAfterApproval(..., toolName = "tool", ...)` |
| `decodeAgentEvent(payload = json)` | `decodeAgentEvent(envelope = json)` |

Source breaks (code must change):

- Middleware imports moved: `import dev.ryvn.kait.listenerMiddleware`
  becomes `import dev.ryvn.kait.middleware.listenerMiddleware` (same
  for the guardrail, tool timeout, tool output limit, and
  summarization factories and their types).
- Default-runtime imports moved to `dev.ryvn.kait.core` with the
  `kait-api` split: `createAgent`, `budgetMiddleware`,
  `retryMiddleware`, `modelCallLimitMiddleware`,
  `toolCallLimitMiddleware` (and their classes),
  `InMemoryCheckpointer`, `InMemoryConversationStore`,
  `InMemoryExecutionStore`, and `ConversationStoreCheckpointer`.
  The contracts they implement stay in `dev.ryvn.kait`, and so does
  `withBudget`. Code that depended on `kait-core` only for contracts
  can depend on `kait-api` alone; `kait-core` brings `kait-api` in,
  so existing `kait-core` dependencies keep compiling once imports
  move.
- Plain-class conversions: see the list under Changed above
  (`copy`/`componentN` gone, base-fields constructor plus
  `withX(...)`, listener records and kait-ktor DTOs created only by
  Kait).
- `summarizationMiddleware(model, triggerTokens, retries = ...,
  modelCallTimeout = ...)` no longer takes `retries` or
  `modelCallTimeout`; set them on the agent instead:
  `createAgent { maxRetries = 3; modelCallTimeout = 30.seconds }`.
- The tool guard model is `readTool` / `writeTool(allow = ...)` /
  `restrictTools(name) { ... }`. Removed: `capability<...>()`,
  `policy()` / `PolicyDecision`, `approvalMiddleware`, and the bare
  `tool<...>()` form, which becomes `readTool<...>()` for reads or
  `writeTool<...>(allow = { _, _ -> ToolDecision.Allow })` for
  writes that need no check.
- `AgentMiddleware.afterModel(state, context)` is now
  `afterModel(turn, state, context)` with a `ModelTurn` first
  parameter (for `reask`); DSL `afterModel { state -> ... }` lambdas
  are unchanged.
- Exhaustive `when` over `AgentEvent` needs one more branch for the
  experimental subtype: add `is AgentEvent.Custom -> ...` or an
  `else` branch.
- The manifest, re-ask (`reask` / `maxReasks` /
  `streamOnlyAcceptedText`), `KaitRun.attributes`,
  `KaitRun.callModel`, the Ktor route helpers, the run scope,
  `durableStep`, `callAfterApproval` / `ApprovalCall`, the builder
  `clock`, the stores, the external-tool factory, and `kait-mcp`
  are `@ExperimentalKaitApi`: add
  `@OptIn(ExperimentalKaitApi::class)` where you use them.

- `RateLimitException.retryAfter` is nullable: `delay(e.retryAfter)`
  becomes `delay(e.retryAfter ?: fallback)`, and
  `e.retryAfter.inWholeSeconds` becomes
  `e.retryAfter?.inWholeSeconds`.
- `ExecutionGuarantees(metered, gated, deadline, cancellation)`
  becomes `ExecutionGuarantees(metered, admission, restrictions,
  middleware, deadlineBound, cancellable)`; `guarantees.gated` becomes
  `guarantees.admission && guarantees.restrictions &&
  guarantees.middleware`, or the one check you rely on.
- `model.complete("plan")` becomes
  `model.complete(ModelPortRequest(listOf(Message.User("plan"))))`,
  and `model.complete(messages)` becomes
  `model.complete(ModelPortRequest(messages).withTools(tools.tools))`
  when the model may call the run's tools.
- `tools.call("lookup", arguments)` becomes
  `tools.call(ToolCall(callId, "lookup", arguments), step, index)`,
  usually `tools.call(call, step, index)` with the model's call;
  `tools.asUnmanagedPort(context)` becomes
  `tools.asUnmanagedPort(context, runId)`.
- `conversationIdFor` returns `String?`. Code that needs a non-null
  id, such as `checkpointer.load(conversationIdFor(user, id))`,
  becomes `conversationIdFor(user, id)?.let { checkpointer.load(it) }`;
  passing it to `invoke` or `stream` compiles unchanged.
- Reading `event.runId`, `event.eventId`, `event.sequence` or
  `event.schemaVersion` on an `AgentEvent` needs
  `@OptIn(ExperimentalKaitApi::class)`; before: `val id = event.runId`;
  after: `@OptIn(ExperimentalKaitApi::class) val id = event.runId`.
  A run id without opt-in is on `AgentResult.runId`.

Binary breaks (source still compiles, old compiled callers do not):

- `AgentEvent` variants gained envelope properties (`runId`,
  `eventId`, `sequence`, `schemaVersion`) outside their constructors;
  `copy` does not carry them.
- `AgentMiddleware` gained `middlewareName`, `tools`, and
  `onToolRejected` default methods; `ChatModel` gained
  `providerKind`; `KaitRun` gained the abstract
  `providerAttemptCount()`, which breaks existing `KaitRun`
  subclassers at compile and link time.
- `AgentMiddleware.afterModel` gained a `ModelTurn` first parameter
  (binary as well as source).

- `Message.User` and `Message.Assistant` constructors and `copy`
  gained a defaulted `parts` parameter.
- `Tool` and `ManagedTool` gained `parallel`; `writeTool` and
  `externalTool` gained a defaulted `parallel` parameter.
- The contract classes moved from the `kait-core` jar to the new
  `kait-api` jar (same `dev.ryvn.kait` names), and the default
  runtime classes moved to `dev.ryvn.kait.core`: old compiled
  callers need the new jars and, for runtime types, recompiling.
- The plain-class conversions removed `copy`, `componentN` and the
  old all-fields constructors of `AgentState`, `AgentResult`,
  `StructuredResult`, `ModelRequest`, `ModelResponse`, `ModelChunk`,
  `ToolCallRequest` and `ToolResult`, and `copy` and `componentN` of
  `Usage`, `TokenPricing` and `ToolSpec`; the listener records and the
  kait-ktor response DTOs lost their public constructors.
- `Message.ToolOutput` gained a defaulted `toolName` parameter in its
  constructor and `copy`, and a `component4`.
- `openAi(...)` returns `OpenAiChatModel`; source that stores it in a
  `ChatModel` still compiles, but old compiled callers of `openAi`
  must be recompiled.

Behaviour breaks (same code, different result):

- `agent.invoke(message, conversationId = "x")` without a
  checkpointer now fails with KAIT-E210 instead of silently keeping
  no history; pass a checkpointer, or omit the conversation id for a
  stateless turn. Through kait-ktor, a null or blank
  `conversationId` is stateless.
- Write tools run serially by default, in the model's order;
  consecutive reads still run in parallel. Declare
  `parallel = true` on a write tool to opt back in.
- History commits before `afterAgent` hooks: their rewrites change
  the returned text and `Completed` only, never saved history, and
  hooks see `RunEnd.Completed` only after a successful commit.
- Removing or blanking the answer in `afterModel` or `afterAgent`
  fails with KAIT-E122 instead of returning an empty success.
- A started write that times out, is cancelled, or throws an
  unexpected exception or non-fatal `Error` (such as `TODO()`) is
  `ToolCallOutcome.Unknown` (`UnknownToolOutcomeException`,
  KAIT-E123); a transient retry policy resends it only when the tool
  declares an idempotency key, with that key. Throw `ToolException`
  from a handler to assert nothing happened.
- The default in-memory checkpointer is version-checked: a stale
  save fails with KAIT-E124 instead of last-save-wins.
- Without a declared idempotency key, the loop's fallback key is the
  operation id `runId:step:index`, not `runId:callId`.
  `ToolCallRequest.idempotencyKey` outside a run still falls back to
  `runId:callId`, and `ManagedTool.call` to
  `external:<toolName>:<random UUID>`, new on every call.

- A tool name outside `^[a-zA-Z0-9_-]{1,64}$` (for example
  `purchase.create`, a name with a space, or a non-ASCII letter) now
  fails registration with KAIT-E213; rename it, for example to
  `purchase_create`. An MCP server tool with such a name fails
  `mcpTools`; leave it out with `expose` or rename it on the server.
- `RetryMiddleware(initialBackoff = Duration.ZERO)` (or a zero or
  negative `maxBackoff`) now fails with KAIT-E214; pass a positive
  duration, or `maxRetries = 0` to turn retries off.
- `RateLimitException()` without a delay, and an OpenAI 429 without
  a readable `Retry-After`, now retry after the normal backoff
  (200 ms doubling to at most 5 s, jittered) instead of 1 s.
- A write tool that throws anything but `ToolException` through
  `asUnmanagedPort` returns an `Unknown` result whose text names the
  idempotency key (KAIT-E123) instead of a `Failed` one; throw
  `ToolException` when nothing took effect.
- Tool results the loop adds to history carry `toolName`, so they are
  no longer equal to a `Message.ToolOutput(id, text, isError)` built
  without a name; compare with `toolName = "..."` or compare fields.
- `conversationIdFor(user, null)` and `conversationIdFor(user, " ")`
  return null instead of the id of a shared `"default"`
  conversation, so a turn without a conversation id keeps no
  history; send an explicit id such as `"default"` to keep one.
- `result.withIsError(true)` on a `Completed` result returns a
  `Failed` result instead of keeping `Completed`, and
  `withIsError(false)` on a `Failed` one returns `Completed`. Call
  `withOutcome(...)` after `withIsError` to set another outcome.
- `RunStartConflictException.outcome` is `RunOutcome.ConfigurationError`
  instead of `RunOutcome.Rejected`; branch on the exception type or
  KAIT-E129 rather than the outcome.
- `RetryMiddleware(maxRetries = -1)` and a negative `maxRetryAfter`
  throw `KaitConfigurationException` (KAIT-E214) instead of
  `IllegalArgumentException`; catch `KaitConfigurationException`, or
  pass `maxRetries = 0` to turn retries off.
- In a run scope, `tools.call(call, step, index)` for a tool missing
  from that step's `model.complete(...)` request returns a `Rejected`
  result instead of running it; offer the tool in that request with
  `withTools(...)`.
- Builder settings are checked at `build`: no model, a non-positive
  `maxSteps`, `maxParallelTools`, `maxProviderAttempts`, `timeout`,
  `modelCallTimeout` or `cleanupTimeout`, a negative retry or repair
  count, or two tools with one name throw `KaitConfigurationException`
  (KAIT-E216) instead of `IllegalArgumentException`, or instead of
  failing on the first call.
- A full `RunRegistry` throws `RunCapacityException` (KAIT-E131)
  instead of `IllegalStateException`; the run routes answer 503
  `run_capacity` only for it, and any other failure of a start keeps
  its own mapping.
- A run scope's tool port returns denials, failures and unknown
  outcomes as error results even with `throwOnToolError = true`.
- In a run scope, `tools.call` with an operation id already used for
  another tool or other arguments throws `KaitConfigurationException`
  (KAIT-E215) and runs nothing; advance `step` or `index` per call.
- Resuming `callAfterApproval` with the stored `expiresAt` after its
  approval expired throws `ExecutionConflictException` (KAIT-E126,
  `ApprovalExpired`) instead of `IllegalArgumentException`.
- A throwing `allow` check shows the model the fixed reason "allow
  check failed" instead of the exception message; the exception is the
  `ToolDeniedException` cause that listeners get.
- A call refused by `toolCallLimitMiddleware` is
  `ToolCallOutcome.Rejected`, not `Failed`.
- An OpenAI error object inside a 200 response or a stream: a string
  `code` is no longer read as the status, a deterministic error (for
  example `invalid_api_key`, `context_length_exceeded`, or an
  `invalid_request_error` without a code) is a `ProviderException`
  with status 200 and is not retried, and `rate_limit_exceeded` is a
  `RateLimitException`.

### Known limitations

- No RAG or multi-agent. Pause-and-resume approval exists only in a
  store-backed run scope (`callAfterApproval`, experimental); in the
  built-in loop tool approval is a synchronous decision.
- No structured-output HTTP endpoint in `kait-ktor`.
- The JDBC conversation and execution stores are experimental and
  unpublished for the alpha; the in-memory checkpointer is the
  published default.
- Run observation is in-process only: events are not persisted, so
  another process or a restart does not know the run and a start
  there runs the turn again, guarded only by idempotency keys. An
  observer that needs an evicted event gets a gap error, and a
  finished run is forgotten after its retention.
