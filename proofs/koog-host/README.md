# Proof: a Koog app uses a Kait capability

Experimental proof. Not published, not part of the artifact list, no
compatibility promise.

Question: can an existing JetBrains Koog 1.4.0 application call a
capability written against `kait-api` alone, with Koog owning the run
and no Kait runtime on the classpath?

Answer: yes. A Koog `AIAgent` with its own strategy graph runs the
capability from a graph node and from a Koog tool, reaches the model
through its own executor, and offers the capability's Kait write tools
to its LLM as Koog tools. The allow check, idempotency keys, typed
context, cancellation and unknown-outcome reporting survive. Restrictions,
middleware, Kait events, the run deadline, operation-id reuse detection,
tool retries and refusals are lost; budgets, attempt caps and model
retries survive only in part. The table below says which, and names
the test behind each row.

## Layout

| Path | What | May depend on |
| --- | --- | --- |
| `capability/` | The Kait capability: `planTrip(model, tools, request)` and `tripTools(bookings)` (`book_flight`, a `writeTool` with an allow check and a declared idempotency key) | `kait-api` only. Its build fails on any other project or any non-Kotlin module. |
| `src/main` | The Koog app: `TripDesk`, `KaitKoogTool`, `CapabilityPorts.kt` | Koog, `kait-api`, the capability and `proofs/koog-bridge`. Its build fails on `kait`, `kait-core` or any published Kait module but `kait-api`. |

The app reuses the bridge's `KoogModelPort`, `koogToolPort` and
`KoogSchemas` (made public for this proof).

## The app

`TripDesk.agent(executor, model)` returns a Koog `GraphAIAgent<String, String>`
built with `AIAgent(promptExecutor, AIAgentConfig, strategy, toolRegistry)`.
Koog owns the run: `agent.run(request)` is the only entry point the tests use.

Strategy `trip-desk`:

```text
nodeStart -> kait-plan -> nodeLLMRequest -> nodeExecuteTools <-> nodeLLMSendToolResults -> nodeFinish
                          (plan as user text)  (tool calls)                                (text reply)
```

- `kait-plan` is a Koog node (`node<String, TripPlan>`) that calls
  `planTrip`. Its `TripPlan` goes to Koog's LLM as `Travel desk plan: <answer>`.
- The Koog tool registry holds `book_flight`, the capability's Kait
  `writeTool` wrapped by `KaitKoogTool`, and `plan_trip`, an
  `AgentContextAwareTool` that also calls `planTrip`.
- Inside `planTrip` the ports are built from the running agent:
  - model: `KoogModelPort` over `llm.promptExecutor`, the agent's own
    `ContextualPromptExecutor`, so Koog features see these calls, wrapped
    in `BudgetedModelPort` so enclosing `withBudget` scopes are charged;
  - tools: `koogToolPort` over the app's Koog-native tools, `weather`
    (a `SimpleTool`, read) and `hold_seat` (a `ToolBase`, write, with
    an allow check and the key `hold:<traveler>:<flight>`). They are
    not in Koog's registry, so Koog's LLM cannot bypass the Kait gate.
- At the node boundary `koogFailures` rethrows the Koog exception that
  a Kait `ProviderException` or `RateLimitException` wraps, so the Koog
  caller sees Koog's own type.

## Guarantees on a Koog host

