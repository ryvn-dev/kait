# AGENTS.md — working in the Kait repository

Guidance for coding agents (and humans) contributing to Kait, and
for integrating Kait into another project.

## What Kait is

Build agents that humans and coding agents can reason about. Kait
is a pragmatic, verification-native agent runtime for Kotlin:
ordinary Kotlin on top, and underneath a runtime that keeps
execution predictable, guarantees explicit and correctness
checkable. Verification-native is a design condition, not a claim
of formal verification: nothing is proven, three models of the
design are checked within stated bounds in
`verification/`, and every guarantee names an enforcement boundary
and a verification boundary (for the code: tests).
A lightweight, Kotlin-native toolkit for JVM backends, designed for
developers and coding agents: correctness by construction,
simplicity by default, quiet by default and explicit at risk.
The three philosophies stand: Calm Technology, Agent Experience,
thinking-order writing. Time to
First Correct Agent (requirement to first passing agent, in time
and repair rounds) measures them. TTFC is a hypothesis
being measured, never a comparative claim in public text. Three
levels over one capability set (ready-to-use, composable recipes,
Kotlin primitives); feature maturity is labelled stable or
experimental (`@ExperimentalKaitApi`); recipes and labs are roadmap. Shipped discovery: README examples, this file, llms.txt,
llms-full.txt, experimental manifest. Roadmap only: strategies
beyond the built-in loop, the experimental
`readChildren` of `kait-strategies` and the experimental `turnStep` of a
run scope, recipe registry, coding-agent skills,
capability manifest of absent features, labs — do not generate
code using them. Write tools with required allow checks, standardized KAIT-E*
error codes, and the versioned agent manifest exist.
Positioning is frozen to what is shipped and what is being
measured; do not generate code using unshipped proposals.
Framework independence is experimental, not shipped: it is shown
once by the unpublished `proofs/koog-host` proof, where a Koog
1.4.0 agent runs a capability written on `kait-api` only. Do not
present it as no lock-in; the guarantee table in
`proofs/koog-host/README.md` states what survives, what Koog
replaces, what is lost, and the forced dependency upgrades.
Ordinary Kotlin orchestration, coroutines/Flow, typed tools
and structured output via `@Serializable` data classes, typed
per-run context `Agent<C>`. Pre-release; API may change before 1.0.
See docs/quickstart.md for the first program, docs/guide/ for one page per
task, docs/errors.md for every error code and what to do,
docs/production.md for limits, retries and middleware, docs/threat-model.md for
what Kait does not defend against, docs/architecture.md for the
modules, DESIGN.md for positioning and milestones, llms.txt for a
machine-readable summary.

## Build and test

```bash
./gradlew test
./gradlew build
```

- JDK 17 target, Kotlin 2.5.0, Gradle wrapper pinned in the repo.
- API reference: `./gradlew apiDocs` writes Dokka HTML for the
  published modules to `build/api-docs`; experimental declarations
  show `@ExperimentalKaitApi`. It is not part of `preflight`; each
  published module's javadoc jar holds its own Dokka HTML, which
  `rehearseRelease` checks.
- Documentation site: `./gradlew site` builds `site/home.md`, `docs/` and
  the API reference into `build/site` and checks the links; it needs
  Python 3.11 or newer and is not part of `preflight`. Its menu is the
  list in docs/README.md, so add a new page there. See `site/README.md`.
- `META-INF/kait/<artifactId>.api.txt` in every library jar and sources
  jar is the module's public API as text, generated from the sources at
  build time; `./gradlew checkApiText` (part of `preflight`) checks it,
  and that no two modules' jars share a path under `META-INF/kait/`.
- `examples/live-test` needs a real API key via `OPENAI_API_KEY`
  env; never commit keys, never print them.
- Benchmarks: see `benchmarks/README.md`. Do not publish benchmark
  numbers without maintainer approval and a rerun on a quiet machine.

## Modules

Publication and stability come from `gradle/modules.txt`;
`./gradlew checkModuleManifest` (part of `preflight`) fails when this
list, docs/modules.md, llms.txt or llms-full.txt drift from it.

