# Kait — Kotlin AI Toolkit

*Pronounced "kite".*

Kait is a lightweight agent toolkit for Kotlin backends. If you know
LangChain's `create_agent` in Python, you already know Kait: a model, tools,
a system prompt, and middleware hooks around every step of the agent loop —
rebuilt the Kotlin way, with coroutines, `Flow`, DSLs, and data classes.
No Kait-specific tool annotations, no runtime reflection, no graph
runtime, no framework lock-in. (`@Serializable` data classes are the
one annotation you write.)

> **Status:** pre-release. Kait is under active development, not yet
> published to Maven Central, and the API may change before 1.0.
> Coordinates below show the intended 0.1 artifacts. Feedback is very
> welcome.
>
> Kait is an independent project, not affiliated with LangChain.

## Why Kait?

The JVM already has capable AI frameworks, but they tend to be Java-first,
Spring-bound, or heavy. Kait is for Kotlin developers who want an agent in
their backend without adopting a whole new programming model:

- **Familiar shape.** `createAgent { model; tools; systemPrompt; middleware }`
  mirrors the mental model Python developers already have, so concepts
  transfer instead of being relearned.
- **Kotlin-native.** `suspend` hooks (one async form, not sync/async twins),
  `Flow` streaming, immutable state, `@Serializable` data classes for tool
  inputs and structured outputs.
- **Lightweight.** The core depends only on coroutines and
  kotlinx.serialization. Providers and integrations are separate modules —
  you only pull in what you use.
- **Framework-agnostic core, Ktor-first integration.** Use Kait from any JVM
  backend; a Ktor plugin with ready-made agent endpoints is planned
  for 0.1.
- **Testable.** A fake model ships with the toolkit, so your tests never need
  a network connection or an API key.

## Quickstart

Add the OpenAI provider. It speaks Chat Completions by default (OpenAI,
Ollama, vLLM, OpenRouter, and other OpenAI-compatible endpoints) and
the OpenAI Responses API when you opt in with `api = OpenAiApi.Responses`
— use that when a key or organisation policy grants only the Responses
API (`401 Missing scopes: model.request` on Chat Completions is the
tell). Responses requests send `store = false` by default; Kait owns
the history.

```kotlin
dependencies {
    implementation("io.github.ryvn-dev:kait-openai:0.1.0")
}
```

Create an agent:

```kotlin
import dev.ryvn.kait.createAgent
import dev.ryvn.kait.openai.openAi

val agent = createAgent {
    model = openAi(
        apiKey = System.getenv("OPENAI_API_KEY"),
        model = "gpt-4o-mini",
    )
    systemPrompt = "You are a helpful assistant."
}

suspend fun main() {
    val result = agent.invoke("Explain coroutines in one sentence.")
    println(result.text)
}
```

Stream tokens and tool events as they happen:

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
| `retries` (429 / 5xx / network, jittered backoff) | 3 | `retries = 0` to disable |
| `maxParallelTools` (tool calls per step, order preserved) | 8 | `maxParallelTools = 1` for sequential |

Tool errors are fed back to the model instead of failing the request
(set `throwOnToolError = true` to change that). That includes
malformed tool-argument JSON from the provider: the tool is never
executed with invented input; the model receives an error result and
can call again with valid arguments.

If the provider truncates output (`finishReason = LENGTH`), plain
`invoke` returns the partial text with `result.finishReason ==
FinishReason.LENGTH` — check it before treating the text as complete.
A tool call truncated mid-flight is not executed; the model gets an
error result instead.

Streaming failure contract: `agent.stream(...)` throws a typed
`KaitException` (for example `ProviderException`, or
`KaitTimeoutException` when the invoke timeout fires) from the flow
if the provider fails, including mid-stream and on a stream that
ends before its terminal marker; `AgentEvent.Completed` is emitted
only on success, and its `finishReason` may be `LENGTH` for
truncated output. Retries never replay a streaming model call after
the first chunk has been emitted — tokens already delivered cannot
be retracted, so a mid-stream failure surfaces instead of
duplicating text. Exceptions thrown by your collector propagate
as-is and are not retried. Tool errors are `ToolFinished` events
with `isError = true`, not throws, unless `throwOnToolError` is
set. Cancelling the collecting coroutine (for example on client
disconnect) cancels the model stream and any running tools;
`afterAgent` hooks still run to completion for cleanup, so keep
them fast. The default provider HTTP client sets no engine request
timeout, so the invoke `timeout` above is the governing deadline;
an injected client's own timeouts are yours to configure.

