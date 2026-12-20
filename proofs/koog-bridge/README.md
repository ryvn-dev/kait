# Proof: Kait ports on Koog

Experimental proof. Not published, not part of the artifact list, no
compatibility promise.

What is proven, and in which direction. This module proves that Kait's
ports can be implemented on JetBrains Koog 1.4.0 without `kait-core`:
`KoogModelPort` and `koogToolPort` run Koog's executor and Koog tools,
and code written against `ModelPort` and `ToolPort` alone drives them
end to end. Here that code is a test, not a Koog application, so this
module does not show a Koog app using Kait. That direction, an existing
Koog `AIAgent` that owns the run and calls a `kait-api` capability from
a graph node and a Koog tool, is proven in
[`proofs/koog-host`](../koog-host/README.md), with a guarantee table
naming what survives and what is lost. Not proven anywhere: a Kait agent
(`createAgent` from `kait-core`) running on these ports, since this
build forbids `kait-core`; Koog features applied to a Kait run; and any
live provider, since every test uses a scripted executor. The gaps of
the ports themselves are listed under
[What the ports could not carry](#what-the-ports-could-not-carry).

The module depends on `kait-api` and Koog only. `build.gradle.kts`
fails any resolution that brings in `kait` or `kait-core`, and a test
asserts `dev.ryvn.kait.core.KaitRuntime` cannot be loaded, the same
check `preflight/api-consumer` makes.

## Use

```kotlin
val tools = koogToolPort(context = user, runId = run.id, toolTimeout = 30.seconds) {
    read(WeatherTool())
    write(
        BookTool(),
        allow = { args, user -> if (user.canBook) ToolDecision.Allow else ToolDecision.Deny("no booking rights") },
        idempotencyKey = { args, user -> "booking:${user.id}:${args.flight}" },
    )
}
val model = KoogModelPort(executor, llModel)
val reply = model.complete(ModelPortRequest(conversation).withTools(tools.tools))
```

`executor` is any Koog `PromptExecutorAPI` and `llModel` a Koog `LLModel`. A Koog tool that extends
`ToolBase` reads the Kait identities from its `ToolCallMetadata` with
`metadata.kaitOperationId` and `metadata.kaitIdempotencyKey`.

## Dependencies

Pinned in `gradle/libs.versions.toml` as `koog = "1.4.0"`:
`prompt-executor-model`, `prompt-executor-clients`, `prompt-model`,
`prompt-llm`, `agents-tools`, `serialization-core`, `http-client-core`.

Transitive dependencies of note:

- `prompt-executor-model` 1.4.0 brings the Anthropic, OpenAI and Ollama
  client modules, `ktor-client-cio` and the Ktor 3.3.3 client stack.
  The bridge uses none of them; it takes an executor from the caller.
- `kotlin-reflect` 2.3.10 next to the repo's Kotlin 2.5.0 standard
  library; `kotlin-logging` 8.0.01 and `slf4j-api` 2.0.17 with no
  binding; `kotlinx-schema` 0.4.4; `kotlinx-io` 0.9.0;
  `kotlinx-coroutines-jdk9`, `-reactive` and `-slf4j`; `reactive-streams`.
- Koog 1.4.0 is built with Kotlin 2.3.10, coroutines 1.10.2 and
  serialization 1.10.0 for Java 17. Gradle resolves them to the repo's
  coroutines 1.11.0, serialization 1.11.0 and standard library 2.5.0
  (`./gradlew :proofs:koog-bridge:dependencies --configuration
  runtimeClasspath`). Ktor stays at Koog's 3.3.3, since nothing else
  on this classpath brings Ktor. No repo pin changed.

## Mapping

| Kait | Koog 1.4.0 | Result |
| --- | --- | --- |
| `Message.System` | `Message.System` | Clean. |
| `Message.User` text and `TextContentPart` | `Message.User` with `Text` parts | Clean. |
| `Message.Assistant` text and tool calls | `Message.Assistant` with `Text` and `Tool.Call` parts | Clean. |
| `Message.ToolOutput` | `Message.User` with a `Tool.Result` part | The tool name comes from `toolName`, which the Kait loop fills. A result without one fails before any Koog call; a strategy that builds results passes `toolName = call.name`. |
| Reply `Tool.Call` | `ToolCall` | A null id becomes `koog-call-<index>`. Arguments that do not parse become `{}` with `argumentsError`, never an executable call. |
| Reply `Reasoning` and other parts | `UnknownContentPart("koog.part", json)` | Carried opaquely and sent back unchanged in the next request. |
| Input and output token counts | `Usage` | Only when Koog reports both; otherwise `usage` is null. A total alone is not split. |
| Raw provider finish reason | `FinishReason` | OpenAI and Anthropic stop, tool, length and filter strings map; anything else, or none, is `Unknown`. |
| Refusal | none | Koog 1.4.0's assistant message has no refusal field, so `refusal` is always null. |
| `ModelPortRequest.tools` | `tools` of `execute` | Each call offers exactly its request's tools. |
| `ModelPortRequest.temperature` | `LLMParams.temperature` | Overrides the port's `params` for that call; null keeps them. |
| `ToolSpec` JSON schema | `ToolDescriptor` | Objects, arrays, strings, string enums, integers, numbers, booleans and `anyOf`. Any other keyword fails before the Koog call instead of being dropped. |
| `ToolDescriptor` | `ToolSpec` JSON schema | Clean, round trip tested. |
| Provider failure | `ProviderException`, `RateLimitException` | The HTTP status is read from `KoogHttpClientException` in the cause chain. 429 is a `RateLimitException` with `retryAfter = null` (unknown), because Koog 1.4.0 does not expose `Retry-After`; Kait's retry then uses its normal backoff. The Koog exception stays as the cause. |
| `ModelPort.stream` | `executeStreaming` | Each collection is one call. `TextDelta` frames become text chunks as they arrive; a text part sent only as `TextComplete` is sent whole. The last chunk carries the `ToolCallComplete` calls and the `End` frame's usage and finish reason, mapped as for `complete`. Reasoning frames are dropped: a `ModelChunk` has no field for them. A Koog failure, before or mid-stream, is a Kait provider error after the text sent before it; a collector's own exception is not wrapped. |
| Tool admission | before `ToolBase.execute` | Kait's `Tool.admit` decides first. A denied, unknown or undecodable write never reaches the Koog tool. |
| Operation id | `ToolCallMetadata` | `runId:step:index` from the caller's step and index, so a replay repeats it, plus the idempotency key. The result answers the caller's tool call id. Koog `Tool` and `SimpleTool` subclasses run, but in Koog 1.4.0 their `execute(args)` does not receive the metadata. |

Tool outcomes:

| What happened | Outcome |
| --- | --- |
| Tool returned | `Completed` |
| Arguments that were not valid JSON, unknown tool, denied by the allow check, allow check threw (including arguments that do not decode, which every write meets) | `Rejected` |
| Read without an allow check whose arguments did not decode, read threw, read timed out | `Failed` |
| Write threw Kait `ToolException` (nothing took effect) | `Failed` |
| Write threw anything else, including Koog's `ToolException.ValidationFailure` | `Unknown` |
| Write ran past `toolTimeout` | `Unknown` |
| Caller cancelled a started write | `Unknown`, handed to the caller's `InterruptedWriteRecorder`; the `CancellationException` is rethrown |
| Caller cancelled a read | `CancellationException` is rethrown, nothing recorded |

## Declared guarantees

| | `KoogModelPort` | `KoogToolPort` | Why |
| --- | --- | --- | --- |
| `metered` | false | false | Nothing counts calls, tokens or cost against a run or budget. Usage is returned for the caller to count. |
| `admission` | false | true | Every tool call passes `Tool.admit` (argument decoding, the write tool's allow check, its idempotency key) before Koog sees it. The model port calls no tools. |
| `restrictions` | false | false | No agent, so no `restrictTools` rules run. |
| `middleware` | false | false | No `wrapModelCall` for the model and no `wrapToolCall` for tools. |
| `deadlineBound` | false | false | No run timeout, `modelCallTimeout` or `maxProviderAttempts`. The optional per-tool timeout is not a run deadline. |
| `cancellable` | true | true | Both are plain suspend calls. Cancelling the caller cancels the Koog call or tool; tested. |

The model port equals `ExecutionGuarantees.Unmanaged`; the tool port
adds `admission`. `ExecutionGuaranteesTest` asserts each value.

## What the ports could not carry

- `ModelPortRequest` carries tools and temperature only; other
  `LLMParams` (such as `maxTokens` or a response schema) are fixed when
  the port is built.
- `Tool` and `ToolAdmission` keep internal constructors by design (the
  `ToolPort` KDoc says so), so the bridge registers each Koog tool
  through `ToolsBuilder.externalTool`.

## Tests

Offline, with a scripted `PromptExecutorAPI` that answers `execute`
and `executeStreaming` from scripted replies and frames:

```bash
./gradlew --offline :proofs:koog-bridge:test
```