- `kait`: default artifact, `kait-core` + `kait-middleware` + `kait-openai`, no code.
- `kait-api`: contracts (agent, model, tool, middleware, store and
  error types); `kait-core` brings it in. Providers, middleware and
  stores depend on it alone.
- `kait-core`
- `kait-middleware`
- `kait-openai`
- `kait-ktor`
- `kait-test`
- `kait-mcp`: experimental MCP adapter on the official Kotlin SDK;
  imported tools are read-only only when declared in code, others
  write-gated deny-by-default. Published from 0.3.0-alpha.1, not in
  the default artifact. The SDK is 0.x and brings kotlin-stdlib 2.4, so
  a consumer needs a Kotlin 2.3 compiler.
- `kait-otel`: experimental `openTelemetryListener` (spans) and
  `openTelemetryMetrics` for `listenerMiddleware`; OpenTelemetry API
  only on the main classpath (`checkOpenTelemetryBudget`), never
  content in a span or a metric.
  Published from 0.3.0-alpha.1, not in the default artifact.
- `kait-rag`: experimental retrieval: `searchTools` over a
  `PassageSearch` (ranked and exact search, list, read by id and by
  place), `searchToolsPrompt`, `InMemoryDocumentIndex`, `sources` and
  `citationsWithoutSource`; depends on `kait-api` only
  (`checkRagBudget`). Published from 0.3.0-alpha.1 with its test
  fixtures (`PassageSearchContract`), not in the default artifact.
- `kait-rag-langchain4j`: experimental `LangChain4jDocumentIndex` for
  `kait-rag` over a LangChain4j `EmbeddingStore` and `EmbeddingModel`,
  which the application brings (`checkRagLangChain4jBudget`).
  Published from 0.3.0-alpha.1, not in the default artifact.
- `kait-rag-pdf`: experimental `readPdf` for `kait-rag`: an untrusted
  PDF by page, on Apache PDFBox (`checkRagPdfBudget`). Published from
  0.3.0-alpha.1, not in the default artifact.
- `kait-store-jdbc`: experimental JDBC conversation, execution and
  file stores, SQLite/PostgreSQL, published with the other modules from
  0.2.0-alpha.2, not in the default artifact. JDBC drivers stay the
  application's dependency, never transitive.
- `kait-strategies`: experimental strategies that keep their position
  in the execution store: `readChildren` with `Keep`, built from
  `readStep`; depends on `kait-api` only (`checkStrategiesBudget`).
  Published from 0.3.0-alpha.1, not in the default artifact.
- `kait-tools-code`: experimental read tool `run_python` (`codeTools`,
  `CodeSandbox`), Python in a Docker container through the `docker`
  command; no mount, network or free Docker flag, and every created
  container is checked before it starts; depends on `kait-api` only
  (`checkToolsCodeBudget`). Tests that start containers are skipped
  without Docker: `kait-tools-code/docker-tests.sh`. Published from
  0.3.0-alpha.1, not in the default artifact.
- `kait-tools-files`: experimental tools over the files of one folder
  the application picks (`fileTools`), with writes only behind its
  `allowWrite`; `Folder` is the one place where a path of the model
  becomes a path of the disk, `WriteTarget` the one that changes a
  file, and `editIn` says whether an edit is there already; depends on
  `kait-api` only (`checkToolsFilesBudget`). Published from the release
  after 0.3.0-alpha.1, not in the default artifact.
- `kait-tools-sheets`: experimental tools over an uploaded workbook or
  CSV file (`sheetTools`, `SheetFile`) and its import into SQLite; the
  JDK reads the formats, the driver is compile-only
  (`checkToolsSheetsBudget`). Published from 0.3.0-alpha.1, not in the
  default artifact.
- `kait-tools-sql`: experimental read-only SQL tools (`sqlTools`,
  `ReadOnlyDatabase`), SQLite. The connection enforces read-only, never
  a check of the SQL text; the driver is compile-only
  (`checkToolsSqlBudget`). Published from 0.3.0-alpha.1, not in the
  default artifact.
- `kait-bom`: a `java-platform` that constrains every published module to
  the build's version and names no third-party artifact. No code.
- `examples/*`, `proofs/*`, `preflight/consumer`, `preflight/api-consumer`, `preflight/kotlin-floor`, `preflight/bom-consumer`, `preflight/maven-consumer`, `preflight/maven-project`, `gradle/release-guard`, `gradle/correctness-report`, `gradle/released-version`: not published.

