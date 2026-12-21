# Kait

*Kait is the Kotlin AI Toolkit. Pronounced "kite".*

**Build agents that humans and coding agents can reason about.**

Kait is a pragmatic, verification-native agent runtime for Kotlin.
You write ordinary Kotlin — coroutines, `Flow`, DSLs, data classes —
and the runtime underneath keeps execution predictable, guarantees
explicit, and correctness checkable. The programming model is
Kotlin; the execution model is Kait's problem, not yours.

**Build freely. Verify by design.**

> Use intelligence where uncertainty exists. Use software
> everywhere else.

### What verification-native means

It does not mean Kait is formally verified. Nothing here is proven,
and the Kotlin code is not checked against a model. What exists is
narrower: a TLA+ model of the design of one tool operation, checked
with TLC within stated bounds. [verification/](verification/README.md)
names the properties, the bounds, the assumptions and how to rerun
it. No trace of the implementation has been replayed into that model
yet, so for the code the verification boundary is still tests.

It means verifiability is a design condition, not an add-on:

- **Execution state is precise.** A tool call the model proposes,
  the check that allows it, the moment it starts, and whether its
  outcome is confirmed or unknown are distinct states with defined
  meaning, not booleans scattered through middleware.
- **State transitions can be analysed.** Retry, cancellation,
  budgets, approval and recovery follow rules that can be checked
  against a model of the runtime contract, without turning your
  agent into a graph.
- **Verification constrains real execution.** A guarantee counts
  only where the runtime boundary that enforces it cannot be
  walked around. If a host bypasses the tool gate, Kait stops
  claiming the guarantee for that path.

One rule decides what Kait may claim:

> Every guarantee must have an enforcement boundary and a
> verification boundary.

[Guarantees](docs/guarantees.md) lists every guarantee Kait makes
with both: the module, file and functions that enforce it, and the
test classes that exercise it, each with an evidence level (`Tested`,
`Trusted` or `Unverified`) and what it leaves out. Today every
verification boundary is tests, and a guarantee no test backs yet is
marked `Unverified` (see also the
[coverage ledger](docs/coverage-ledger.md)). Strategies stay ordinary
Kotlin: ReAct, search and multi-agent code are yours to write;
what Kait manages is that, whatever strategy you choose, its
execution can be constrained, observed, reproduced and checked.

### Three ideas shape it

Kait is designed for developers and the coding agents who
increasingly write their code:

- **Calm Technology — quiet by default, explicit at risk.** A read
  tool is one lambda. Nothing asks for your attention until a call
  can move money, delete data, or retry a side effect — then the
  tool is a `writeTool` whose `allow` check is a required
  parameter and whose `idempotencyKey` is a required choice, so a
  write without a check, or without a decision about repeats, does
  not compile. Decisions, not knowledge-base articles.
- **Agent Experience (AX) — correctness by construction.** The
  design target is that even the weakest coding agent can build a
  highly customised agent and get it right: one obvious way per
  task, constrained and validated building blocks, standardized
  `KAIT-E*` error codes, a machine-readable agent manifest,
  and examples that compile verbatim. Don't make the agent remember
  what the system can enforce.
- **Thinking-order writing.** You express intent in the order you
  think it — model, tools, prompt, middleware — not in the order a
  graph runtime demands. Execution Model is not Programming Model:
  no nodes, no edges, no state reducers to wire before the first
  answer. Orchestration stays in your Kotlin: `coroutineScope`,
  `async`, `Flow`, and ordinary functions.

No annotation-driven wiring, no reflection, no code generation, no
graph runtime. The only annotation you write
is `@Serializable` on your own data classes. Running a Kait
capability inside another framework is experimental, proven once
so far (see Why Kait?).

