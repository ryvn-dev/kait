# Changelog

All notable changes to Kait are recorded here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/). Kait is
pre-release: the API may change in any 0.x version.

## [Unreleased]

### Added

- `RunEnd` (`Completed` / `Failed` / `Cancelled`) reaches
  `afterAgent { state, end, context -> ... }` and `RunSummary.end`; state
  replacements are adopted only on completion.

- `ModelCallRecord.attempts` counts provider attempts behind the
  logical call, retries and the final attempt included.

- `withBudget(maxTokens, maxCost, pricing) { ... }` caps the total
  across every invoke in the block, parallel children and nested
  scopes included; soft ceiling, composes with `budgetMiddleware`.

- `invokeStructured<T>(...)` returns `StructuredResult(value, usage,
  runId)`; `invoke<T>` is unchanged.

- `reask(feedback)` inside `afterModel` rejects the model's answer
  and asks again; the rejected answer is not returned, saved, or
  executed. Bounded by `maxReasks` (default 2), then
  `AnswerRejectedException` (KAIT-E121). On streams it requires
  `streamOnlyAcceptedText = true`, which holds each answer's text
  until `afterModel` accepts it. `AgentMiddleware.afterModel` now
  takes a `ModelTurn` first parameter; DSL lambdas are unchanged.
- `summarizationMiddleware(modelCallTimeout = ...)` bounds each
  summary attempt; an attempt over it is retried, then the run throws
  `KaitTimeoutException` (KAIT-E103, `perModelCall = true`). The
  summary request stays outside the agent's `modelCallTimeout` and
  `maxProviderAttempts`; without it only `timeout` bounds it.
- kait-ktor helpers for routes you write yourself:
  `conversationIdFor(principalId, conversationId)` namespaces a
  client conversation id under the authenticated principal,
  `writeAgentSse(flow, heartbeatInterval, exposeToolPayloads, write)`
  writes the built-in SSE events, and `kaitHttpError(error)` returns
  the built-in status and `KaitErrorResponse` for a failure.

### Changed

- One answer to "may this tool call run?": `readTool` for reads,
  `writeTool` with a required suspending `allow` check for writes,
  and `restrictTools(name) { ... }` for agent-wide rules. Removed
  `capability<...>`, `policy()` / `PolicyDecision`,
  `approvalMiddleware`, and the bare `tool<...>` form. Every denial
  is `ToolDeniedException` (KAIT-E114, `RunOutcome.Rejected`; kait-ktor
  answers 403 `tool_denied`). Retired codes E109, E110, E115, E116,
  and E203-E206 are never reused. The manifest is now
  `kait.agent-manifest`: per tool `writes`, `allow`,
  `idempotencyKey`, `retryMaxAttempts`; top-level `restrictions`.

## [0.1.0-alpha.1] - unreleased draft

Not yet released or published; the entries below describe the
draft as first written and are superseded where [Unreleased]
above says otherwise (notably the one-guard tool model).
Artifacts: `io.github.ryvn-dev:kait-core`,
`kait-middleware`, `kait-openai`, `kait-ktor`, `kait-test`. JVM 17
bytecode, Kotlin 2.5.

### Added

- `kait-core`: `createAgent { }` DSL with model, system prompt, typed
  tools (`@Serializable` input classes with generated JSON schemas),
  six middleware hooks, and typed per-run context `Agent<C>`.
- `invoke`, structured `invoke<T>` with in-run parse and domain-validation
  repair, and `stream` returning `Flow<AgentEvent>` with token, tool,
  and completion events.
- Production-safe defaults: 120 s run timeout, 3 retries on 429, 5xx,
  and network errors with jittered backoff, `maxSteps = 8`, bounded
  `afterAgent` cleanup.
- Built-in middleware in `kait-core`: retry, model and tool call
  limits, `budgetMiddleware`, and `approvalMiddleware`.
- `kait-middleware`: optional module with input and output
  guardrails, `toolTimeoutMiddleware`, `toolOutputLimitMiddleware`,
  `listenerMiddleware`, and `summarizationMiddleware`, written against
  the public `kait-core` API in the same `dev.ryvn.kait` package.
  `GuardrailTripwireException` and `ToolTimeoutException` stay in
  `kait-core`.
- Write capabilities: `capability<Input>(...)` with `authorization`,
  `idempotencyKey`, optional `Approval.Required` with `approve`, and
  `execute`. Registration fails with KAIT-E203 without authorization,
  KAIT-E204 without an idempotency key, KAIT-E205 without `execute`,
  and KAIT-E206 when approval is required but has no handler. Denials
  surface as `ToolAuthorizationException` (KAIT-E109) and
  `ToolApprovalDeniedException` (KAIT-E110) and never run the tool.