## Tools

The JSON schema is generated from your data class — you never write it by
hand:

```kotlin
@Serializable
data class WeatherInput(val city: String)

val agent = createAgent {
    model = openAi(apiKey = System.getenv("OPENAI_API_KEY"), model = "gpt-4o-mini")
    systemPrompt = "You are a helpful assistant."

    tools {
        tool<WeatherInput>("get_weather", "Get the current weather for a city") { input ->
            weatherService.current(input.city)
        }
    }
}

val result = agent.invoke("What's the weather in Taipei?")
// Kait calls get_weather, feeds the result back to the model,
// and returns the final answer.
```

## Middleware

Middleware hooks into every step of the agent loop — the same six hooks as
LangChain's `create_agent`, as plain suspend lambdas:

```kotlin
val agent = createAgent {
    model = openAi(apiKey = System.getenv("OPENAI_API_KEY"), model = "gpt-4o-mini")
    systemPrompt = "You are a helpful assistant."
    tools { /* ... */ }

    middleware {
        // Once per run, before the loop starts.
        beforeAgent { state ->
            state.copy(messages = state.messages.takeLast(20))
        }

        // Before every model call. Return the (possibly updated) state.
        beforeModel { state ->
            logger.info("step ${state.step}, ${state.messages.size} messages")
            state
        }

        // Around every model call. Swap models, retry, fall back, cache.
        wrapModelCall { request, handler ->
            handler(request.copy(model = if (request.step == 0) strongModel else cheapModel))
        }

        // Around every tool execution. Approve, audit, retry, redact.
        wrapToolCall { request, handler ->
            auditLog.record(request.name, request.arguments)
            handler(request)
        }

        // After every model response.
        afterModel { state -> state }

        // Once per run, after the loop ends.
        afterAgent { state ->
            metrics.record(state.usage)
            state
        }
    }
}
```

Ordering follows the convention you would expect: `before*` hooks run in
registration order, `after*` hooks in reverse, and `wrap*` hooks nest with
the first registered outermost.

For reusable middleware, implement the `AgentMiddleware` interface instead —
every hook has a no-op default, so you override only what you need:

```kotlin
class AuditMiddleware : AgentMiddleware<Unit> {
    override suspend fun wrapModelCall(
        request: ModelRequest,
        context: Unit,
        handler: suspend (ModelRequest) -> ModelResponse,
    ): ModelResponse {
        val started = System.nanoTime()
        val response = handler(request)
        metrics.recordModelCall(System.nanoTime() - started, response.usage)
        return response
    }
}
```

Built-in middleware ships as factory functions, each tied to a
production need: `retryMiddleware()` (429/5xx/network retries with
jittered backoff — already on by default via `retries`; never
replays a stream after its first chunk),
`modelCallLimitMiddleware(limit)` (cost guardrail; counts every
model-call attempt, including retries, per run), and
`toolCallLimitMiddleware(limit)` (runaway-loop guardrail; counted
per run, so one shared instance is safe across concurrent
requests). Register them with `middleware { use(retryMiddleware()) }`.

State returned by hooks is honored: an `afterModel` hook that
rewrites the assistant message controls the result text and which
tool calls execute (removing tool calls blocks them, with no orphan
tool results), and an `afterAgent` replacement is what `invoke`
returns, `Completed` carries, and history saves. One caveat:
streamed `Token` events are already delivered before `afterModel`
runs, so redaction there cannot retract them — redact in
`wrapModelCall` or buffer tokens if the client must never see the
original text.

## Typed per-request context

One agent instance should serve every request. Pass per-run context —
user, tenant, request id — as a typed value instead of closing over
request state in tools and hooks:

