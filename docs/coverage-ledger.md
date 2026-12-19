# Coverage ledger

What the test suite proves, section by section, and what it does not.
Counts are `@Test` annotations in the tree; a disabled (`@Ignore`) or
assumption-skipped test counts in its section and is called out under
known gaps. Update this page in the same commit that adds or removes a
test file, so the ledger never claims coverage the tree does not have.

## Sections

| Section | Area | Where | Tests |
|---|---|---|---:|
| A | Contracts: errors, content parts, canonical hash, approvals, budget values, token estimate | `kait-api/src/test` | 54 |
| B | Agent loop and runtime: invoke/stream, retries, limits, hooks, reask, structured output, strategies | `kait-core/src/test` (loop, runtime, strategy files) | — |
| C | Tools and the gate: read/write tools, `allow`, restrictions, idempotency, parallel effects, unknown outcomes | `kait-core/src/test` (tool, gate, outcome files) | — |
| D | Stores and durability: checkpointer, conversation and execution stores, durable steps, version conflicts | `kait-core/src/test`, `kait-store-jdbc/src/test` | — |
| E | Middleware: guardrails, listener, summarization, tool timeout and output limit, budget | `kait-middleware/src/test`, budget files in `kait-core` | 101 |
| F | Provider wire: Chat Completions and Responses shapes, streaming, error mapping and privacy | `kait-openai/src/test` | 67 |
| G | Ktor routes: JSON and SSE, principal namespacing, error table, DTO defaults, run observation | `kait-ktor/src/test` | 71 |
| H | MCP import and export: gate, schema survival, pagination, removal, error results | `kait-mcp/src/test` | 42 |
| I | Test kit: `FakeModel` scripting, requests, refusals; execution-store contract | `kait-test/src/test` | 52 |
| J | Examples, doc snippets and preflight consumers | `examples/*/src/test`, `preflight/*/src/test` | 74 |

Sections B, C and D share `kait-core/src/test` (463 tests)
and are split by file name rather than by module; `kait-store-jdbc`
adds 36 tests, of which the PostgreSQL ones only run when
`KAIT_TEST_POSTGRES_URL` is set. The whole tree outside `proofs/` holds 960 `@Test`
annotations. Acceptance scenarios have their own ledger in
[acceptance-scenarios.md](acceptance-scenarios.md); this page is about
behaviour coverage, not scenario closure.

## What is proved where

- A: every `KaitException` carries a stable code in its band and its
  message starts with that code once; unknown content parts round-trip
  and malformed envelopes fail loudly; the canonical argument hash is
  key-order independent; an approval permits only its exact binding
  (run, step, tool, hash, principal, tenant, domain version) before
  expiry; `withBudget` and `TokenPricing` reject invalid limits.
- B: the loop bounds steps, provider attempts, retries and timeouts;
  hooks and `reask` cannot resurrect rejected text into history;
  structured repair never re-executes tools; cancelling a stream
  cancels the model call and running tools.
- C: denials never execute; malformed tool arguments never execute;
  writes run serially unless declared parallel; a started write whose
  outcome is unknown is reported as unknown, never as rolled back;
  builder and restriction names are validated at build time. Every
  tool port keys a write by the caller's run id, step and index, and
  reports a write that crashed, timed out or was cancelled as unknown.
- D: a stale conversation save fails with KAIT-E124 and the turn is
  not re-run; a started durable step reads as unknown and is never
  started again; execution-store changes are compare-and-set on the
  run version; tenant context alone does not namespace history —
  namespaced conversation ids do (see
  [production.md](production.md)).
- E: guardrails trip before any model call on input and never leak
  the checked text; listener failures do not change the run unless
  mandatory; summarization keeps tool pairs together; middleware
  model calls are metered like loop calls.
- F: request shapes for both API modes; mid-stream failure throws a
  typed provider error; error bodies are redacted and bounded.
- G: the same client conversation id is isolated per authenticated
  principal, and the anonymous namespace cannot collide with a
  principal; the documented error table matches the route mapping.
- H: a server's `readOnlyHint` never makes a tool read-only;
  undeclared imported tools are write-gated and deny by default;
  nested schemas survive import and export; a tool removed on the
  server fails closed.
- I: `FakeModel` consumes its script in order, records requests, and
  fails loudly when exhausted.
- J: README and production examples compile and run verbatim; a
  third-party strategy and a toy runtime build against `kait-api`
  alone in preflight.

## Known gaps

Behaviour the suite records as `current behaviour - ...` instead of
asserting as intended. Each one needs a maintainer decision before it
becomes a fix; the test flips when the behaviour changes.

- Invalid MCP tool names: a remote name with spaces or punctuation
  imports and is offered to the model, which providers may reject.
  Only blank and duplicate names fail at import. Recorded in
  `McpImportEdgeTest`.
- Canonical hash number spelling: `1` and `1.0` (and `12.5` /
  `12.50`) hash differently, so an approval bound to one spelling
  does not permit the other. This is documented on
  `canonicalArgumentsHash` today; whether semantically equal numbers
  should hash alike is a decision, because changing it changes every
  stored hash. Recorded in `ApprovalAndBudgetContractTest`.
- Tenant isolation is the application's: context, principal and
  approval bindings carry the tenant, but nothing namespaces history,
  run ids or idempotency keys automatically. See the tenant note in
  [production.md](production.md).
- Disabled acceptance tests: managed child runs, observing a run
  by id, and run-end hooks told `Completed` before the history commit. See
  [acceptance-scenarios.md](acceptance-scenarios.md).
- RetryMiddleware backoff validation: negative `initialBackoff` or
  `maxBackoff` is not rejected at construction
  (`kait-core/src/main/kotlin/dev/ryvn/kait/core/BuiltInMiddleware.kt`,
  init validates only `maxRetries` and `maxRetryAfter`); a negative
  cap reaches `Random.nextLong` in `backoff()`. Decided behaviour
  (negative or zero backoff rejected at construction) is pinned by
  the `@Ignore`d test in `RetryMiddlewareValidationTest`; the fix is
  two `require`s in `RetryMiddleware.init`.
- PostgreSQL store contracts are assumption-skipped without
  `KAIT_TEST_POSTGRES_URL`; the release gate runs them in Docker
  (RELEASING.md), so a green local run does not prove them.