| Kait guarantee | On Koog 1.4.0 | Koog feature | Test |
| --- | --- | --- | --- |
| Allow check | Survives, both ways. A Kait tool offered to Koog runs `Tool.admit` first; a denial throws `ToolDeniedException`, which Koog turns into a failed tool result the LLM reads and an `onToolCallFailed` event. A Koog tool the capability calls is admitted by `koogToolPort` before Koog sees it. | `ToolResultKind.Failure`, `EventHandler.onToolCallFailed` | `TripDeskTest.aDeniedKaitWriteNeverRunsAndKoogSeesTheDenial`; bridge `KoogToolPortTest.aDeniedWriteNeverReachesTheKoogTool` |
| Restrictions | Lost. `restrictTools` rules run only in Kait's runtime. Koog's `ToolSelectionStrategy` only narrows which tools the LLM is offered; it vetoes no call. | none | `GuaranteesTest.theCapabilityPortsDeclareOnlyWhatTheHostEnforces` |
| Middleware hooks | Lost. No `wrapModelCall` or `wrapToolCall` runs. Replaced in part by Koog's agent pipeline: the capability's model calls go through the agent's executor, so Koog features see them; its tool calls do not reach Koog's pipeline. | `EventHandler` / agent features (`onLLMCallStarting`, `onLLMCallCompleted`) | `TripDeskTest.koogEventsSeeTheCapabilitysModelCallsButNotItsToolCalls` |
| Budget | Survives in part. `withBudget` around `agent.run` stops the capability, because `BudgetedModelPort` calls `RunBudget.check` and `charge`. Koog's own LLM calls are not charged. `budgetMiddleware` is lost. Koog has no token or cost budget. | none (only `maxAgentIterations`, a node count) | `GuaranteesTest.withBudgetStopsTheCapabilityThroughTheKoogRun`, `GuaranteesTest.withBudgetDoesNotChargeKoogsOwnModelCalls` |
| Deadline | Lost. Koog 1.4.0's agents-core has no run, node or model-call timeout; its clients have a per-HTTP-request `ConnectionTimeoutConfig`, not exercised here. A caller's `withTimeout` around `agent.run` cancels the capability, because Koog runs the graph in the caller's coroutine. | `ConnectionTimeoutConfig` (per HTTP request only) | `GuaranteesTest.koogHasNoRunTimeoutSoACallerWithTimeoutCancelsTheCapability` |
| Attempt cap | Replaced. Koog's `RetryingLLMClient` stops at `RetryConfig.maxAttempts` and rethrows Koog's exception. Koog's run limit is `maxAgentIterations`, which counts node runs. | `RetryingLLMClient`, `AIAgentConfig.maxAgentIterations` | `GuaranteesTest.koogsRetryingClientStopsAtItsAttemptCapWithKoogsException`, `GuaranteesTest.maxAgentIterationsIsKoogsOnlyRunLimitAndCountsNodesNotTokens` |
| Retries | Model calls: replaced by `RetryingLLMClient`, which matches the exception message against status and keyword patterns, not Kait's status-based rule. Tool calls: lost; a Kait tool's `ToolRetryPolicy` is not honoured and Koog has no tool retry. | `RetryingLLMClient` | `GuaranteesTest.koogsRetryingClientRetriesTheCapabilitysModelCall`, `GuaranteesTest.aKaitToolRetryPolicyIsNotHonouredWhenKoogRunsTheTool` |
| Events and streaming | Lost. No Kait `AgentEvent` is emitted. Koog's events replace them for model calls and for Koog's own tool loop, not for the capability's tool calls. Nothing streams: the capability calls only `complete`, and `BudgetedModelPort` keeps `ModelPort`'s default `stream`, which makes one budgeted `complete` call. | `EventHandler` | `TripDeskTest.koogEventsSeeTheCapabilitysModelCallsButNotItsToolCalls` |
| Operation-id reuse detection | Lost. `koogToolPort` keeps no record, so one step and index naming a different call runs instead of failing with KAIT-E215. Koog passes no tool call id to tools, so a Kait tool declared with `WriteRepeat.NewWrite` gets a random key per call: no replay identity. | none | `GuaranteesTest.theToolPortRepeatsAnOperationIdForADifferentCallWithoutNoticing` |
| Unknown-outcome reporting | Survives. A Koog write the capability started and that is cancelled with the Koog run goes to the caller's `InterruptedWriteRecorder` as `Unknown`. A crashed Kait write run by Koog throws `UnknownToolOutcomeException` with its declared key, visible in `onToolCallFailed`. Not covered: a Kait write cancelled while Koog runs it is not recorded. | `EventHandler.onToolCallFailed` | `TripDeskTest.cancellingTheKoogRunCancelsTheCapabilityAndRecordsItsStartedWrite`, `TripDeskTest.aCrashedKaitWriteReachesKoogAsAnUnknownOutcomeUnderItsKey` |
| Typed context | Survives, supplied by the adapter: `koogToolPort(traveler, ...)` and `KaitKoogTool(tool) { agentContext -> traveler }`. Koog's agent storage is not read automatically. | `AIAgentContext` via `AgentContextAwareTool` metadata | `TripDeskTest.aKaitWriteRunsWithItsDeclaredIdempotencyKey`, `TripDeskTest.aDeniedKaitWriteNeverRunsAndKoogSeesTheDenial` |
| Refusal mapping | Lost. Koog 1.4.0's assistant message has no refusal field, so `ModelResponse.refusal` is always null and a filtered reply reaches the capability, and the Koog output, as answer text. | none | `GuaranteesTest.aRefusalCannotReachTheCapabilityBecauseKoogRepliesCarryNone` |