## Module boundaries

- `kait-core` depends only on kotlinx-coroutines,
  kotlinx-serialization and the SLF4J API (no binding; never log
  message text, tool arguments or results, headers or keys). No
  provider types, no HTTP, no reflection.
  Keep it native-image friendly. It keeps only the agent loop and
  its invariants (retry, call limits, budget, write-tool checks
  and restrictions, experimental manifest, errors). Library modules
  use `explicitApi()`; `@ExperimentalKaitApi` opt-in covers the
  runtime seam (`AgentSpec`/`AgentRuntime`/`KaitRuntime`/`AgentCalls`,
  subclassing `Agent`), `maxReasks`/`streamOnlyAcceptedText`/`clock`, re-ask,
  subclassing `KaitRun`, `KaitRun.attributes`/`callModel`, the
  manifest, `invokeStructuredOutput`, `stream(..., runId)`,
  `runScope`/`KaitRunScope` (with `childScope`/`durableStep`/`readStep`/`turnStep`/
  `callAfterApproval`/`withDeadline`/`ApprovalCall`),
  `StructuredOutput`/`StructuredCheck`/`RunBudget`, content parts and
  event envelopes, the ports and gated tools (`ModelPort`/`ToolPort`/
  `ExecutionGuarantees`/`asUnmanagedPort`/`ToolRestriction`/
  `Tool.admit`/`ToolAdmission`/`ManagedTool`/`buildManaged`/
  `requireApproval`/`ToolApproval`/`childAgent`/`Agent.start`/`resume`/`streamTurn`/
  `streamResume`/`Turn`/`TurnEvent`/`TurnOwner`/`PendingApproval`/
  `ApprovalDecision.approve`/`ApprovalDecision.reject`/
  `externalTool`/`externalContentTool`/`addAll`/`ToolContract`), the limits over every run
  (`limitTotal`/`Tool.limits`/`ToolLimit`/`LimitClaim`/`LimitTotal`/
  `Agent.limitClaims`/`budgetMiddleware(maxTokens, key)`/
  `ExecutionStore.limitTotal`/`addToLimitTotal`), stopping a run
  (`stopRun`/`runStop`/`RunStop`/`RunStops`/`StopRequest`/
  `Agent.requestStop`/`Turn.Stopped`), `Description`, `Tool.timeout`, `ToolContent`/`ToolArtifact`/`NextToolCall`,
  `maxToolOutputChars`, `AgentMiddleware.runsAfterAgent`, the conversation/execution stores and
  their types and implementations, the run registry, the Ktor helpers
  (`conversationIdFor`/`writeAgentSse`/`kaitHttpError`/`kaitRuns`/
  `runIdFor`/`kaitTurns`/`turnOwnerFor`/`turnRunIdFor`/`tenantOf`), the MCP adapter,
  `openTelemetryListener`/`openTelemetryMetrics`/`GenAiMetricNames`, `onToolRefused` with
  `ToolRefusedBy`/`ToolRefusalRecord`, the SQL tools, `readChildren`/`Keep`, the file
  stores (`FileContentPart`/`FileStore`/`SavedFile`/`InMemoryFileStore`/
  `JdbcFileStore`/`FileStoreContract`/`FileStoreProvider`/the builder's
  `fileStore` and file limits/`toolFile`/`ToolFiles`/`AgentResult.files`/
  `Agent.openFile`/`deleteUnnamedFiles`), a message with files
  (`UserInput`/`InputFile`/`messageFile`/`MessageFiles`), and the codec of the JDBC
  stores (`StoredContentCodec`/`StoredPlace`). Do not add new public API without explicit visibility and return types.
- A public type that may gain fields is a plain class, not a data
  class: value `equals`, `hashCode` and `toString`, a constructor with
  only the base fields, a `withX(...)` for each of its properties
  (computed properties and the event envelope Kait stamps excepted),
  and no public constructor when only Kait creates it. A class with a
  single property gets no `withX(...)`: construct a new one. `checkDataClasses` (part of
  `preflight`) fails on a public data class missing from
  `gradle/data-classes.txt`.
