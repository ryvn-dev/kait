# Acceptance scenarios

These twelve scenarios are the target for Kait's runtime work. Each one has a test
class, so a scenario counts as closed only when its test runs and passes.

A test that describes behaviour Kait does not have yet is disabled with a one-sentence
reason. If today's API can express it, the test asserts the intended behaviour and fails
when enabled. If the API it needs does not exist yet, the test body lists the steps
(Given, When, Then) and stops with an explicit failure where the missing call goes. A test
named `current behaviour - ...` records what happens today, so the change shows up when the
runtime work lands. `reliabilityTable` lists disabled tests under "Known gaps"; neither they
nor the current-behaviour tests count toward a scenario.

| # | Scenario | Test class | State today |
|---|---|---|---|
| 1 | A strategy written as plain Kotlin that calls the model and tools directly stays under the run's budget, tool gate, deadline and trace. | `ManagedStrategyOperationsTest` (kait-core) | Passes with the experimental managed run scope. A current-behaviour test shows a direct unmanaged model call is not charged to `withBudget`. The scope runs the gate, the wrap hooks and the budget checks, but no `beforeAgent`, `beforeModel`, `afterModel` or `afterAgent` hook: the input guardrail and summarization are off, a listener sees no run start or end, and the model port emits no events and does not stream. |
| 2 | Two frontends watching the same run never cause a second booking. | `RunObservationTest` (kait-ktor) | Passes with the experimental in-process `RunRegistry` and `kaitRuns` routes: two SSE observers, one of which disconnects and resumes with `Last-Event-ID`, see the same events, and the model runs once per step and the booking once. Outside one registry, Kait does not stop a second booking: a current-behaviour test shows that a second request on the chat stream route runs the turn again and calls the tool a second time with the same idempotency key. The same holds across processes and restarts; only a booking system that drops a repeated key books once. |
| 3 | Cancelling a parent cancels a child run the caller owns; a child run the runtime owns follows its stated ownership policy. | `ChildRunCancellationTest` (kait-core) | Caller-owned child passes. Runtime-owned child is disabled: child runs and ownership policies do not exist. |
| 4 | A failing parallel read does not affect the other reads; a write cancelled by a failing sibling is not treated as rolled back. | `ParallelToolEffectsTest` (kait-core) | Passes: read isolation, serial writes by default, and a started write cancelled by a sibling failure is reported as unknown. |
| 5 | When the model invents a new request id while retrying the same booking, the retry carries the same idempotency key as the first booking. | `RetriedBookingIntentTest` (kait-core) | Passes: the idempotency key comes from the caller's confirmed intent, so both calls carry it. Kait still calls the tool twice; the test's booking system drops the repeat. |
| 6 | When an external write succeeds but its response times out, the outcome stays unknown and is not retried automatically without reconciliation. | `UnknownWriteOutcomeTest` (kait-core) | Half met. The outcome is `Unknown`, and without a retry policy the write runs once. With `ToolRetryPolicy.Transient` it is sent again with the same key, up to `maxAttempts`, before any reconciliation: the test counts 3 landed writes and asserts that. |
| 7 | An MCP tool whose server marks it `readOnlyHint` still cannot run when application policy denies it. | `McpReadOnlyClaimTest` (kait-mcp) | Passes. |
| 8 | When two agents change the same conversation version, the conflict is reported and no run with side effects is repeated. | `ConversationVersionConflictTest` (kait-core) | Passes: the agent holds the loaded version and saves once against it, for the versioned store and the default in-memory checkpointer alike; the stale save fails with typed KAIT-E124 and neither run repeats. Both runs' tools already ran before the conflict. |
| 9 | A durable run restarted while waiting for approval resumes from the same snapshot; an expired quote needs a new approval. | `PendingApprovalResumeTest` (kait-core) | Passes with the experimental `callAfterApproval` on a store-backed run scope: a new agent resumes by run id without re-running completed steps, books once after approval, and an expired or changed quote asks for a new approval. `ApprovalCallTest` covers denial, crashes and racing resumers; `SqliteApprovalResumeTest` and `PostgresApprovalResumeTest` (kait-store-jdbc) resume from a separate data source and store in the same JVM. `TwoProcessTest` (kait-store-jdbc) restarts and races durable steps in real second JVMs; a plain tool call in a run scope is not recorded and runs again there. |
| 10 | When authority is revoked before a run resumes, new sensitive tool calls cannot use the old authority. | `RevokedAuthorityTest` (kait-core) | Passes: the tool's allow check and the agent's restrictions run again with the resuming process's context before an approved call, so revoked authority blocks it; no token is stored in the run. |
| 11 | If the required history commit fails, the frontend is never told first that the run completed durably. | `CompletionAfterCommitTest` (kait-ktor) | Passes: there is no `completed` event and no 200 response, and run-end hooks see `RunEnd.Failed`, because history is committed before they run. |
| 12 | A third-party strategy or MCP adapter uses only the public API: no friend module, no reflection, no core internals. | `ThirdPartyExtensionTest` (`preflight/consumer`) | Passes: the experimental external-tool factory accepts an external JSON schema, and kait-mcp compiles against `kait-api` alone, without friend access to kait-core. |

Run the module tests with `./gradlew test`. `./gradlew preflight` runs scenario 12 against
the published artifacts.
