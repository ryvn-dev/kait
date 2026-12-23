# Models

Kait talks to a model through a provider. The OpenAI provider comes with `kait` and speaks to OpenAI and to any server
that speaks the same protocol, such as Ollama. The API reference lists every parameter of
[`openAi`](https://ryvn-dev.github.io/kait/api/kait-openai/dev.ryvn.kait.openai/open-ai.html). Every Kotlin snippet on
this page compiles in the repository's build.

## OpenAI and compatible servers

The OpenAI provider speaks Chat Completions by default, the protocol of OpenAI, Ollama and other OpenAI-compatible
servers. It speaks the OpenAI Responses API when you opt in with `api = OpenAiApi.Responses`. Opt in when a key or
organisation policy grants only the Responses API. The sign of that is `401 Missing scopes: model.request` on Chat
Completions. Responses requests send `store = false` by default, and Kait owns the history.

`baseUrl` is the API root including its version path, such as `http://localhost:11434/v1` for Ollama (default
`https://api.openai.com/v1`). Kait appends `/chat/completions` or `/responses`. With an `apiKey`, plain `http` is accepted
only to this machine (`localhost` or a loopback address). Elsewhere use `https` (`KAIT-E224`), or, on a network you trust,
opt in with the experimental `allowKeyOverHttp = true`.

The key is an `ApiKey`, so it cannot change places with the model name:

- When you pass none, `openAi` reads `OPENAI_API_KEY` and sends that key to `https://api.openai.com` only, never to
  another server.
- A key you pass goes to whatever `baseUrl` names. For a key from your own configuration, pass `ApiKey(secret)`. For
  another variable, pass `ApiKey.fromEnv("GATEWAY_KEY")`, which is null when the variable is unset or blank.
- With no key at all, OpenAI's own host is refused when the model is built (`KAIT-E225`), and another server gets no
  `Authorization` header.

`0.1.0-alpha.1` has no `ApiKey`. There the key is a `String` and the first parameter,
`openAi(apiKey = ..., model = ...)`.

<!-- illustrative: Gradle dependency block; versions come from the release, not from a compiled source. -->
```kotlin
dependencies {
    implementation("io.github.ryvn-dev:kait:0.2.0-alpha.2")
}
```

Typed tools and structured output use `@Serializable` data classes, so apply the Kotlin serialization plugin in your
build (`kotlin("plugin.serialization")`) alongside the Kotlin JVM plugin.

A local Ollama server, with no key:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/models/Models.kt#local -->
```kotlin
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi

val localAgent = createAgent {
    model = openAi(model = "llama3.2", baseUrl = "http://localhost:11434/v1")
}
```

Where the model comes from outside, pass it as an argument. A test can then call the same function with a
[`FakeModel`](testing.md). `createAgent<Ctx>(model) { }` is the form with a typed context, and a `model` set inside the
block replaces the argument:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/models/Models.kt#model-argument -->
```kotlin
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.core.createAgent

fun translator(model: ChatModel) = createAgent(model) {
    systemPrompt = "Translate the message to English."
}
```

The Responses API, for a key that grants only it:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/models/Models.kt#responses -->
```kotlin
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.OpenAiApi
import dev.ryvn.kait.openai.openAi

val responsesAgent = createAgent {
    model = openAi("gpt-6-luna", api = OpenAiApi.Responses)
}
```

## Reasoning effort and other provider options

Provider-specific options, such as `reasoningEffort` or arbitrary `extraBody` fields, live in the provider module and do
not leak into core types.

Each top-level `extraBody` field replaces the whole field Kait sets by default, such as `tool_choice`, `temperature`,
`reasoning` or `stream_options` (whose `include_usage` reports streamed usage to budgets). `model`, `stream` and
`messages`/`input` are always Kait's. `tools` and the structured-output format are Kait's whenever the request has them.

Examples default to `gpt-6-luna`. Luna tool calling on Chat Completions needs `reasoningEffort = "none"`, which the
runnable examples set. The experimental `ReasoningEffort` lists the values (`reasoningEffort = ReasoningEffort.None`):

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/models/Models.kt#typed-effort -->
```kotlin
@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.ReasoningEffort
import dev.ryvn.kait.openai.openAi

val typedEffortAgent = createAgent {
    model = openAi("gpt-6-luna", reasoningEffort = ReasoningEffort.None)
}
```

## What the provider tolerates

Beyond the OpenAI shapes, the provider tolerates exactly these variations, each covered by a recorded-response test:

- Message content as a list of parts (the `text` parts joined in order, other types skipped), and a Responses message
  content given as a string.
- Token counts in another integral notation (`12.0`, `"12"`, `1.2e1`). Usage that lacks a count or has a negative or
  fractional one is reported as unknown, so budgets estimate the call.
- A streamed tool-call delta without `index`.
- A tool-call id and name repeated in every delta.
- Tool calls with `finish_reason: "stop"`.
- `[DONE]` without a finish reason.
- A Responses `response.completed` or `response.incomplete` without output items after text or calls were streamed.

Any other deviation is a `ProviderException` (KAIT-E301), which is not retried when the reply is in another format, or is
passed through as documented in [Limitations](../limitations.md). Live-checked servers are OpenAI (Responses API) and
Ollama (Chat Completions). vLLM, OpenRouter and every other server are untested.

## What the provider bounds and says about itself

The provider refuses a reply over 32 MiB or a stream event over 16 MiB with a `ProviderException`. The client Kait creates
gives up after 10 seconds without a connection and after 10 minutes without a byte. The agent's `timeout` and
`modelCallTimeout` bound a whole call.

The client sends `User-Agent: kait/<version>` unless you set your own in `configureClient`. An `httpClient` you pass is
used as it is.

When the provider answers with an `x-request-id`, the error message and one log line of `dev.ryvn.kait.openai` name it
(INFO for a refused call, DEBUG for an answered one). Quote it to the provider's support. In code it is
`ProviderException.requestId` (experimental), and the warning logged when the retries run out names it too.

`openAi(...)` returns an `AutoCloseable`. When the model is not kept for the life of the process, close it, or wrap it in
`use { }`. It closes only a client Kait created.

## Check your endpoint

`examples/live-test` runs invoke, streaming, tool calling, and structured output against a real endpoint. Run it from a
clone of this repository:

```bash
OPENAI_API_KEY=... ./gradlew :examples:live-test:run
```

It reads `KAIT_MODEL` (default `gpt-6-luna`), `KAIT_API` (`chat` by default, or `responses`), `OPENAI_BASE_URL`, and
`HTTPS_PROXY` from the environment. The same probe runs against either API.

A failing call names its `KAIT-E` code. For what each means and what to do, see the [error reference](../errors.md).