> **Status:** alpha. `0.1.0-alpha.1` is on Maven Central; Kait is
> under active development and the API may change before 1.0.
> Feedback is very
> welcome. Shipped in `0.1.0-alpha.1`: typed read and write tools, the
> tool-call gate, structured output, streaming, middleware hooks,
> dynamic system prompts, tool retry in the tool contract, typed
> model refusals, error codes, and the agent manifest.
> On main, not released yet, all experimental: approval by a person
> in the main agent loop (`start`, `decide`, `resume`: the turn
> pauses, is saved in an execution store and resumes after a
> restart), Ktor routes for it, and the JDBC store as a published
> module. A model of the tool operation design is checked in
> [verification/](verification/README.md); it is not yet tied to the
> code. See [Human approval](#human-approval-experimental),
> [Guarantees](docs/guarantees.md) and [Roadmap](#roadmap).
>
> Kait is an independent project, not affiliated with LangChain.

## Contents

Jump straight to the part you need. No scavenger hunt, no 47 open tabs.

**Start:** [Why Kait?](#why-kait) · [Three levels](#three-levels-one-capability-set) ·
[Quickstart](#quickstart) · [Examples](#examples)
**Build:** [Tools](#tools) · [Human approval](#human-approval-experimental) ·
[Structured output](#structured-output) ·
[Conversation memory](#conversation-memory) ·
[Typed per-request context](#typed-per-request-context) ·
[Ktor integration](#ktor-integration) · [MCP tools](#mcp-tools-experimental)
**Ship:** [Production controls](#production-controls) ·
[Testing without an API key](#testing-without-an-api-key) ·
[When to use Kait](#when-to-use-kait--and-when-not-to) · [FAQ](#faq)
**Reference:** [Guarantees](docs/guarantees.md) · [API stability](#api-stability) ·
[Modules](#modules) · [Requirements](#requirements) ·
[Documentation](#documentation) · [Roadmap](#roadmap)

## Why Kait?

Kait is for Kotlin developers who want AI ability inside their
backend without adopting a whole new programming model:

- **Kotlin-native.** `suspend` hooks (one async form, not sync/async
  twins), `Flow` streaming, immutable state, `@Serializable` data
  classes for tool inputs and structured outputs.
- **Lightweight.** The core depends only on coroutines,
  kotlinx.serialization and the SLF4J API. Providers and integrations are separate
  modules — you only pull in what you use.
- **Ktor-first integration; framework independence is experimental.**
  Install the `kait-ktor` plugin for ready-made JSON and SSE agent
  endpoints with auth-namespaced conversation history, or call Kait
  from any JVM backend through its own runtime. Hosting a Kait
  capability inside another framework is not a shipped feature: it
  is proven once, by an unpublished proof (`proofs/koog-host`),
  where a Koog 1.4.0 agent runs a capability written against
  `kait-api` only, with no Kait runtime on the classpath. What
  survives there: the allow check, declared idempotency keys, typed
  context, cancellation, and unknown-outcome reporting. What Koog
  replaces: model retries and the attempt cap (its
  `RetryingLLMClient`), and events for model calls (its
  `EventHandler`). What is lost: restrictions, middleware hooks,
  Kait events and streaming, the run deadline, operation-id reuse
  detection, tool retries, and refusal mapping; budget survives
  only in part. Adding `kait-api` also forces dependency upgrades
  on a Koog 1.4.0 app: kotlin-stdlib 2.3.10 to 2.3.20,
  kotlinx-coroutines 1.10.2 to 1.11.0, and
  kotlinx-serialization-json 1.10.0 to 1.11.0. The guarantee table
  in `proofs/koog-host/README.md` names the test behind each row.
  No compatibility promise; bring your own host, keep your
  expectations experimental.
- **Testable.** A fake model ships with the toolkit, so your tests
  never need a network connection or an API key. Your CI stays
  blissfully offline.

## Three levels, one capability set

Simple things in one line. Complex things composed freely. New
agent architectures without reinventing the bottom layer. The same
capabilities at three depths — not three runtimes:

1. **Ready-to-use strategies and components.** `createAgent { }` with typed tools, structured
   output, streaming, middleware, and production-shaped defaults.
   A booking agent is read tools for search and availability plus a
   `writeTool` for the booking itself, whose required `allow` check
   carries the user's confirmation and whose declared idempotency
   key, minted by trusted application code in the caller context and
   never invented by the model, lets your system drop a repeat:
   Kait still calls the tool again on a retry, so the booking
   system deduplicates on that key:

   <!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/booking/Booking.kt#booking -->
   ```kotlin
   @Serializable
   data class SearchHotels(val city: String, val checkIn: String, val checkOut: String)

   @Serializable
   data class CreateBooking(val hotelId: String, val totalUsd: Int)

   data class ConfirmedOffer(val intentId: String, val hotelId: String, val totalUsd: Int)

   data class BookingCaller(val confirmed: ConfirmedOffer?)

   val bookingAgent = createAgent<BookingCaller> {
       model = openAi(model = "gpt-6-luna", apiKey = System.getenv("OPENAI_API_KEY"), reasoningEffort = "none")
       tools {
           readTool<SearchHotels>("search_hotels", "Search hotels by city and dates") { input ->
               hotels.search(input)
           }
           writeTool<CreateBooking>(
               "create_booking", "Create a booking after the user confirms",
               allow = { input, caller ->
                   val offer = caller.confirmed
                   when {
                       offer == null -> ToolDecision.Deny("booking needs user confirmation")
                       input.hotelId != offer.hotelId || input.totalUsd != offer.totalUsd ->
                           ToolDecision.Deny("booking differs from the offer the user confirmed")
                       else -> ToolDecision.Allow
                   }
               },
               idempotencyKey = { _, caller -> caller.confirmed?.intentId ?: "unconfirmed" },
           ) { input, _, key -> bookings.createOnce(input, key) }
       }
   }
   ```

   Multi-turn history and Ktor JSON/SSE routes come from the
   checkpointer and `kait-ktor`; see below. Mock providers and
   `FakeModel` make the POC runnable before any real booking API
   exists.
2. **Composable recipes and building blocks.** Replace one part, keep the rest: parallel
   searches across sources are ordinary `coroutineScope` + `async`,
   a planner is a structured-output invoke, an evaluator is a
   function. No parallel-agent node to learn; the framework
   manages, observes, cancels, and tests the calls.
3. **Kotlin execution primitives.** Research-grade architectures are plain
   `suspend` functions over the same model, tool, budget, and
   streaming contracts: no new graph node, no core change. The
   experimental run scope is this level's home: it runs the agent's
   middleware hooks (`beforeAgent`/`afterAgent` once around the
   block, `beforeModel`/`afterModel` around each model port call),
   the budget checks, streaming model calls, and an optional event
   collector for tool and token events. What it still lacks:
   conversation history and a checkpointer, so `beforeAgent` and
   `afterAgent` see no messages there and their returned state is
   unused. A proven composition can be packaged back up as a
   ready-to-use strategy for the next developer.

Features exist at different maturity levels, and the level is
always labelled: **stable** (the shipped surface above) or
**experimental**, marked `@ExperimentalKaitApi` in code and listed
under [API stability](#api-stability). Complete copy-and-modify
examples such as `examples/booking` and `examples/react-chat` ship
today; a recipe registry with versioned, compiling entries and
research labs are roadmap, not shipped labels. Rich features and
low abstraction burden are separate axes: a missing capability forces a coding agent to
reinvent it inconsistently, so breadth itself is an AX feature —
as long as each feature states its maturity.

Discovery is part of the product, because an API a coding agent
cannot find might as well not exist. Shipped today: this README
with compiling examples, `AGENTS.md`, `llms.txt` / `llms-full.txt`,
the experimental agent manifest (`agent.manifestJson()`), typed
contracts that fail at compile or registration time, and
diagnostics that name the fix. Roadmap, not shipped: task-oriented
skills for coding agents, a recipe registry, and a capability
manifest covering what Kait does *not* have yet, so agents stop
inventing APIs. Correct usage should come from discoverable APIs,
strong types, executable examples, and contract tests — not from
remembering a long best-practices document.

## Quickstart

Run a first agent offline. `kait-test` ships `FakeModel`, a scripted
model, so this needs no API key and no network; put it in a test
source set:

<!-- illustrative: Gradle dependency block; versions come from the release, not from a compiled source. -->
```kotlin
dependencies {
    implementation("io.github.ryvn-dev:kait:0.1.0-alpha.1")
    testImplementation("io.github.ryvn-dev:kait-test:0.1.0-alpha.1")
    testImplementation(kotlin("test"))
}
tasks.test { useJUnitPlatform() }
```

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/offline/FirstAgentTest.kt -->
```kotlin
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals

@Serializable
data class City(val name: String)

class FirstAgentTest {
    @Test
    fun `the agent calls the weather tool, then answers`() = runBlocking {
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("weather", buildJsonObject { put("name", "Oslo") }),
                FakeStep.reply("It is sunny in Oslo."),
            )
            tools { readTool<City>("weather", "Weather in a city") { city -> "sunny in ${city.name}" } }
        }
        assertEquals("It is sunny in Oslo.", agent.invoke("What is the weather in Oslo?").text)
    }
}
```

The fake model asks for the `weather` tool and then answers; between
the two calls Kait decodes the arguments, runs the tool and sends its
result back, as it does for a real model.

For a real model, use the OpenAI provider, which comes with `kait`. It speaks Chat Completions by default (the
protocol of OpenAI, Ollama and other OpenAI-compatible servers) and
the OpenAI Responses API when you opt in with `api = OpenAiApi.Responses`
— use that when a key or organisation policy grants only the Responses
API (`401 Missing scopes: model.request` on Chat Completions is the
tell). Responses requests send `store = false` by default; Kait owns
the history. `baseUrl` is the API root including its version path,
such as `http://localhost:11434/v1` for Ollama (default
`https://api.openai.com/v1`); Kait appends `/chat/completions` or `/responses`.
With an `apiKey`, plain `http` is accepted only to this machine
(`localhost` or a loopback address); elsewhere use `https`
(`KAIT-E224`), or, on a network you trust, opt in with the experimental
`allowKeyOverHttp = true`. Without an `apiKey`, a `baseUrl` on `api.openai.com`,
the default, is refused when the model is built (`KAIT-E225`); other
servers may need no key.

<!-- illustrative: Gradle dependency block; versions come from the release, not from a compiled source. -->
```kotlin
dependencies {
    implementation("io.github.ryvn-dev:kait:0.1.0-alpha.1")
}
```

Typed tools and structured output use `@Serializable` data classes, so
apply the Kotlin serialization plugin in your build
(`kotlin("plugin.serialization")`) alongside the Kotlin JVM plugin.

Create an agent:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/quickstart/Quickstart.kt -->
```kotlin
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi

val agent = createAgent {
    model = openAi(
        model = "gpt-6-luna",
        apiKey = System.getenv("OPENAI_API_KEY"),
    )
    systemPrompt = "You are a helpful assistant."
}

suspend fun main() {
    val result = agent.invoke("Explain coroutines in one sentence.")
    println(result.text)
}
```

Stream tokens and tool events as they happen:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/streaming/Streaming.kt#stream -->
```kotlin
agent.stream("Write a haiku about Kotlin.").collect { event ->
    when (event) {
        is AgentEvent.Token -> print(event.text)
        is AgentEvent.ToolStarted -> println("\n[calling ${event.name}]")
        is AgentEvent.Completed -> println("\n[done: ${event.usage}]")
        else -> Unit
    }
}
```

Production-safe defaults are on, visible, and each overridable in
one line in the builder:

| Setting | Default | Override |
|---|---|---|
| `maxSteps` (model-call rounds per run) | 8 | `maxSteps = 20` |
| `timeout` (whole invoke, incl. structured repair) | 120 seconds | `timeout = 30.seconds`, or `null` to disable |
| `maxRetries` (429 / 5xx / network, jittered backoff) | 3 | `maxRetries = 0` to disable |
| `maxParallelTools` (concurrent reads / parallel writes per step, order preserved; writes serial by default) | 8 | `maxParallelTools = 1` for sequential reads; `parallel = true` on a write tool to overlap writes |
| `structuredRepairAttempts` (in-loop JSON repair turns) | 1 | `structuredRepairAttempts = 0` to disable |
| `maxReasks` (experimental; answers `afterModel` may reject per run) | 2 | `maxReasks = 0` to disable |
| `streamOnlyAcceptedText` (experimental; hold stream text until `afterModel` accepts it) | `false` | `streamOnlyAcceptedText = true` |
| `cleanupTimeout` (total `afterAgent` cleanup bound) | 10 seconds | `cleanupTimeout = null` to disable |
| `maxProviderAttempts` (provider requests per run, retries included) | 64 | `maxProviderAttempts = 16` |
| `modelCallTimeout` (each provider request, retries included) | none | `modelCallTimeout = 20.seconds` |

Tool errors are fed back to the model instead of failing the request
(set `throwOnToolError = true` to change that). That includes
malformed tool-argument JSON from the provider: the tool is never
executed with invented input; the model receives an error result and
can call again with valid arguments. The OpenAI adapter treats
arguments over 1048576 characters, or nested deeper than 64 levels,
the same way (`KAIT-E142`). The model reads a
`ToolException`'s own message, and an argument decoding error, as
written; for any other exception it reads only that the tool failed,
with `KAIT-E104`, never the exception's message, which can carry hosts,
SQL or keys. Set the
experimental `toolErrorText = { toolName, error -> ... }` to write
that text yourself. Each failed tool call is logged once at WARN on
`dev.ryvn.kait.core.ToolCalls` (the exception attached, except a
`ToolException`); set the experimental
`onToolError = { toolName, error -> ... }` to report it yourself
instead.

If the provider truncates output (`finishReason = Length`), plain
`invoke` returns the partial text with `result.finishReason ==
FinishReason.Length` — check it before treating the text as complete.
A tool call truncated mid-flight is not executed; the model gets an
error result instead.

Collecting a stream starts one run; collect it once — a second
collection runs the agent (and its tools) again. Tool events carry
the provider call `id` so parallel calls of one tool can be paired.
Per-thread serialization is per agent instance: two agent instances
serving one thread race on the same history. The stale save fails
with `ConversationVersionConflictException` (KAIT-E124) instead of
overwriting the other turn when the checkpointer's `versioning` is
the experimental `CompareAndSet`: the `InMemoryCheckpointer` the agents share in one
process, or the experimental `ConversationStoreCheckpointer` over a
store that spans your replicas, also behind a wrapper that forwards
`versioning`. A checkpointer that declares
`versioning = CheckpointVersioning.LastWriterWins` gets an unchecked
`save`, so the last writer wins and the other turn is lost silently. The
losing turn is never re-run. Route a thread to one agent instance,
or handle the conflict and retry the turn yourself if that is safe
for your tools.

Streaming failure contract: `agent.stream(...)` throws a typed
`KaitException` (for example `ProviderException`, or
`KaitTimeoutException` when the invoke timeout fires) from the flow
if the provider fails, including mid-stream and on a stream that
ends before its terminal marker; `AgentEvent.Completed` is emitted
only on success, and its `finishReason` may be `Length` for
truncated output. Retries never replay a streaming model call after
the first chunk has been emitted — tokens already delivered cannot
be retracted, so a mid-stream failure surfaces instead of
duplicating text. With the experimental `streamOnlyAcceptedText = true` no `Token`
has been emitted while text is held for `afterModel`, so a
mid-stream failure can still retry and only the accepted text is
sent. Exceptions thrown by your collector propagate
as-is and are not retried. Tool errors are `ToolFinished` events
with `isError = true`, not throws, unless `throwOnToolError` is
set. Cancelling the collecting coroutine (for example on client
disconnect) cancels the model stream and any running tools, and
no event reaches the cancelled collector afterwards: a running tool
call's `ToolFinished` is not delivered, so treat a write with a
`ToolStarted` and no `ToolFinished` as `Unknown`. A write tool's
handler starts only after your collector took its `ToolStarted`, so a
write you got no `ToolStarted` for never started
([docs/events.md](docs/events.md));
`afterAgent` hooks still run to completion for cleanup, so keep
them fast. The default provider HTTP client sets no engine request
timeout, so the invoke `timeout` above is the governing deadline;
an injected client's own timeouts are yours to configure.

### What a call returns

| Type | Field | Notes |
|---|---|---|
| `AgentResult` (`invoke`) | `text` | Final answer, after `afterModel` and `afterAgent` hooks |
| | `messages: List<Message>` | Loaded history plus this run, without system prompts |
| | `usage: Usage` | Tokens for the run: `inputTokens`, `outputTokens`, `totalTokens` |
| | `finishReason` | `Stop`, `Length`, `ContentFilter`, or `Unknown`; never `ToolCalls` |
| | `runId`, `providerAttempts` | Run id; provider requests sent, retries included |
| `ModelResponse` (`handler` result in `wrapModelCall`) | `message: Message.Assistant` | One model reply |
| | `usage: Usage?` | `null` when the provider reports none |
| | `finishReason` | `Stop`, `ToolCalls`, `Length`, `ContentFilter`, or `Unknown` |
| | `refusal: String?` | Set on a refusal; the run then throws `ModelRefusalException` |
| `Message.Assistant` | `text`, `toolCalls: List<ToolCall>` | `ToolCall` has `id`, `name`, `arguments: JsonObject`, `argumentsError: String?` |
| `AgentEvent.Completed` | `text`, `usage`, `finishReason` | Nothing else from `AgentResult` |

### Time limits and retries

`timeout` bounds the whole run (model calls, retries, tools, structured
repair) and throws `KaitTimeoutException` on expiry; `modelCallTimeout`
bounds each provider request, and one that runs over is retried;
`maxRetries` retries 429, 5xx, and network failures with jittered backoff;
an OpenAI 429 for an exhausted quota (`insufficient_quota`) is a
`ProviderException` and is not retried.

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/timelimits/TimeLimits.kt#time-limits -->
```kotlin
val agent = createAgent {
    model = openAi(model = "gpt-6-luna", apiKey = System.getenv("OPENAI_API_KEY"))
    timeout = 60.seconds
    modelCallTimeout = 20.seconds
}
```

Which errors are retried, where the retry sits among your middleware,
and timeouts you write yourself: [docs/production.md](docs/production.md#time-limits-and-retries).

## Tools

The JSON schema is generated from your data class — you never write it by
hand:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/tools/Tools.kt#weather-tool+weather-invoke -->
```kotlin
@Serializable
data class WeatherInput(val city: String)

val agent = createAgent {
    model = openAi(model = "gpt-6-luna", apiKey = System.getenv("OPENAI_API_KEY"), reasoningEffort = "none")
    systemPrompt = "You are a helpful assistant."

    tools {
        readTool<WeatherInput>("get_weather", "Get the current weather for a city") { input ->
            weatherService.current(input.city)
        }
    }
}

val result = agent.invoke("What's the weather in Taipei?")
// Kait calls get_weather, feeds the result back to the model,
// and returns the final answer.
```

`readTool<...>` registrations are read tools: quiet by default, no
ceremony. Two experimental shapes skip the text step:
`readTool<City, Forecast>(...) { city -> Forecast(...) }` sends a
`@Serializable` result as its JSON (a `String` as it is), and
`readTool("clock", "Current time") { -> now() }` takes no arguments.
A tool that modifies external state is a `writeTool`, and
its `allow` check is a required parameter with no default, so a
write tool without a check does not compile:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/writetool/WriteTool.kt -->
```kotlin
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi
import kotlinx.serialization.Serializable

@Serializable
data class CreateOrder(val storeId: String, val totalUsd: Int)

data class ConfirmedOrder(val intentId: String, val storeId: String, val totalUsd: Int)

data class Caller(val confirmed: ConfirmedOrder?)

class Orders {
    fun createOnce(order: CreateOrder, key: String): String =
        "created ${order.storeId} ($key)"
}

val orders = Orders()

val agent = createAgent<Caller> {
    model = openAi(model = "gpt-6-luna", apiKey = System.getenv("OPENAI_API_KEY"), reasoningEffort = "none")
    tools {
        writeTool<CreateOrder>(
            "purchase_create", "Create a purchase order",
            allow = { input, caller ->
                val confirmed = caller.confirmed
                when {
                    confirmed == null -> ToolDecision.Deny("order needs user confirmation")
                    input.storeId != confirmed.storeId || input.totalUsd != confirmed.totalUsd ->
                        ToolDecision.Deny("order differs from what the user confirmed")
                    else -> ToolDecision.Allow
                }
            },
            idempotencyKey = { _, caller -> caller.confirmed?.intentId ?: "unconfirmed" },
        ) { input, _, key -> orders.createOnce(input, key) }
    }
}
```

The tool's own `allow` runs first, then each agent-wide
`restrictTools(name) { request, context -> ToolDecision }` rule in
registration order, all in the core gate before any `wrapToolCall`
middleware. The first `Deny` stops the call; a throwing check
denies. A denial never executes the write: the model sees
`Error: tool call denied: <reason>`, or `ToolDeniedException`
(`KAIT-E114`, outcome `RunOutcome.Rejected`) is thrown when
`throwOnToolError = true`. `allow` may suspend, for example to ask
a person, bounded by the run timeout; this is not pause and
resume. The declared idempotency key is computed at the gate,
replaces the default key on `ToolCallRequest.idempotencyKey`, and
is always handed to the handler as its third parameter, so your repository
can deduplicate retries of the same logical write. Under
`repeat = WriteRepeat.NewWrite` the key is the operation id
`runId:step:index`: the run id, the model step (from 0) and the
call's position in that step (from 0); `%`, `:` and `@` in the run
id are written `%25`, `%3A` and `%40`, so two runs never share a
key. Core does
not dedupe execution itself. Each `invoke` and `stream` mints a new
run id, so under `WriteRepeat.NewWrite` a retried turn gets a new key
and the write happens again; reusing one run id makes those keys
collide across different writes. Stability comes
from your declared key being deterministic for the same logical call.
One write is refused outright: in a store-backed run scope
(experimental), a `WriteRepeat.NewWrite` write called outside the
experimental `durableStep` is refused before it runs (`KAIT-E218`), because a resumed scope could hand a
different write an earlier write's key. Declare a key on the write
tool, or call it inside `durableStep` ([details](docs/production.md#when-a-write-can-run-twice)).

Every `KaitException` carries a stable diagnostic `code`:
`KAIT-E1xx` runtime, `KAIT-E2xx` configuration/registration,
`KAIT-E3xx` provider (full table in DESIGN.md). `KaitException` is
sealed but gains subclasses in minor releases, so a `when` over it
needs an `else` branch. And
`agent.manifestJson()` returns a versioned, machine-readable
agent manifest (experimental, opt-in) — tools with `writes`/`allow`
presence and restriction names,
middleware, provider kind, and limits — so coding agents and
tooling can inspect what an agent may do without reading its code.

## Human approval (experimental)

A write tool can wait for a person. Declare it with
`approval = requireApproval(principal, tenant, domainVersion, approvers, expiresIn)`,
give the agent an `executionStore`, and run the turn with `start`
instead of `invoke`. When the model calls the tool, the step's reads
run, none of its writes does, and `start` returns
`Turn.AwaitingApproval`. Record the decision with `decide`, then go on
with `resume`, in this process or another one over the same store:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/approval/TurnShape.kt#turn-shape -->
```kotlin
val owner = TurnOwner(principal = staff.user, tenant = "acme") // from your authenticated session
var turn = agent.start("Book the Grand for two nights", context = staff, runId = "order-42", owner = owner)
if (turn is Turn.AwaitingApproval) {
    // A manager sees turn.approvals and decides, in this request or a later one:
    agent.decide("order-42", owner, ApprovalDecision.approve(turn.approvals.single().approvalId, by = "manager-ann"))
    // The turn goes on in this process or another one with the same execution store:
    turn = agent.resume("order-42", staff, owner)
}
val answer = (turn as Turn.Completed).result.text
```

An approval lets one call run once: that run, step, tool and
arguments, for that principal, tenant and domain version, before its
expiry, decided by someone the `approvers` rule accepts. A write whose
start was recorded is never run again on resume. `invoke` and `stream`
refuse such a step with `KAIT-E135` before any of its tools runs. Kait
authenticates no one: the owner and a decision's `by` must come from
your authenticated session.

The full declaration, what pauses, what is stored and what is enforced
where: [approval in the loop](docs/approval-in-the-loop.md). Each
guarantee with the tests behind it: [Guarantees](docs/guarantees.md).
Over HTTP, `kaitTurns` in `kait-ktor` serves start, decide and resume
routes for the owner and an approver;
[`examples/approval-ktor-postgres`](examples/approval-ktor-postgres)
is a Ktor service on the JDBC execution store (SQLite or PostgreSQL)
that pauses a booking, survives a restart, lets a second person
approve it and resumes.

## Structured output

Ask for your data class back, validated:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/structured/Sentiment.kt#sentiment-type+sentiment-invoke -->
```kotlin
@Serializable
data class Sentiment(val label: String, val score: Double)

val sentiment = agent.invoke<Sentiment>("Classify: 'Kotlin makes me happy'")
println(sentiment.label) // "positive"
```

The JSON schema is sent natively (`response_format` on Chat
Completions, `text.format` on Responses) and also described in the
prompt; if an endpoint rejects the native format with a 400, Kait
retries once with the prompt schema only. That fallback is in
`OpenAiChatModel.complete` only: a streamed call (`stream`) has none,
so there the 400 is a `ProviderException` (`KAIT-E301`). If the reply cannot be
used, Kait feeds the reason back as a correction turn
inside the same run (`structuredRepairAttempts`, default 1), then
throws `StructuredOutputException`. Repair never re-executes
tools (the repair turn offers none), shares the invoke `timeout`
and same-`conversationId` lock, and the bad reply plus correction turn
are stripped before history is saved — checkpoint history holds
one clean turn. A non-object root (`List<Int>`, `String`, `Int`)
fails with `KAIT-E207`: wrap the value in a `@Serializable` data
class. `structuredOutputStrict = false`
on `openAi(...)` turns strict mode off for compatible endpoints.
Validation has three layers — JSON syntax, schema, and your domain
rules (the validator below), and domain failures feed the same repair
turn. The JSON object may sit inside prose or a code fence; it is
decoded strictly, so unquoted keys or trailing commas count as a
syntax failure, and unknown keys fail as a schema mismatch. Brace
groups are tried in order and the first that decodes to the type is
the answer, so a group in leading prose (`{label, score}`, or an
object of another shape) is skipped. A reply with several JSON objects
(an example next to the answer, say) is never guessed at: a JSON
object after the one that decodes, or two objects of which none
decodes, is a syntax failure and takes a correction turn.
A brace group in trailing prose that is not itself a balanced,
parseable JSON object (`{label, score}`, say) does not count as a
second object.
The correction turn names what went wrong: no JSON object, several
objects, invalid syntax, a schema mismatch, your validator's message, or a
truncated reply. If the provider truncates the reply
(`finishReason = Length`), that also takes a repair turn, and if the
reply is still truncated Kait throws `StructuredOutputException`.
Truncated JSON is never returned as a successful value; raise the
provider max output tokens or shorten the prompt.

| Agent | Overloads |
|---|---|
| `createAgent { }` | `invoke<T>(message: String, conversationId: String? = null, validator: (T) -> String? = { null }): T` |
| `createAgent<C> { }` | `invoke<T>(message, conversationId: String? = null, context: C, validator)`; without a conversation id, pass `context = ...` by name |

The validator is a plain (not `suspend`) function called on each
decoded reply: return `null` to accept it, or a message for the
correction turn. A validator that throws counts as a schema failure.

<!-- snippet: kait-test/src/test/kotlin/dev/ryvn/kait/test/ReadmeExamplesTest.kt#validator -->
```kotlin
val checked: Sentiment? = try {
    agent.invoke<Sentiment>("Classify: 'Kotlin makes me happy'") { s ->
        if (s.score in 0.0..1.0) null else "score must be between 0 and 1"
    }
} catch (e: StructuredOutputException) {
    println("${e.causeKind} after ${e.attempts} replies: ${e.message}")
    null
}
```

When the repair turns run out, `StructuredOutputException` (`KAIT-E105`)
has `kind = RepairsExhausted`, `attempts` (replies checked), and
`causeKind` for the last reply: `Parse` (no JSON object, several, or invalid JSON),
`Schema` (wrong fields or types), `Domain` (your validator's message, also
in `message`), or `Truncated`. `field` names the failing field or path
when the decoder knows it, and `rawReply` holds the model's last reply
(it is kept out of `message` so logs stay clean). Other failures throw
what plain `invoke` throws. `invoke<T>` returns only `T`;
`invokeStructured<T>(...)` (same arguments) returns
a `StructuredResult` (`value`, `usage`, `runId`) when you need the run's usage.

## Conversation memory

Pass a `conversationId` and a checkpointer, and history persists across calls:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/memory/Memory.kt#memory-agent+memory-invoke -->
```kotlin
val agent = createAgent {
    model = openAi(model = "gpt-6-luna", apiKey = System.getenv("OPENAI_API_KEY"))
    checkpointer = InMemoryCheckpointer()
}

agent.invoke("My name is Ryvn.", conversationId = "user-42")
val result = agent.invoke("What's my name?", conversationId = "user-42") // remembers
```

`InMemoryCheckpointer` bounds memory with `maxMessages` per conversation
(default 100, orphan tool results trimmed) and `maxConversations`
(default 1000, least-recently-used eviction; a run whose conversation
is evicted mid-run fails its save with KAIT-E124).

Concurrent runs on the same `conversationId` are serialized per agent
instance, so history stays coherent — including across a structured
output repair attempt; runs on different threads proceed in
parallel. Waiting for a busy thread counts toward the invoke
`timeout`. If saving history fails after a run completes,
Kait throws `CheckpointException` with the finished answer attached
as `exception.result` instead of silently losing it.

## Typed per-request context

One agent instance should serve every request. Pass per-run context —
user, tenant, request id — as a typed value instead of closing over
request state in tools and hooks:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/context/TypedContext.kt#context-agent+context-invoke -->
```kotlin
data class RequestContext(val userId: String, val tenantId: String)

val agent = createAgent<RequestContext> {
    model = openAi(model = "gpt-6-luna", apiKey = System.getenv("OPENAI_API_KEY"), reasoningEffort = "none")
    checkpointer = InMemoryCheckpointer()
    tools {
        readTool<AccountInput>("lookup_account", "Look up an account") { input, context ->
            accounts.find(input.accountId, tenantId = context.tenantId)
        }
    }
    middleware {
        beforeAgent { state, context ->
            audit.log(context.userId, state.messages.size)
            state
        }
    }
}

// In a Ktor handler, per request:
val result = agent.invoke(message, RequestContext(userId, tenantId), conversationId = sessionId)
```

Context is passed per call, reaches every tool and hook, and is never
stored in agent state or conversation history. The snippet passes a
raw `sessionId` as the `conversationId`; in a real handler, namespace
that client-supplied id under the authenticated user first, with a
key no other user can produce (one that carries the user id and its
length, say), so the stored history is keyed by principal plus
session and two users cannot join each other's history by sending
the same id. The experimental `conversationIdFor(userId, sessionId)`
from `kait-ktor` is one way: it namespaces the id as the built-in
routes do. Without
`createAgent<Ctx>`, everything works exactly as in the quickstart.

## Ktor integration

<!-- illustrative: Gradle dependency block; versions come from the release, not from a compiled source. -->
```kotlin
dependencies {
    implementation("io.github.ryvn-dev:kait:0.1.0-alpha.1")
    implementation("io.github.ryvn-dev:kait-ktor:0.1.0-alpha.1")
}
```

Without a checkpointer on the agent, omit `conversationId` for a
stateless Ktor request. Supplying a `conversationId` without a
checkpointer fails with `KAIT-E210` instead of silently losing history. Add
`checkpointer = InMemoryCheckpointer()` (as below) for multi-turn
history namespaced under the authenticated principal.

`kait-ktor` depends on Ktor server core only; your application keeps
its own engine (CIO, Netty, ...) and its own authentication. Install
your `Authentication` provider as usual, then Kait:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/ktor/KtorModule.kt -->
```kotlin
import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.ktor.Kait
import dev.ryvn.kait.ktor.kaitAgent
import dev.ryvn.kait.openai.openAi
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.routing.routing

fun Application.module() {
    // install(Authentication) { ... } — your existing auth, unchanged
    install(Kait) {
        agent = createAgent {
            model = openAi(model = "gpt-6-luna", apiKey = System.getenv("OPENAI_API_KEY"))
            systemPrompt = "You are a helpful assistant."
            checkpointer = InMemoryCheckpointer()
        }
        principalId = { call -> call.principal<UserIdPrincipal>()?.name }
    }
    routing {
        authenticate {
            kaitAgent("/chat")
        }
    }
}
```

This registers two routes:

- `POST /chat` — JSON in, JSON out:
  `{"message": "...", "conversationId": "support-1"}` →
  `{"text": "...", "finishReason": "STOP", "usage": {"inputTokens": 10, "outputTokens": 5}, "runId": "...", "eventId": "", "sequence": 0, "schemaVersion": 2}`.
  Check `finishReason`: `"LENGTH"` means the answer was truncated.
  `usage` is `null` when the run recorded no tokens (the provider
  reported none and no budget estimated them), never zeros.
  `runId` is the id of the run that answered; `eventId` and `sequence`
  are for streamed events, so they are empty and 0 here.
- `POST /chat/stream` — Server-Sent Events. The stream opens with a
  `: connected` comment line, which SSE clients ignore. Event names are `token`
  (`{"text": "..."}`), `tool_started` (`{"id": "call_1", "name": "get_weather", "arguments": null}`),
  `tool_finished` (`{"id": "call_1", "name": "get_weather", "result": null, "isError": false, "outcome": "Completed"}`,
  where `outcome` is `Completed`, `Failed`, `Rejected`, `Cancelled`, or `Unknown`),
  `completed` (same shape as the JSON response), and a terminal
  `error` event (below). The `token`, `tool_*` and `completed` bodies
  also carry the envelope `runId`, `eventId` (`runId:sequence`), `sequence` (from 0 in the
  run) and `schemaVersion` (2); see [docs/events.md](docs/events.md).
  Tool arguments and results stay on the
  server (`null`) by default; set `exposeToolPayloads = true` in
  `install(Kait)` to send them. `: heartbeat` comment lines are sent every
  15 seconds while waiting (`heartbeatInterval` in `install(Kait)`;
  set it to `null` to disable) so proxies do not kill idle streams.
  Client disconnect cancels the model call and any running tools.

### Conversation ids are not identity

The thread that history is stored under is derived from the
authenticated principal, never from the request body. The client's
`conversationId` only selects a conversation *within* that
principal: two users sending the same `conversationId` get isolated
histories, and guessing another user's `conversationId` reveals
nothing. Omitting `conversationId` is stateless; supplying one requires a
checkpointer or the run fails with `KAIT-E210`. This is the IDOR-safe shape: do not key history by a
client-supplied id alone, and do not derive `principalId` from a
request header or body field — return your authenticated principal's
stable id (user id, tenant + user, API-key id), or `null` when
unauthenticated, which returns `401`. Registration fails fast if no
`principalId` resolver is set (`KAIT-E226`); `allowAnonymous = true` opts into one
shared anonymous namespace for local single-user apps only. When a
principal id is unique only within a tenant, also set the experimental
`tenantOf = { call -> ... }` from the same authenticated session: every
built-in route then namespaces conversation and run ids under the
tenant too, and a request without a tenant is `401`.

### Errors

Failures return a structured body, with provider internals kept
server-side:

```json
{"error": {"type": "provider_error", "message": "The model provider request failed. Retry later.", "retryable": true, "code": "KAIT-E301"}}
```

Kait failures are mapped by their `KAIT-E*` code, which the body
carries in `code`. Chat route types: `bad_request` (400), `unauthorized` (401),
`rate_limited` (429), `provider_error` (502), `structured_output`
(502), `timeout` (504), `limit_exceeded` (422), `budget_exceeded`,
`guardrail_tripwire`, `model_refusal`, `answer_rejected` (422),
`tool_denied` (403), `unknown_outcome` and
`conversation_version_conflict` (409, both not retryable: a write may
already have happened, or another turn was saved first, so reconcile
or reload before sending again),
`tool_timeout` (504), `tool_error`, `checkpoint_failed`,
`configuration_error`, `kait_error`, and `internal_error` (500). The
experimental run routes add `execution_conflict`, `run_conflict` and
`run_cancelled` (409), `event_gap` (410), `not_found` (404) and
`run_capacity` (503, retryable). The full table, with which types are
retryable, is in [docs/ktor-errors.md](docs/ktor-errors.md); once a
write tool ran in the request, no failure is marked retryable. A 429
carries `Retry-After` when the provider gave a delay and a 503 always
does; once a run exists, the body names it in `runId`. On the stream route every run failure,
also one before any model call, arrives as the same body in the
terminal `error` event of a `200` response, instead of `completed`. A
request body over 1 MiB or a `message` over 100000 characters is
refused with `413` `payload_too_large` (`KAIT-E141`) before anything
runs; set `maxRequestBytes` and `maxMessageChars` in `install(Kait)`
to change them (experimental). Every built-in POST route answers
`415` unless the request's Content-Type is `application/json`. With
cookie-based authentication, also install Ktor's CSRF plugin
(`io.ktor:ktor-server-csrf`) around the routes. Rate limits stay with
your application (Ktor plugins or your gateway), as do CORS and TLS.

### Typed context and multiple agents

For `Agent<C>`, resolve the per-request context from the call:

<!-- snippet: kait-ktor/src/test/kotlin/dev/ryvn/kait/ktor/ReadmeKtorExampleTest.kt#install-with-context -->
```kotlin
install(Kait) {
    agentWithContext(agent) { call ->
        ChatContext(userId = call.principal<UserIdPrincipal>()!!.name)
    }
    principalId = { call -> call.principal<UserIdPrincipal>()?.name }
}
```

To serve several agents from one application, pass the agent at the
route instead: `kaitAgent(supportAgent, path = "/support")` or
`kaitAgent(billingAgent, context = { call -> context }, path = "/billing")`. The
installed `principalId` and heartbeat settings apply to every route.
Structured output over HTTP is your own route calling
`agent.invoke<MyType>(message, conversationId)` with the client's id
namespaced under the authenticated principal, for example by the
experimental `conversationIdFor(principal, conversationId)` (below);
there is no separate structured-output endpoint in v0.1.

### Writing your own route

Three public helpers (experimental, opt-in; see
[API stability](#api-stability)) give a route you write yourself the
same behaviour as `kaitAgent`, without `install(Kait)`:

- `conversationIdFor(principalId, conversationId)` namespaces the
  client's conversation id under the authenticated principal, exactly
  as the built-in routes do. A null or blank id returns null, a
  stateless turn with no saved history, never a shared default
  conversation; a blank `principalId` is rejected. With the plugin's
  `tenantOf` set, the routes also namespace it under the tenant, as
  `conversationIdFor(principalId, conversationId, tenant)` does.
- `writeAgentSse(flow, heartbeatInterval = 15.seconds, exposeToolPayloads = false) { chunk -> }`
  writes an `AgentEvent` flow as the same SSE events, `: heartbeat`
  comments, and terminal `error` event; you supply the write.
- `kaitHttpError(error)` returns the status and `KaitErrorResponse`
  the built-in routes send for a failure; unknown failures become a
  `500` with no internal detail.

<!-- snippet: kait-ktor/src/test/kotlin/dev/ryvn/kait/ktor/ReadmeKtorExampleTest.kt#support-routes -->
```kotlin
@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.ktor.ChatRequest
import dev.ryvn.kait.ktor.conversationIdFor
import dev.ryvn.kait.ktor.kaitHttpError
import dev.ryvn.kait.ktor.writeAgentSse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.auth.principal
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import io.ktor.utils.io.writeStringUtf8
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class Ticket(val category: String, val urgent: Boolean)

fun Route.supportRoutes(agent: SimpleAgent) {
    post("/support/classify") {
        val user = call.principal<UserIdPrincipal>()?.name
            ?: return@post call.respond(HttpStatusCode.Unauthorized)
        val request = Json.decodeFromString<ChatRequest>(call.receiveText())
        try {
            val ticket = agent.invoke<Ticket>(
                request.message,
                conversationIdFor(user, request.conversationId),
            )
            call.respondText(Json.encodeToString(ticket), ContentType.Application.Json)
        } catch (e: KaitException) {
            val (status, body) = kaitHttpError(e)
            call.respondText(Json.encodeToString(body), ContentType.Application.Json, status)
        }
    }
    post("/support/stream") {
        val user = call.principal<UserIdPrincipal>()?.name
            ?: return@post call.respond(HttpStatusCode.Unauthorized)
        val request = Json.decodeFromString<ChatRequest>(call.receiveText())
        val events = agent.stream(request.message, conversationIdFor(user, request.conversationId))
        call.response.header(HttpHeaders.CacheControl, "no-cache")
        call.respondBytesWriter(ContentType.Text.EventStream) {
            writeAgentSse(events) { chunk ->
                writeStringUtf8(chunk)
                flush()
            }
        }
    }
}
```

Register it inside `authenticate { supportRoutes(agent) }`. On the
stream, a failure after the `200` arrives as the terminal `error`
event, so only the JSON route needs `kaitHttpError`. Request
validation is yours: the built-in routes also reject a blank
`message` and a `conversationId` over 128 characters.

## Production controls

Opt in to each control in the builder; [docs/production.md](docs/production.md) has the full contract.

- **Budgets:** `budgetMiddleware` and `withBudget { }` set a soft ceiling on tokens or cost, checked before each model call and charged after it, so every call already in flight when the limit is crossed completes (the overshoot is bounded by the calls in flight, one call when they are sequential); it is kept in memory per process, so another process starts from zero (your wallet has been warned), for one run or several invokes together ([details](docs/production.md#cost-and-content-guardrails)).
- **Call limits:** `modelCallLimitMiddleware(maxModelCalls)` and `toolCallLimitMiddleware(maxToolCalls)` stop runaway loops ([details](docs/production.md#advanced-middleware-hooks)).
- **Guardrails:** `inputGuardrailMiddleware` and `outputGuardrailMiddleware` fail the run when your check trips ([details](docs/production.md#cost-and-content-guardrails)).
- **Tool timeouts and output limits:** `toolTimeoutMiddleware` and `toolOutputLimitMiddleware` bound each tool call and the result the model sees ([details](docs/production.md#tool-timeouts-output-limits-and-write-checks)).
- **Run observability:** `listenerMiddleware` reports every model call, tool call, and run end to your `AgentListener`; in an experimental run scope the listener also sees the scope's start and end, under the scope's run id ([details](docs/production.md#run-observability)).
- **Summarization:** `summarizationMiddleware` replaces older history with one summary from a model you pass ([details](docs/production.md#long-conversations)).
- **Custom hooks:** `beforeAgent`, `beforeModel`, `wrapModelCall`, `wrapToolCall`, `afterModel`, `afterAgent`, and the observer `onToolRejected` cover anything else ([details](docs/production.md#advanced-middleware-hooks)).

## Testing without an API key

<!-- illustrative: Gradle dependency block; versions come from the release, not from a compiled source. -->
```kotlin
dependencies {
    testImplementation("io.github.ryvn-dev:kait-test:0.1.0-alpha.1")
}
```

<!-- snippet: kait-test/src/test/kotlin/dev/ryvn/kait/test/ReadmeExamplesTest.kt#fake-model -->
```kotlin
import dev.ryvn.kait.test.FakeModel

val agent = createAgent {
    model = FakeModel.scripted("Hello from the fake model.")
}

val result = agent.invoke("Hi")
assertEquals("Hello from the fake model.", result.text)
```

`FakeModel` can also script tool calls, streaming chunks, and errors, so the
full agent loop — middleware included — is testable offline.

## Examples

Eleven small apps under `examples/`, each one file of application code
plus tests that run on `FakeModel`. With `OPENAI_API_KEY` set they call
a real model; without it they say so and fall back to a fake one,
except `approval-ktor-postgres`, whose model is always scripted.

- [`ktor-chat`](examples/ktor-chat) — a Ktor chat endpoint with one
  tool behind Basic auth, so every user gets their own history.
- [`structured-output`](examples/structured-output) — `invoke<T>()`
  into a data class, and what the caller gets when the output stays invalid.
- [`fake-model-testing`](examples/fake-model-testing) — testing an
  agent offline: tool loop, tool error, provider failure, streaming events.
- [`ktor-streaming-middleware`](examples/ktor-streaming-middleware) —
  an SSE order assistant with a budget, a tool timeout, and a cancel
  tool only admins may run.
- [`plan-and-execute`](examples/plan-and-execute) — plan-and-execute as
  one plain Kotlin function: typed plan, gated write tool, bounded
  replanning, one shared budget.
- [`evaluate-then-grow`](examples/evaluate-then-grow) — Labs concept
  reproduction of DAGent evaluate-then-grow planning in plain Kotlin,
  with a fixed-plan baseline and tool-call counts (not the paper's
  training or benchmark results).
- [`react-chat`](examples/react-chat) — a local demo (no login;
  not for deployment) of a ReAct chat API with a frontend: streaming answer, visible model/tool steps,
  run snapshot, and a human approval prompt before a write tool
  executes.
- [`booking`](examples/booking) — a booking agent whose write tool
  books only the offer the user confirmed, keyed by the intent id.
- [`durable-approval`](examples/durable-approval) — a payout that
  waits for a human approval and survives restarts, on the
  experimental execution store. Surviving restarts needs the JDBC
  store in `kait-store-jdbc`, which is not yet on Maven Central.
- [`ktor-two-tenant`](examples/ktor-two-tenant) — one agent served to
  two tenants over Ktor, with a test kit for the tenant boundary.
- [`approval-ktor-postgres`](examples/approval-ktor-postgres) — a Ktor
  service whose agent pauses for a person before a booking, on the
  experimental turn routes and the JDBC execution store (SQLite or
  PostgreSQL), decided by a second person and resumed after a restart;
  two demo principals, no authentication of its own.

```bash
./gradlew :examples:ktor-chat:run
./gradlew :examples:ktor-chat:test
```

## Live test example

`examples/live-test` runs invoke, streaming, tool calling, and structured
output against a real endpoint:

```bash
OPENAI_API_KEY=... ./gradlew :examples:live-test:run
```

It reads `KAIT_MODEL` (default `gpt-6-luna`), `KAIT_API`
(`chat` by default, or `responses`), `OPENAI_BASE_URL`, and
`HTTPS_PROXY` from the environment. The same probe runs against
either API.

## Coming from LangChain (Python)?

| LangChain (Python) | Kait (Kotlin) |
|---|---|
| `create_agent(model=..., tools=..., system_prompt=...)` | `createAgent { model = ...; tools { ... }; systemPrompt = ... }` |
| `@tool` decorator | `readTool<Input>("name", "description") { ... }` |
| `AgentMiddleware` subclass, sync + async twins | `AgentMiddleware` interface, suspend hooks only |
| `@before_model` etc. decorators | `middleware { beforeModel { ... } }` lambdas |
| state dict patches / `Command` | immutable `AgentState`, return the new state |
| `response_format=` | `agent.invoke<T>(...)` |
| checkpointer + `thread_id` | `checkpointer = ...` + `conversationId` |
| compiles to a LangGraph graph | a plain coroutine loop you can read in one sitting |

## When to use Kait — and when not to

Use Kait when you are building a Kotlin backend (Ktor or any JVM
service) and want an agent loop with tools, middleware, streaming,
and structured output, with minimal dependencies. It fits chatbots,
internal copilots, and structured extraction from LLM replies.
Hosting Kait inside another framework is experimental (one
unpublished Koog proof, above), so do not pick it today for that.

Do not use Kait (yet) when you need: a large catalog of prebuilt
integrations (vector stores, document loaders, chains) — LangChain4j
has far more today; deep Spring integration — Spring AI is built for
that; graph-based multi-agent orchestration — not in v0.1; a stable
human-in-the-loop pause and resume inside the agent loop — it exists
but is experimental (`start` and `resume`; a plain Kotlin run scope
can wait for approval with the experimental `callAfterApproval`); or a
stable 1.0 API — Kait is pre-release and the API may still change.

| | Kait | LangChain4j | Spring AI | Koog |
|---|---|---|---|---|
| Language style | Kotlin-native DSL, coroutines | Java-first, annotations | Java/Spring idioms | Kotlin, graph DSL |
| Framework coupling | Ktor-first; hosting in another framework experimental (proof only) | None | Spring | None |
| Agent model | `createAgent` + middleware hooks | AI services / agents | ChatClient + advisors | Strategy graphs |

## FAQ

**Is there a LangChain for Kotlin?** Kait is a Kotlin-native
toolkit built on coroutines, `Flow`, and DSLs. It is an
independent project, not affiliated with LangChain.

**How do I build a chatbot with Ktor and an LLM?** Install the
`kait-ktor` plugin (`install(Kait) { agent = ...; principalId = ... }`)
and register `kaitAgent("/chat")` inside your `authenticate` block.
You get a JSON endpoint and an SSE streaming endpoint; conversation
history is namespaced under the authenticated principal, heartbeats
keep proxies from killing idle streams, and client disconnect
cancels the model call and running tools.

**How do I get structured output from an LLM in Kotlin?** Define a
`@Serializable` data class and call `agent.invoke<MyType>(prompt)`.
The JSON schema is generated from the class, sent to providers that
support native structured output, described in the prompt for those
that do not, and the reply is parsed and validated, with one
error-feedback retry.

**Does Kait work with Ollama or other local models?** Yes — the
provider module speaks the OpenAI-compatible Chat Completions API
by default; set `baseUrl` to the API root including `/v1`. Ollama is
live-checked; vLLM, OpenRouter and other servers are untested (see
[docs/limitations.md](docs/limitations.md)). For OpenAI keys
that grant only the Responses API, pass `api = OpenAiApi.Responses`.
Provider-specific options (for example `reasoningEffort` or arbitrary
`extraBody` fields) live in the provider module and do not leak into
core types. Each top-level `extraBody` field replaces the whole field
Kait sets by default, such as `tool_choice`, `temperature`,
`reasoning` or `stream_options` (whose `include_usage` reports
streamed usage to budgets); `model`, `stream` and `messages`/`input`
are always Kait's, and `tools` and the structured-output format are
Kait's whenever the request has them. Examples default to `gpt-6-luna`; Luna tool calling
on Chat Completions needs `reasoningEffort = "none"`, which the
runnable examples set; the experimental `ReasoningEffort` lists the
values (`reasoningEffort = ReasoningEffort.None`). Beyond the OpenAI shapes, the provider tolerates
exactly these variations, each covered by a recorded-response test:
message content as a list of parts (the `text` parts joined in order,
other types skipped; a Responses message content given as a string);
token counts in another integral notation (`12.0`, `"12"`, `1.2e1`),
with usage that lacks a count or has a negative or fractional one
reported as unknown, so budgets estimate the call; a streamed tool-call
delta without `index`; a tool-call id and name repeated in every delta;
tool calls with `finish_reason: "stop"`; `[DONE]` without a finish
reason; and a Responses `response.completed` or `response.incomplete`
without output items after text or calls were streamed. Any other
deviation is a `ProviderException` (KAIT-E301) or is passed through as
documented in [docs/limitations.md](docs/limitations.md). Live-checked servers are OpenAI (Responses API) and Ollama (Chat
Completions); vLLM, OpenRouter and every other server are untested.

**Is it production-ready?** Not yet: pre-release, API may change
before 1.0. The defaults are production-shaped (bounded steps,
timeout, retries with jittered backoff, parallel tool calls,
cancellation-safe hooks), and the core is reflection-free, but treat
v0.1 as early-adopter software.

**Is Kait designed for coding agents?** Yes — agent experience (AX)
is a design target alongside developer experience: typed context,
typed tools/outputs, middleware contracts with documented authority
tiers, bounded retries and budgets, idempotency keys on tool calls,
offline `FakeModel` tests, diagnostics that name the fix, write
tools that do not compile without an `allow` check, standardized
`KAIT-E*` error codes, and an
experimental agent manifest (`agent.manifestJson()`, opt-in).
Whether weaker coding agents succeed more often with this surface
— Time to First Correct Agent, including follow-up changes — is
being measured, not claimed; see Roadmap.

**How fast is it?** Framework overhead is measured against LangChain
Python and TypeScript with fake models (no API calls) in
`benchmarks/`; the methodology is documented there. Numbers will be
published once they are reproduced on a quiet machine — with a real
model call, provider latency dominates end-to-end time regardless of
framework.

## API stability

Library modules compile with Kotlin `explicitApi()`, so every public
declaration is deliberate. APIs marked `@ExperimentalKaitApi` may
change before 1.0 and require opt-in
(`@OptIn(ExperimentalKaitApi::class)`). That currently covers: the
runtime seam (`AgentSpec`, `AgentRuntime`,
`runtime.createAgent { }`, `KaitRuntime`, `AgentCalls`,
subclassing `Agent`); `maxReasks`, `streamOnlyAcceptedText`, `clock`,
`ModelTurn.reask`, subclassing `KaitRun`, `KaitRun.attributes` and
`KaitRun.callModel`; the manifest (`manifest()` / `manifestJson()`),
`invokeStructuredOutput`, `stream(..., runId)`, and `runScope`;
`StructuredOutput`, `StructuredCheck`, and `RunBudget`; content parts
and event envelopes (`ContentPart.toJson`, `contentPartFromJson`,
`AgentEvent.Custom`, `encodeAgentEvent` / `decodeAgentEvent`,
`AgentEventStamper`); the ports and gated tools
(`ExecutionGuarantees`, `ModelPort`, `ToolPort`, `asUnmanagedPort`,
`ToolRestriction`, `Tool.admit`, `ToolAdmission`, `ManagedTool`,
`buildManaged`, `externalTool`, `addAll`); the run scope
(`KaitRunScope`, `childScope`, `durableStep`, `callAfterApproval`,
`withDeadline`, `ApprovalCall`, `DurableStepFailedException`);
approval in the agent loop (`requireApproval`, `ToolApproval`,
`Tool.approval`, `executionStore`, `start`, `resume`, `streamTurn`,
`streamResume`, `decide`, `pendingApprovals`, `pendingApprovalsFor`,
`decideAsApprover`, `approvalByReference`, `finishExpiredTurns`, `Turn`, `TurnEvent`, `TurnOwner`,
`PendingApproval`, `ApprovalDecision`, `WriteCallRecorder`); the
conversation and execution stores and their record, conflict, and
hash types, the in-memory and JDBC store implementations,
`ConversationStoreCheckpointer`, and `ExecutionStoreContract`; the run
registry (`RunRegistry` and its conflict, gap, and cancellation
exceptions); the Ktor helpers (`conversationIdFor`, `writeAgentSse`,
`kaitHttpError`, `kaitRuns`, `runIdFor`, `kaitTurns`, `turnOwnerFor`, `turnRunIdFor`, `tenantOf`); and the MCP adapter
(`mcpTools`, `Server.kaitTools`).
Everything else is the stable surface; experimental APIs graduate by
removing the annotation in a release note, never silently.

## MCP tools (experimental)

`kait-mcp` builds on the official MCP Kotlin SDK; Kait does not
reimplement the protocol. Import tools from a connected MCP client —
external metadata is not authorization, so a tool counts as read-only
only when your code lists it in `readOnly`; every other imported tool
is a write tool gated by your `allow` check, denying by default:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/mcp/McpImport.kt#mcp-import -->
```kotlin
@OptIn(ExperimentalKaitApi::class)
suspend fun bookingAgent(client: Client, model: ChatModel): Agent<Unit> {
    val imported = mcpTools<Unit>(
        client,
        expose = setOf("search_hotels", "create_booking"),
        readOnly = setOf("search_hotels"),
    ) { name, arguments, _ -> ToolDecision.Deny("confirm first: $name") }
    return createAgent {
        this.model = model
        tools { addAll(imported) }
    }
}
```

An imported write sends its Kait idempotency key (`sha256:` and the
hex SHA-256 of the tool's operation id, so the run id never reaches
the server) in the `tools/call` request's `_meta` under
`dev.ryvn.kait/idempotencyKey`, a Kait convention and not part of MCP,
so the server deduplicates a repeated write only if it reads that
key; read calls send none. Export works the other way:
`server.kaitTools(context) { readTool(...); writeTool(...) }`
registers the same gated tools on an MCP `Server`, and a denied
write returns an MCP error result without executing. An exported
write declared with `WriteRepeat.NewWrite` gets a new key on every
MCP call, so declare a derived key when clients may retry.
Transport setup, OAuth, and tenant scoping stay with your application
and the SDK; `kait-mcp` is experimental and unpublished for the alpha:
it is not part of the default `kait` artifact and no `kait-mcp`
artifact is published with the alpha release.

## Modules

| Module | What it is |
|---|---|
| `kait` | Default dependency: `kait-core`, `kait-middleware`, and `kait-openai` in one artifact, no code of its own |
| `kait-api` | Contracts: agent, model, tool, middleware, store and error types; `kait-core` brings it in. Providers, middleware and stores depend on it alone |
| `kait-core` | `createAgent`, middleware hooks, tools, state, checkpointer interface, retry, call limits, budget, write checks, in-memory stores; turns that pause for a person's approval (`start`, `decide`, `resume`; opt-in, may change before 1.0, see [API stability](#api-stability)) |
| `kait-middleware` | Optional middleware: guardrails, tool timeouts and output limits, run listeners, summarization |
| `kait-openai` | OpenAI provider: Chat Completions (OpenAI-compatible servers) and Responses API modes |
| `kait-ktor` | Ktor plugin: JSON + SSE chat routes, auth-namespaced history; turn routes (`kaitTurns`) and run observation routes (`kaitRuns`), both opt-in and subject to change before 1.0 |
| `kait-mcp` | Experimental MCP adapter (official Kotlin SDK): import external MCP tools as gated Kait tools, export Kait tools to an MCP server. Experimental and unpublished for the alpha; not in the default `kait` artifact |
| `kait-store-jdbc` | Experimental JDBC stores (SQLite, PostgreSQL): `JdbcConversationStore` behind the versioned `ConversationStore` port and `JdbcExecutionStore` for runs, durable steps and approvals, so a paused turn resumes after a restart. Not in the default `kait` artifact; bring your own JDBC driver. Not yet on Maven Central: 0.1.0-alpha.1 does not include it, the next release publishes it ([stores](docs/stores.md)) |
| `kait-test` | `FakeModel` for offline tests; `ExecutionStoreContract` (opt-in) for authors of an execution store |

On the Java module path each published jar is an automatic module with a
fixed name: `kait` is `dev.ryvn.kait`, the others `dev.ryvn.kait.<suffix>`
(`kait-api` is `dev.ryvn.kait.api`, `kait-core` is `dev.ryvn.kait.core`, and
so on), declared as `Automatic-Module-Name` in the jar manifest.

## Requirements

- Java 17 bytecode; the release gates run on JDK 21 (`preflight`) and
  JDK 17 (`rehearseRelease`)
- Kotlin in your build: Oldest consumer Kotlin tested: 2.2.0 (the quickstart
  compiles and runs with it). Kait is built and tested with 2.5.0; other
  versions are not checked by the gate.
- Gradle (Kotlin DSL recommended)

See [docs/compatibility.md](docs/compatibility.md) for what is tested
and what the API promises.

## Documentation

- [docs/guarantees.md](docs/guarantees.md): each guarantee about tool
  calls, approvals, stores and errors, where it is enforced, the tests
  that exercise it, its evidence level, and what it leaves out.
- [docs/production.md](docs/production.md): middleware hooks, budgets,
  guardrails, tool limits, observability, and long conversations.
- [docs/stores.md](docs/stores.md): the experimental conversation and
  execution stores, in memory and over JDBC.
- [docs/durable-steps.md](docs/durable-steps.md): experimental durable
  steps that record work before it runs and never repeat it.
- [docs/events.md](docs/events.md): the streamed event envelope,
  ordering, de-duplication, and schema versions.
- [docs/ktor-errors.md](docs/ktor-errors.md): how `kait-ktor` maps
  errors to HTTP responses.
- [docs/compatibility.md](docs/compatibility.md): tested JDK and Kotlin
  versions, stable and experimental API, how breaking changes are
  announced.
- [docs/limitations.md](docs/limitations.md): what Kait does not do in
  this release.
- [docs/acceptance-scenarios.md](docs/acceptance-scenarios.md): the
  runtime scenarios and the tests that track them.
- API reference: run `./gradlew apiDocs` and open
  `build/api-docs/index.html`.

## Roadmap

Shipped: `createAgent`, six middleware hooks, typed read and
write tools, the tool-call gate, structured output, streaming,
dynamic system prompts, tool retry in the tool contract, typed
model refusals, standardized error codes, an experimental
agent manifest, in-memory checkpointer, OpenAI provider
(Chat Completions and Responses), Ktor integration, production
middleware, and a fake model for tests. Alpha, on Maven Central as
`0.1.0-alpha.1`.

On main, not released yet, all experimental: approval by a person in
the main agent loop (`start`, `decide`, `resume` and their streaming
forms; the turn pauses, is saved in the execution store and resumes
after a restart), with each approval bound to one call, one person
and an expiry; `kaitTurns` routes for it in `kait-ktor`; one
transition table for every tool call
([tool call states](docs/tool-operation-states.md)); and
`kait-store-jdbc` as a published module. What each of these
guarantees, and the tests behind it, is in
[Guarantees](docs/guarantees.md).

Checked in, as a model of the design: the tool call state machine,
with the properties that an unauthorised write never reaches its
handler, an approval never authorises a different call, arguments
other than the ones its approver approved, or the same call twice,
the expiry sweep finishes only runs whose approvals expired, a confirmed write is not run again on resume, and an
unknown outcome is never retried automatically. See
[verification/](verification/README.md) for bounds and assumptions.
Next, not shipped: tying those results to the Kotlin code by
conformance tests that replay traces of the runtime into the model.

Also being measured: Time to First
Correct Agent — a booking-agent benchmark in five stages (mock
search agent; parallel multi-source search with bounded
concurrency; multi-turn date changes; confirmed, idempotent
booking creation; Ktor SSE with error recovery and redaction),
run with coding agents on Kait and on other frameworks with their
full official docs, skills, and templates, scoring compile and
first-test success, repair rounds, framework boilerplate, and
tool-contract violations at each stage. Also measured: whether
plain Kotlin coroutines already express multi-agent orchestration
(`experiments/no-dsl-orchestration`) and how many decisions the
common Ktor scenario requires. New public concepts wait for those
results; runtime correctness fixes and labelled recipes/labs work
proceed in parallel, and anything touching real writes must pass
the core safety contracts first.

Roadmap, not shipped: ready-made strategies beyond the built-in
loop (plan-and-execute, reflection, supervisor), memory and RAG
components, a recipe registry, task-oriented coding-agent skills,
a capability manifest of absent features, and labs research
implementations. Do not generate code using them yet.

Explicit non-goals for core: RAG catalogs, dozens of providers or
integrations, vector stores, graph designers, hosted UI.

## Contributing

Issues and pull requests are welcome. If you are new, look for issues labeled
`good first issue`.

## License

Apache License 2.0. See [LICENSE](LICENSE).
