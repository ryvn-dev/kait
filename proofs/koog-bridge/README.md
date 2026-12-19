# Proof: Kait ports on Koog

Experimental proof. Not published, not part of the artifact list, no
compatibility promise.

Question: can `ModelPort` and `ToolPort` from `kait-api` be implemented
honestly on JetBrains Koog 1.4.0, without `kait-core`?

Answer: yes. Both ports work over Koog's `PromptExecutorAPI` and Koog
tools, and a small strategy written against the ports alone runs end to
end. The gaps are listed under [What the ports could not carry](#what-the-ports-could-not-carry).

The module depends on `kait-api` and Koog only. `build.gradle.kts`
fails any resolution that brings in `kait` or `kait-core`, and a test
asserts `dev.ryvn.kait.core.KaitRuntime` cannot be loaded, the same
check `preflight/api-consumer` makes.

## Use

```kotlin
val tools = koogToolPort(context = user, runId = run.id, toolTimeout = 30.seconds) {
    read(WeatherTool())
    write(BookTool(), allow = { args, user -> if (user.canBook) ToolDecision.Allow else ToolDecision.Deny("no booking rights") })
}
val model = KoogModelPort(executor, llModel, tools = tools.tools)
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
  coroutines 1.11.0, serialization 1.13.0 and standard library 2.5.0.
  No repo pin changed.

## Mapping

| Kait | Koog 1.4.0 | Result |
| --- | --- | --- |
| `Message.System` | `Message.System` | Clean. |
| `Message.User` text and `TextContentPart` | `Message.User` with `Text` parts | Clean. |
| `Message.Assistant` text and tool calls | `Message.Assistant` with `Text` and `Tool.Call` parts | Clean. |
| `Message.ToolResult` | `Message.User` with a `Tool.Result` part | Koog needs the tool name and Kait's result has none. The bridge takes it from the earlier assistant call with the same id; a result without that call fails before any Koog call. |
| Reply `Tool.Call` | `ToolCall` | A null id becomes `koog-call-<index>`. Arguments that do not parse become `{}` with `argumentsError`, never an executable call. |
| Reply `Reasoning` and other parts | `UnknownContentPart("koog.part", json)` | Carried opaquely and sent back unchanged in the next request. |
| Input and output token counts | `Usage` | Only when Koog reports both; otherwise `usage` is null. A total alone is not split. |
| Raw provider finish reason | `FinishReason` | OpenAI and Anthropic stop, tool, length and filter strings map; anything else, or none, is `Unknown`. |
| Refusal | none | Koog 1.4.0's assistant message has no refusal field, so `refusal` is always null. |
| `ToolSpec` JSON schema | `ToolDescriptor` | Objects, arrays, strings, string enums, integers, numbers, booleans and `anyOf`. Any other keyword fails when the port is built instead of being dropped. |
| `ToolDescriptor` | `ToolSpec` JSON schema | Clean, round trip tested. |
| Provider failure | `ProviderException`, `RateLimitException` | The HTTP status is read from `KoogHttpClientException` in the cause chain. 429 is a `RateLimitException` with Kait's default `retryAfter` of 1 s, because Koog 1.4.0 does not expose `Retry-After`. The Koog exception stays as the cause. |
| Streaming | `executeStreaming` | Not used: `ModelPort` has no streaming member. |
| Tool admission | before `ToolBase.execute` | Kait's `Tool.admit` decides first. A denied, unknown or undecodable write never reaches the Koog tool. |
| Operation id | `ToolCallMetadata` | `runId:index` plus the idempotency key. Koog `Tool` and `SimpleTool` subclasses run, but in Koog 1.4.0 their `execute(args)` does not receive the metadata. |

Tool outcomes:

| What happened | Outcome |
| --- | --- |
| Tool returned | `Completed` |
| Unknown tool, denied by the allow check, allow check threw (including arguments that do not decode, which every write meets) | `Rejected` |
| Read without an allow check whose arguments did not decode, read threw, read timed out | `Failed` |
| Write threw Kait `ToolException` (nothing took effect) | `Failed` |
| Write threw anything else, including Koog's `ToolException.ValidationFailure` | `Unknown` |
| Write ran past `toolTimeout` | `Unknown` |
| Caller cancelled | `CancellationException` is rethrown |

## Declared guarantees

| | `KoogModelPort` | `KoogToolPort` | Why |
| --- | --- | --- | --- |
| `metered` | false | false | Nothing counts calls, tokens or cost against a run or budget. Usage is returned for the caller to count. |
| `gated` | false | false | No `wrapModelCall` for the model. For tools the allow check runs before every call, but restrictions and `wrapToolCall` do not, and `gated` claims all three. |
| `deadline` | false | false | No run timeout, `modelCallTimeout` or `maxProviderAttempts`. The optional per-tool timeout is not a run deadline. |
| `cancellation` | true | true | Both are plain suspend calls. Cancelling the caller cancels the Koog call or tool; tested. |

Both equal `ExecutionGuarantees.Unmanaged`. `ExecutionGuaranteesTest`
asserts each value.

## What the ports could not carry

- `ModelPort.complete` takes no tools or parameters per call, so the
  offered tools and `LLMParams` are fixed when the port is built.
- `ToolPort.call` does not receive the model's tool call id or the
  step, so the port mints its own operation id. It is unique per port
  but not stable across a replay.
- `ToolPort.call` returns a result or throws, so a cancelled write
  cannot be reported as `Unknown`; it is rethrown.
- `gated` is one flag for the allow check, restrictions and
  `wrapToolCall`, so a port that runs only the allow check must say
  false.
- `RateLimitException.retryAfter` is not nullable, so an unknown
  `Retry-After` becomes Kait's 1 s default.
- `Message.ToolResult` has no tool name.
- `Tool` and `ToolAdmission` have internal constructors, so the bridge
  registers each Koog tool through `ToolsBuilder.externalTool`.
- `asUnmanagedPort` maps a write that throws to `Failed`; this bridge
  maps it to `Unknown`, as the Kait loop does.

## Tests

Offline, with a scripted `PromptExecutorAPI` that fails if asked to
stream:

```bash
./gradlew --offline :proofs:koog-bridge:test
```