- `kait-middleware` holds middleware that can be written against
  kait-api's public API (guardrails, tool timeout and output limit,
  listener, summarization). It depends only on `kait-api` and the
  SLF4J API, with no friend module; exceptions stay in `kait-api` because
  `KaitException` is sealed. Package `dev.ryvn.kait.middleware`, never
  `dev.ryvn.kait`: two jars that share a package fail on the Java module path.
- Every published jar pins `Automatic-Module-Name`: `kait` is
  `dev.ryvn.kait`, the others `dev.ryvn.kait.<suffix>` (`kait-api` is
  `dev.ryvn.kait.api`). `preflightModulePath` checks the names.
- Provider specifics (reasoning effort, extra request fields, auth)
  belong in the provider module (`kait-openai`) as typed options or
  `extraBody`; they must not leak into core types.
- New built-in middleware ships as a factory function
  (`retryMiddleware()`, `modelCallLimitMiddleware(n)`, ...) and must
  map to a named production scenario need. Classes may exist as the
  underlying type.
- Defaults are production-safe, visible, and overridable in one
  line (maxSteps, timeout, retries, maxParallelTools). Changing a
  default requires updating the defaults table in
  docs/guide/production.md.

## Style rules

- Commits: atomic (one logical change each), all-English
  Conventional Commits, imperative mood. No AI co-author trailers or
  generated-by markers in commits, code, or docs.
- Code: no comments or minimal comments. Self-explanatory naming;
  only rare why-comments and one-line KDoc on public API. Grep
  comment lines before finishing a change.
- All public-facing text in English.
- README, the pages under docs/, and llms examples are contracts: they
  must compile and run verbatim against the current API. If you
  change the API, update the examples and the example tests in the
  same commit.
- Every ```kotlin and ```java block in README.md, llms.txt, llms-full.txt, site/ and
  the pages under docs/ has a marker on the line above, checked by
  `./gradlew checkDocSnippets` (part of `preflight`):
  `<!-- snippet: <path>#<region>[+<region>] -->` names a compiled file
  under `examples/*/src/*/kotlin`, `proofs/*/src/*/kotlin` or
  `*/src/test/kotlin`, or `java` in place of `kotlin` for Java, and its
  `// region <name>` ... `// endregion` parts (no `#`: the whole file
  without package and imports). The block must equal them, ignoring
  indentation; its `import` and `@file:` lines must be in that file or
  come from its package. `<!-- illustrative: <reason> -->` exempts a
  block. New snippet sources go in `examples/doc-snippets`; every
  region there must be used by a block.
- The pages listed in `FirstScreen.kt` (`gradle/correctness-report`),
  docs/guarantees.md and llms.txt first, state their rules between
  `<!-- first-screen:start -->` and `<!-- first-screen:end -->` within
  their first 1536 bytes, checked by `./gradlew checkFirstScreen`.
  Shorten the block to add a rule; state none more strongly than the
  page does below it.
- The first three KDoc lines of `writeTool`, `durableStep`, `start` and
  `resume` name the unknown outcome and its code, and those of every
  function that declares a write name `verifyWrites`, checked by
  `./gradlew checkWriteAdvice`.
- The turn format, the versions of the JDBC tables, the run record format
  and the manifest version stand on several pages. Change one in the code
  and `./gradlew checkStoredFormats` names the pages to change; a page
  that words one anew needs its phrase in `StoredFormats.kt`.
- `gradle/told-sentences.txt` has a line for each text whose reader acts on
  it: what a model reads from a tool, a limit or a refusal, and what a test
  of `kait-test` prints. After changing such a text run
  `./gradlew updateToldSentences` and commit its line with it: the line
  becomes `not measured`. Write `measured` by hand, and only when a test
  here plays recorded answers to exactly that text; it does not say that
  the text is good. A text that reaches a model or a report from a new
  place needs that place in `ToldPlaces.kt` (`./gradlew checkToldSentences`).
- A test marked `@Ignore` needs its entry under "Disabled tests" in
  docs/coverage-ledger.md: its file, its name and what is missing.
  Remove the entry with the annotation (`./gradlew checkDisabledTests`).