```kotlin
data class RequestContext(val userId: String, val tenantId: String)

val agent = createAgent<RequestContext> {
    model = openAi(apiKey = System.getenv("OPENAI_API_KEY"), model = "gpt-4o-mini")
    tools {
        tool<AccountInput>("lookup_account", "Look up an account") { input, context ->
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
val result = agent.invoke(message, threadId = sessionId, context = RequestContext(userId, tenantId))
```

Context is passed per call, reaches every tool and hook, and is never
stored in agent state or conversation history. Without
`createAgent<Ctx>`, everything works exactly as in the quickstart.

## Structured output

Ask for your data class back, validated:

```kotlin
@Serializable
data class Sentiment(val label: String, val score: Double)

val sentiment = agent.invoke<Sentiment>("Classify: 'Kotlin makes me happy'")
println(sentiment.label) // "positive"
```

The JSON schema is sent natively (`response_format` on Chat
Completions, `text.format` on Responses) and also described in the
prompt; if an endpoint rejects the native format with a 400, Kait
retries once with the prompt schema only. If the reply cannot be
parsed, Kait retries once with the parse error fed back to the
model, then throws `StructuredOutputException`. The repair attempt
shares the invoke `timeout` and the same-`threadId` lock; it is a
second run of the loop, so tools from the first attempt can run
again — keep structured-output tools idempotent. If the provider truncates the
reply (`finishReason = LENGTH`), Kait throws
`StructuredOutputException` immediately — truncated JSON is never
returned as a successful value; raise the provider max output
tokens or shorten the prompt.

## Conversation memory

Pass a `threadId` and a checkpointer, and history persists across calls:

```kotlin
val agent = createAgent {
    model = openAi(apiKey = System.getenv("OPENAI_API_KEY"), model = "gpt-4o-mini")
    checkpointer = InMemoryCheckpointer()
}

agent.invoke("My name is Ryvn.", threadId = "user-42")
val result = agent.invoke("What's my name?", threadId = "user-42") // remembers
```

Concurrent runs on the same `threadId` are serialized per agent
instance, so history stays coherent — including across a structured
output repair attempt; runs on different threads proceed in
parallel. Waiting for a busy thread counts toward the invoke
`timeout`. If saving history fails after a run completes,
Kait throws `CheckpointException` with the finished answer attached
as `exception.result` instead of silently losing it.

## Ktor integration (planned for 0.1, not yet implemented)

```kotlin
dependencies {
    implementation("io.github.ryvn-dev:kait-ktor:0.1.0")
}
```

```kotlin
fun Application.module() {
    install(Kait) {
        agent = createAgent {
            model = openAi(apiKey = System.getenv("OPENAI_API_KEY"), model = "gpt-4o-mini")
            systemPrompt = "You are a helpful assistant."
        }
    }
    routing {
        kaitAgent("/chat")
    }
}
```

This registers:

- `POST /chat` — JSON in, JSON out: `{"message": "...", "threadId": "..."}`
  → `{"text": "...", "usage": {...}}`
- `POST /chat/stream` — Server-Sent Events for tokens and tool events.

Authentication is left to your application, where it belongs.

## Testing without an API key

```kotlin
dependencies {
    testImplementation("io.github.ryvn-dev:kait-test:0.1.0")
}
```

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
| `@tool` decorator | `tool<Input>("name", "description") { ... }` |
| `AgentMiddleware` subclass, sync + async twins | `AgentMiddleware` interface, suspend hooks only |
| `@before_model` etc. decorators | `middleware { beforeModel { ... } }` lambdas |
| state dict patches / `Command` | immutable `AgentState`, return the new state |
| `response_format=` | `agent.invoke<T>(...)` |
| checkpointer + `thread_id` | `checkpointer = ...` + `threadId` |
| compiles to a LangGraph graph | a plain coroutine loop you can read in one sitting |

## When to use Kait — and when not to

Use Kait when you are building a Kotlin backend (Ktor or any JVM
service) and want an agent loop with tools, middleware, streaming,
and structured output, with minimal dependencies and no framework
lock-in. It fits chatbots, internal copilots, and structured
extraction from LLM replies.