Also shown by tests through `agent.run`: the capability's answer reaches the
Koog output (`theCapabilityAnswerReachesTheKoogOutput`), it also runs
from a Koog tool (`theCapabilityAlsoRunsFromAKoogToolInsideKoogsToolLoop`),
a Koog tool failure inside it is a Kait `Failed` result and the run goes
on (`aKoogToolFailureInsideTheCapabilityIsAKaitToolFailureNotACrash`),
and a Koog `LLMClientException` reaches the Koog caller as that type
(`aKoogExceptionFromTheCapabilityReachesTheKoogCallerAsItsOwnType`).

## Classpath

`./gradlew :proofs:koog-host:printRuntimeClasspath` prints every
component of the app's resolved runtime classpath; `check` runs it.
`GuaranteesTest.theDefaultKaitRuntimeIsNotOnTheKoogAppsClasspath`
asserts `KaitRuntime`, `createAgent`, `LoopAgent` and
`InMemoryCheckpointer` cannot be loaded.

## Dependencies

Measured against the published artifact, not the project:
`dependencyFacts` publishes `kait-api` to `build/preflight-repo`, then
resolves a bare Koog app (`ai.koog:agents-core:1.4.0`, Java 17 runtime)
with and without `io.github.ryvn-dev:kait-api:0.2.0-alpha.2`. The result
is checked in as [`dependency-facts.txt`](dependency-facts.txt);
`check` fails when it drifts.

| Module | Koog 1.4.0 alone | With `kait-api` | Why |
| --- | --- | --- | --- |
| `kotlin-stdlib` | 2.3.10 | 2.3.20 | `kait-api` declares 2.2.0, but its `kotlinx-serialization` 1.11.0 requires 2.3.20. |
| `kotlinx-coroutines-core` | 1.10.2 | 1.11.0 | Declared by `kait-api`. |
| `kotlinx-serialization-json` | 1.10.0 | 1.11.0 | Declared by `kait-api`. |

Every other coroutines and serialization module (`-bom`, `-jvm`,
`-jdk9`, `-reactive`, `-slf4j`, `-json-io`) moves with them. The only
module `kait-api` adds is itself. A Koog app that must stay on
serialization 1.10.0 or coroutines 1.10.2 cannot take `kait-api`
0.2.0-alpha.2.

This proof sits on `project(":kait-api")` because it must test the
working tree in the same build; Gradle resolves it to this repo's Kotlin
2.5.0 standard library (the plugin's own), coroutines 1.11.0 and
serialization 1.11.0. `printRuntimeClasspath` lists the rest, including
Koog's Ktor 3.3.3 client stack, Jackson 2.21 and `kotlin-reflect` 2.3.10.

## What a Koog developer writes

Non-blank code lines, without imports and KDoc:

| Code | Lines | Should be library code? |
| --- | --- | --- |
| `KaitKoogTool` (a Kait tool as a Koog tool) | 31 | Yes. Every Koog host needs it. |
| `BudgetedModelPort` | 8 | Yes, as part of the Koog model port: honouring `withBudget` is not app logic. |
| `capabilityModel` (the agent's executor as a port) | 3 | Yes: a `KoogModelPort` factory taking the agent context. |
| `koogFailures` (Koog exception back to the Koog caller) | 7 | Yes, as an option of the same adapter. |
| `capabilityTools` (allow checks and keys for Koog tools) | 15 | No: these are the app's own decisions. |
| `TripDesk` (tools, graph, registry, `plan_trip`) | 92 | No: an ordinary Koog app. |

Reused from `proofs/koog-bridge`: 447 lines (`KoogModelPort`,
`koogToolPort`, `KoogSchemas`, `KoogMessages`), all of which would be
the same library. The capability itself is 67 lines against `kait-api`.

The ports were sufficient: nothing in a published module had to change.
They were awkward in three places: budgets need the experimental
`RunBudget` runtime seam, which its KDoc says is not for applications;
`ExecutionGuarantees.metered` cannot say "withBudget is charged but no
run counts usage", so the host declares `metered = false`; and
operation-id reuse detection (KAIT-E215) exists only inside Kait's
runtime, so every non-Kait port must write its own or lose it.

## Tests

Offline, with a scripted Koog `PromptExecutor`, a scripted Koog
`LLMClient` behind Koog's own `RetryingLLMClient`, and no network:

```bash
./gradlew --offline :proofs:koog-host:check
```