- Error messages must name the fix (what is wrong, what to pass
  instead), so a developer or coding agent can self-correct.
  Every KaitException carries a stable code (E1xx runtime, E2xx
  config/registration, E3xx provider); new exceptions get the
  next code in their band, a DESIGN.md table row, and an entry in
  docs/errors.md with the same text and what to do (`DocsPagesTest`
  compares them).

## Integrating Kait into a user project

- One agent instance is shareable across requests. Per-request data
  (user, tenant, request id) goes through typed context:
  `createAgent<RequestContext> { ... }` and
  `agent.invoke(message, context, conversationId)`. Never close over
  request state in tools or hooks.
- Conversation history: pass a `conversationId` only with a `Checkpointer` (otherwise KAIT-E210 before any model call)
  (`InMemoryCheckpointer` for v0.1, bounded by `maxMessages` and
  LRU `maxConversations`). Context is never stored in history. Your
  own `Checkpointer` must declare `versioning`: forward it from a
  checkpointer you wrap, or `CheckpointVersioning.LastWriterWins`
  only where a lost concurrent turn is acceptable.
- Structured output: `@Serializable` data class +
  `agent.invoke<MyType>(prompt)`. Parse repair happens inside the
  same run (`structuredRepairAttempts`, default 1; `cleanupTimeout` bounds
  afterAgent cleanup, default 10 s): tools never
  re-execute, the repair turn offers no tools, and the bad reply
  plus correction turn are stripped from saved history.
- Ktor: `install(Kait) { agent = ...; principalId = { call -> ... } }`
  + `kaitAgent("/chat")` inside `authenticate { ... }` gives JSON and
  SSE chat routes. History is namespaced under the authenticated
  principal; the client `conversationId` is never identity. Typed
  context via `agentWithContext(agent) { call -> ... }` or route
  overloads. SSE tool events hide arguments/results by default
  (exposeToolPayloads = true opts in); own routes can use the
  public helpers conversationIdFor / writeAgentSse / kaitHttpError.
  Heartbeat comments and a terminal structured
  `error` event; disconnect cancels the run. The experimental
  `kaitStructuredOutput(agent, output, path = "/structured-output")`
  answers one typed value over HTTP; the server fixes its type.
- Streaming: collect `agent.stream(...)`; cancelling collection
  (client disconnect) cancels the model call and asks running tools
  to stop; a blocking handler, or a request already sent, can still
  take effect.
  `afterAgent` hooks still run for cleanup — keep them fast.
  Provider failure throws a typed `KaitException` from the flow,
  including mid-stream and on a stream cut before its terminal
  marker; `AgentEvent.Completed` means success and may carry
  `finishReason = Length` (truncated — check it). Retries never
  replay a streaming call after its first chunk. Collector
  exceptions propagate as-is, never relabelled or retried. Tool
  errors arrive as `ToolFinished(isError = true)` events.
- Production middleware (`budgetMiddleware` is in kait-core; the
  rest need `kait-middleware`): `budgetMiddleware` (soft ceiling:
  calls in flight when it is crossed complete, so the overshoot is
  bounded by the calls in flight, one call when they are sequential;
  with a `key` it counts tokens over every run that gives the same key),
  `inputGuardrailMiddleware` /
  `outputGuardrailMiddleware` (under `stream()` the output check
  fires after tokens were delivered), `toolTimeoutMiddleware`,
  `toolOutputLimitMiddleware` (both act at the tool boundary; an agent
  cuts at `maxToolOutputChars`, 80,000 by default, without it),
  the experimental `toolSearchMiddleware { addAll(tools) }` (the model
  finds those tools with `search_tools` instead of reading all of them
  in every call; docs/guide/tool-search.md),
  the experimental `oldToolResultsMiddleware(keepExchanges) { readTool... }`
  (one line in place of those tools' older results, in the request only;
  a write tool is refused; docs/guide/old-tool-results.md),
  `listenerMiddleware(AgentListener)` (observes only), and
  `summarizationMiddleware(model, triggerTokens)` (explicit model;
  no second compaction in a run while still over the trigger; its
  request goes through `KaitRun.callModel`, so the run's usage,
  budget, `maxProviderAttempts`, `modelCallTimeout` and `maxRetries`
  apply). One instance is safe to share; keep per-run state in `KaitRun`.