Do not use Kait (yet) when you need: a large catalog of prebuilt
integrations (vector stores, document loaders, chains) — LangChain4j
has far more today; deep Spring integration — Spring AI is built for
that; graph-based multi-agent orchestration or human-in-the-loop
resume — planned, not in v0.1; or a stable 1.0 API — Kait is
pre-release and the API may still change.

| | Kait | LangChain4j | Spring AI | Koog |
|---|---|---|---|---|
| Language style | Kotlin-native DSL, coroutines | Java-first, annotations | Java/Spring idioms | Kotlin, graph DSL |
| Framework coupling | None in core, Ktor-first | None | Spring | None |
| Agent model | `createAgent` + middleware hooks | AI services / agents | ChatClient + advisors | Strategy graphs |
| Status (Dec 2026) | Pre-release, v0.1 in development | Mature, large ecosystem | Mature within Spring | JetBrains; new features paused per JetBrains' 2026 announcement |

## FAQ

**Is there a LangChain for Kotlin?** LangChain4j targets the JVM with
a Java-style API. Kait is a Kotlin-native toolkit modeled on
LangChain Python's `create_agent` + middleware design, rebuilt with
coroutines, `Flow`, and DSLs. It is an independent project, not
affiliated with LangChain.

**How do I build a chatbot with Ktor and an LLM?** Create one agent
with `createAgent<RequestContext>`, pass user/tenant context per
request, keep conversation history with a checkpointer keyed by
session id, and stream `agent.stream(...)` events to the client as
SSE or WebSocket frames. Cancelling on client disconnect propagates
to the model call.

**How do I get structured output from an LLM in Kotlin?** Define a
`@Serializable` data class and call `agent.invoke<MyType>(prompt)`.
The JSON schema is generated from the class, sent to providers that
support native structured output, described in the prompt for those
that do not, and the reply is parsed and validated, with one
error-feedback retry.

**Does Kait work with Ollama or other local models?** Yes — the
provider module speaks the OpenAI-compatible Chat Completions API
by default, so Ollama, vLLM, OpenRouter, and similar endpoints work
by setting `baseUrl`. For OpenAI keys that grant only the Responses
API, pass `api = OpenAiApi.Responses`. Provider-specific options
(for example `reasoningEffort` or arbitrary `extraBody` fields)
live in the provider module and do not leak into core types.
`extraBody` overrides optional fields such as `tool_choice` and
`temperature`; structural fields (`model`, `messages`/`input`,
`tools`, the structured-output format) are reserved and always
written by Kait.

**Is it production-ready?** Not yet: pre-release, API may change
before 1.0. The defaults are production-shaped (bounded steps,
timeout, retries with jittered backoff, parallel tool calls,
cancellation-safe hooks), and the core is reflection-free, but treat
v0.1 as early-adopter software.

**How fast is it?** Framework overhead is measured against LangChain
Python and TypeScript with fake models (no API calls) in
`benchmarks/`; the methodology is documented there. Numbers will be
published once they are reproduced on a quiet machine — with a real
model call, provider latency dominates end-to-end time regardless of
framework.

## Modules

| Module | What it is |
|---|---|
| `kait-core` | `createAgent`, middleware, tools, state, checkpointer interface |
| `kait-openai` | OpenAI provider: Chat Completions (Ollama, vLLM, …) and Responses API modes |
| `kait-ktor` | Ktor plugin and agent routes (planned, M3) |
| `kait-test` | `FakeModel` for offline tests |

## Requirements

- JDK 17+
- Kotlin 2.x
- Gradle (Kotlin DSL recommended)

## Roadmap

- **0.1** — `createAgent`, six middleware hooks, tools, structured output,
  in-memory checkpointer, OpenAI-compatible provider, Ktor integration,
  fake model for tests.
- **0.2** — Anthropic and Gemini providers, summarization and
  human-in-the-loop middleware, persistent checkpointers.
- **0.3** — minimal RAG: embeddings, chunking, vector store interface
  (in-memory and pgvector).
- **1.0** — API freeze, documentation site, stable release on Maven Central.

## Contributing

Issues and pull requests are welcome. If you are new, look for issues labeled
`good first issue`.

## License

Apache License 2.0. See [LICENSE](LICENSE).
