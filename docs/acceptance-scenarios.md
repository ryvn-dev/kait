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
| 1 | A strategy written as plain Kotlin that calls the model and tools directly stays under the run's budget, tool gate, deadline and trace. | `ManagedStrategyOperationsTest` (kait-core) | Disabled: there is no managed run scope for direct model and tool calls. A current-behaviour test shows a direct model call is not charged to `withBudget`. |
| 2 | Two frontends watching the same run never cause a second booking. | `RunObservationTest` (kait-ktor) | Disabled: a run cannot be started once and then watched by its id. A current-behaviour test shows that a second stream request runs the turn again, and only the caller's idempotency key prevents the second booking. |
| 3 | Cancelling a parent cancels a child run the caller owns; a child run the runtime owns follows its stated ownership policy. | `ChildRunCancellationTest` (kait-core) | Caller-owned child passes. Runtime-owned child is disabled: child runs and ownership policies do not exist. |
| 4 | A failing parallel read does not affect the other reads; a write cancelled by a failing sibling is not treated as rolled back. | `ParallelToolEffectsTest` (kait-core) | Read isolation passes, and a started write cancelled by a sibling failure is reported as `Unknown`, not `Cancelled`. Disabled: writes in one step still run in parallel. |
| 5 | When the model invents a new request id while retrying the same booking, the runtime does not treat the retry as a safe new booking. | `RetriedBookingIntentTest` (kait-core) | Passes: the idempotency key comes from the caller's confirmed intent. |
| 6 | When an external write succeeds but its response times out, the outcome stays unknown and is not retried automatically without reconciliation. | `UnknownWriteOutcomeTest` (kait-core) | Disabled: a response timeout raised inside the tool is reported as `Failed`, and a transient retry policy sends the write again; only Kait's own tool timeout and `UnknownToolOutcomeException` give `Unknown`. |
| 7 | An MCP tool whose server marks it `readOnlyHint` still cannot run when application policy denies it. | `McpReadOnlyClaimTest` (kait-mcp) | Passes. |
| 8 | When two agents change the same conversation version, the conflict is reported and no run with side effects is repeated. | `ConversationVersionConflictTest` (kait-core) | Partly enabled: with the experimental versioned store behind the checkpointer the stale save fails and neither run repeats. Still disabled for the default checkpointer, which has no versions; a current-behaviour test records the lost turn. |
| 9 | A durable run restarted while waiting for approval resumes from the same snapshot; an expired quote needs a new approval. | `PendingApprovalResumeTest` (kait-core) | Disabled: durable runs, persisted approvals and resume do not exist. |
| 10 | When authority is revoked before a run resumes, new sensitive tool calls cannot use the old authority. | `RevokedAuthorityTest` (kait-core) | Passes for calls the caller makes in later turns, because the allow check runs on every call. Resume is disabled: there is no durable resume or execution authority yet. |
| 11 | If the required history commit fails, the frontend is never told first that the run completed durably. | `CompletionAfterCommitTest` (kait-ktor) | The SSE and JSON routes pass: there is no `completed` event and no 200 response. Disabled: when a run-end hook rewrites history, hooks are told `Completed` before the commit after them, which can still fail. |
| 12 | A third-party strategy or MCP adapter uses only the public API: no friend module, no reflection, no core internals. | `ThirdPartyExtensionTest` (`preflight/consumer`) | The strategy part passes against the published jars. The adapter part is disabled: no public factory accepts an external JSON schema, and kait-mcp still compiles as a friend module of kait-core. |

Run the module tests with `./gradlew test`. `./gradlew preflight` runs scenario 12 against
the published artifacts.