- A model call made by middleware or a tool during a run goes through
  `currentCoroutineContext()[KaitRun]!!.callModel(request)` (experimental),
  any model instance: usage, budget, provider attempts, `modelCallTimeout`
  and `maxRetries` count; `wrapModelCall` middleware does not run on it.
  A direct `ChatModel.complete` call is not metered. After the run ends
  it fails with KAIT-E125.
- Hook state is honored: `afterModel` rewrites control result text
  and tool dispatch (removed tool calls do not run);
  `afterAgent` replacements reach the returned text and `Completed`
  only; history is committed before the hooks and is not rewritten by them. `reask(feedback)` inside `afterModel` rejects
  the answer and asks again (bound `maxReasks`, default 2;
  `AnswerRejectedException` KAIT-E121); rejected answers are not
  returned, saved, or executed. On streams it needs
  `streamOnlyAcceptedText = true`, else KAIT-E122; with it, text
  is sent only after `afterModel` accepts it. An `afterAgent`
  rewrite is never streamed; redact in `afterModel`.
- Provider API mode: `openAi(...)` defaults to Chat Completions
  (compatible endpoints); `api = OpenAiApi.Responses` selects the
  Responses API for keys that grant only that endpoint. A 401
  "Missing scopes" error names the endpoint and the mode switch.
- Correctness contracts: malformed tool-argument JSON never
  executes the tool (model gets error feedback); structured
  `invoke<T>` throws `StructuredOutputException` on truncation;
  same-`conversationId` runs serialize per agent instance; a
  checkpointer save failure throws `CheckpointException` with the
  answer in `exception.result`.
- Tools that modify external state must use
  `writeTool<Input>(name, description, allow = { input, context ->
  ToolDecision.Allow | ToolDecision.Deny(reason) }, idempotencyKey =
  { input, context -> key }) { input, context, key -> ... }`; `allow`
  is required and may suspend, and so is `idempotencyKey`: a key
  derived from the call, or the overload with
  `repeat = WriteRepeat.NewWrite` only where a repeated call is harmless. The handler always receives the key; pass it to
  the system the tool writes to. In a
  store-backed run scope, a `WriteRepeat.NewWrite` write outside
  `durableStep` is refused before it runs (KAIT-E218). To see what a
  stored turn or run did and what to do next, read
  `store.runRecord(runId)` before you resume or reconcile it
  (docs/durable-steps.md). Read-only tools use
  `readTool<Input>(...)`; there is no bare `tool`. Agent-wide rules
  use `restrictTools(name) { request, context -> ToolDecision }`.
  Denials are `ToolDeniedException` (KAIT-E114,
  `RunOutcome.Rejected`) and never execute. Never put authorization
  checks only in the system prompt.
- `agent.manifestJson()` exposes the versioned agent manifest for tooling and coding agents.
- Tests: use `FakeModel` from `kait-test`; no network or API key
  needed. Script replies, tool calls, chunks, and errors.
- Reliability defaults are already on (timeout 120 s for the whole
  invoke including structured repair, surfacing as
  `KaitTimeoutException`; optional `modelCallTimeout` bounds each
  provider attempt (`exception.perModelCall`), at most
  `maxRetries + 1` attempts per round; 3 retries on 408/409/429/5xx/network with
  jittered backoff; maxSteps 8 rounds). The default provider HTTP
  client has no request timeout, only a 10 s connect limit and a
  10 min limit on a silent connection, so the invoke timeout
  governs. Override in the builder only with a reason.
- Honest limits to tell users: alpha API (0.3.0-alpha.1 on Maven Central), no RAG beyond the experimental `kait-rag` (no embeddings and no vector store of its own; the experimental `kait-rag-langchain4j` searches a LangChain4j store), no multi-agent beyond the experimental `childAgent` and the experimental `readChildren` of `kait-strategies`, whose branches only read, no
  human-in-the-loop pause and resume in `invoke`/`stream` (asking a person inside `allow` is bounded by the run timeout; the experimental `start`/`resume` pause a turn for a write tool declared with `requireApproval`, and a store-backed run scope can wait with the experimental `callAfterApproval`), and the experimental `kaitStructuredOutput` route does not stream or pause.
