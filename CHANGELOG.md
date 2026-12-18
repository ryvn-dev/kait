# Changelog

All notable changes to Kait are recorded here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/). Kait is
pre-release: the API may change in any 0.x version.

## [Unreleased]

## [0.1.0-alpha.1]

First public alpha. Artifacts: `io.github.ryvn-dev:kait-core`,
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
- Versioned capability manifest: `agent.manifest()` and
  `agent.manifestJson()` describe tools, capabilities, middleware,
  provider kind, and limits for tooling and coding agents.
- Listener failure isolation: a failing `AgentListener` callback no
  longer changes the run by default
  (`onListenerFailure = ListenerFailureBehavior.CONTINUE`, reported to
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
  in error messages.
- `kait-ktor`: `install(Kait)` plugin with JSON and SSE chat routes,
  heartbeat comments, a terminal structured `error` event, disconnect
  cancellation, and history namespaced under the authenticated
  principal.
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