- Unified policy gate: `policy(name) { request, context -> }` on the
  agent builder returns `PolicyDecision.Allow`, `Deny(reason)`, or
  `AwaitApproval(reason)`. Per tool call the gate runs capability
  authorization and approval first, then the declared policies and
  every `approvalMiddleware` in order, deny-overrides, before any
  `wrapToolCall` middleware, so a short-circuiting middleware cannot
  return data for a rejected call. `approvalMiddleware` keeps its
  signature and contributes its decision to the gate instead of
  intercepting. New outcomes `RunOutcome.PolicyRejected` and
  `RunOutcome.AwaitingApproval`; new codes KAIT-E115
  (`PolicyRejectedException`) and KAIT-E116
  (`AwaitingApprovalException`). `ToolAuthorizationException`,
  `ToolDeniedException`, and `GuardrailTripwireException` report
  `PolicyRejected`; `ToolApprovalDeniedException` reports
  `AwaitingApproval`. The manifest lists `policies`.
- Idempotency guarantee: a capability's declared key is computed once
  at the policy gate from the input and per-run context
  (`idempotencyKey { input, context -> ... }`), is the
  `ToolCallRequest.idempotencyKey` middleware sees, and is passed to
  `execute { input, context, key -> ... }`. A blank key fails the call
  with KAIT-E118 and the tool does not run. Core does not dedupe
  execution; the default `runId:callId` key changes on a rerun.
- Model refusals: `ModelResponse.refusal` and `ModelChunk.refusalDelta`
  carry a provider refusal separately from answer text (Chat
  Completions and Responses, streaming and non-streaming). The run
  throws `ModelRefusalException` (KAIT-E117, `RunOutcome.ModelRefusal`,
  text on `refusal`) without structured repair; kait-ktor answers 422
  `model_refusal`. `FakeStep.Reply` takes a `refusal`.
- Tool retry in the tool contract: `ToolRetryPolicy.Never` (default) or
  `ToolRetryPolicy.Transient(maxAttempts, initialBackoff)`, set with
  `retry = ...` on a capability or as a `tool<Input>(...)` argument.
  Retries reuse the same idempotency key; a write capability declaring
  retry without an idempotency key fails registration with KAIT-E209.
- Dynamic system prompt: `systemPrompt { context, state -> }` adds a
  per-request system message after the static `systemPrompt`; it is not
  saved to history and a blank result adds nothing.
- Manifest: each tool lists `retryMaxAttempts` and `gatePolicies`;
  `AgentMiddleware.middlewareName` names middleware entries, DSL hooks
  report their hook name, and repeated names get a `#n` suffix, as do
  approval middleware policies.
- Tool-call outcome: `ToolResult.outcome` and
  `AgentEvent.ToolFinished.outcome` (`ToolCallOutcome.Completed`,
  `Failed`, `Rejected`, `Cancelled`). Every `ToolStarted` gets exactly
  one terminal `ToolFinished`, also when the tool throws under
  `throwOnToolError`, is rejected, or is cancelled. The kait-ktor
  `tool_finished` event carries `outcome`.
- KAIT-E207: a tool or capability input, or a structured output type,
  whose schema root is not a JSON object fails with
  `KaitConfigurationException` naming the fix.
- `StructuredOutputException.kind`, `causeKind`, and `attempts`
  (`StructuredOutputFailure`: `Parse`, `Schema`, `Domain`, `Truncated`,
  `RepairsExhausted`); the message no longer echoes the model reply.
- `CheckpointException.uncertain`: a save failure after tools ran is
  reported as an uncertain outcome that is not safe to rerun blindly.
- Versioned capability manifest: `agent.manifest()` and
  `agent.manifestJson()` describe tools, capabilities, middleware,
  provider kind, and limits for tooling and coding agents.
- Listener failure isolation: a failing `AgentListener` callback no
  longer changes the run by default
  (`onListenerFailure = ListenerFailureBehavior.Continue`, reported to
  `onListenerError`); `THROW` opts in to failing the run. A listener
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
- Runnable examples: Ktor chat, structured output, FakeModel testing,
  and Ktor streaming with production middleware.

### Known limitations

- No RAG, multi-agent, or pause-and-resume human-in-the-loop; tool
  approval is a synchronous decision.
- No structured-output HTTP endpoint in `kait-ktor`.
- Only the in-memory checkpointer ships.

[Unreleased]: https://github.com/ryvn-dev/kait/compare/v0.1.0-alpha.1...HEAD
[0.1.0-alpha.1]: https://github.com/ryvn-dev/kait/releases/tag/v0.1.0-alpha.1
