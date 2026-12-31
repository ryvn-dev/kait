# Models

Kait talks to a model through a provider. The OpenAI provider comes with `kait` and speaks to OpenAI and to any server
that speaks the same protocol, such as Ollama. Each snippet on this page shows the imports that the ones above it do not.
A local Ollama server, with no key:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/models/Models.kt#local -->
```kotlin
@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi

val localAgent = createAgent {
    model = openAi(model = "llama3.2", baseUrl = "http://localhost:11434/v1")
}
```

The API reference lists every parameter of
[`openAi`](https://ryvn-dev.github.io/kait/api/kait-openai/dev.ryvn.kait.openai/open-ai.html). Every Kotlin snippet on
this page compiles in the repository's build.

## At a glance

| To | Remember |
|---|---|
| [Use another server](#the-address) | `baseUrl` is the API root including its version path. |
| [Pass a key](#the-key) | When you pass none, `openAi` reads `OPENAI_API_KEY` and sends that key to OpenAI's own host only. |
| [Use the Responses API](#the-responses-api) | Opt in with `api = OpenAiApi.Responses`. |
| [Take the model as an argument](#the-model-as-an-argument) | A test can then call the same function with a `FakeModel`. |
| [Use another model after failures](#another-model-after-failures) | `wrapModelCall` sees a failure only after the agent's own retries. |
| [Send a picture, PDF or sound](files.md#sending-files-with-a-message) | Pass `UserInput(text, files)`. `openAi(...)` sends images, PDF, wav and mp3, and refuses any other type. |
| [Set a provider option](#reasoning-effort-and-other-provider-options) | A top-level `extraBody` field replaces the whole field Kait sets by default. |
| [Know which replies are read](#what-the-provider-tolerates) | A deviation that is not listed is a `ProviderException`, or a documented limitation. |
| [Know the bounds](#what-the-provider-bounds-and-says-about-itself) | A reply over 32 MiB or a stream event over 16 MiB is refused. |
| [Try your endpoint](#check-your-endpoint) | One command runs invoke, streaming, tool calling and structured output against it. |

## OpenAI and compatible servers

The OpenAI provider speaks Chat Completions by default, the protocol of OpenAI, Ollama and other OpenAI-compatible
servers. It speaks the OpenAI Responses API when you opt in with `api = OpenAiApi.Responses`.

### The dependency

<!-- illustrative: Gradle dependency block; versions come from the release, not from a compiled source. -->
```kotlin
dependencies {
    implementation("io.github.ryvn-dev:kait:0.4.0-alpha.2")
}
```

Typed tools and structured output use `@Serializable` data classes, so apply the Kotlin serialization plugin in your
build (`kotlin("plugin.serialization")`) alongside the Kotlin JVM plugin.

### The address

`baseUrl` is the API root including its version path, such as `http://localhost:11434/v1` for Ollama (default
`https://api.openai.com/v1`). Kait appends `/chat/completions` or `/responses`. With an `apiKey`, plain `http` is
accepted only to this machine (`localhost` or a loopback address). Elsewhere use `https` (`KAIT-E224`), or, on a network
you trust, opt in with the experimental `allowKeyOverHttp = true`.

### The key

The key is an `ApiKey`, so it cannot change places with the model name:

- When you pass none, `openAi` reads `OPENAI_API_KEY` and sends that key to `https://api.openai.com` only, never to
  another server.
- A key you pass goes to whatever `baseUrl` names. For a key from your own configuration, pass `ApiKey(secret)`. For
  another variable, pass `ApiKey.fromEnv("GATEWAY_KEY")`, which is null when the variable is unset or blank.
- With no key at all, OpenAI's own host is refused when the model is built (`KAIT-E225`), and another server gets no
  `Authorization` header.

> **Note:** `0.1.0-alpha.1` has no `ApiKey`. There the key is a `String` and the first parameter,
> `openAi(apiKey = ..., model = ...)`.

### The Responses API

Opt in when a key or organisation policy grants only the Responses API. The sign of that is
`401 Missing scopes: model.request` on Chat Completions.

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

Responses requests send `store = false` by default, and Kait owns the history.

### The model as an argument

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

### Another model after failures

Kait has no setting for a second model. A `wrapModelCall` can send the same request to one: it sees a failure of the
first model only after the agent's own retries are used up, and the agent's retries then apply to the second model too:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/models/Models.kt#fallback -->
```kotlin
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.core.createAgent

fun withSecondModel(first: ChatModel, second: ChatModel) = createAgent(first) {
    middleware {
        wrapModelCall { request, handler ->
            try {
                handler(request)
            } catch (failure: ProviderException) {
                handler(request.withModel(second))
            }
        }
    }
}
```

## Reasoning effort and other provider options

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

Provider-specific options, such as `reasoningEffort` or arbitrary `extraBody` fields, live in the provider module and do
not leak into core types.

Each top-level `extraBody` field replaces the whole field Kait sets by default, such as `tool_choice`, `temperature`,
`reasoning` or `stream_options` (whose `include_usage` reports streamed usage to budgets). `model`, `stream` and
`messages`/`input` are always Kait's. `tools` and the structured-output format are Kait's whenever the request has them.

## Pictures, PDF and sound

A message can carry files (experimental): pass a `UserInput` with an `InputFile` for each. `openAi(...)` sends PNG, JPEG,
GIF and WebP images, PDF, WAV and MP3 inline in either API, in the form that API takes, and refuses any other type with
[KAIT-E212](../errors.md#kait-e212) before anything is sent. Name a model that reads the kind you send.
[Files](files.md#sending-files-with-a-message) has the example, the sizes, and what a later turn sends.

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

The provider refuses a reply over 32 MiB or a stream event over 16 MiB with a `ProviderException`. The client Kait
creates gives up after 10 seconds without a connection and after 10 minutes without a byte. The agent's `timeout` and
`modelCallTimeout` bound a whole call.

The client sends `User-Agent: kait/<version>` unless you set your own in `configureClient`. An `httpClient` you pass is
used as it is.

### The request id

When the provider answers with an `x-request-id`, the error message and one log line of `dev.ryvn.kait.openai` name it
(INFO for a refused call, DEBUG for an answered one). Quote it to the provider's support. In code it is
`ProviderException.requestId` (experimental), and the warning logged when the retries run out names it too.

### Close the model

`openAi(...)` returns an `AutoCloseable`. When the model is not kept for the life of the process, close it, or wrap it
in `use { }`. It closes only a client Kait created.

## Check your endpoint

`examples/live-test` runs invoke, streaming, tool calling, structured output, a picture and a PDF against a real endpoint.
Run it from a clone of this repository:

```bash
OPENAI_API_KEY=... ./gradlew :examples:live-test:run
```

It reads `KAIT_MODEL` (default `gpt-6-luna`), `KAIT_API` (`chat` by default, or `responses`), `OPENAI_BASE_URL`, and
`HTTPS_PROXY` from the environment. The same probe runs against either API. `KAIT_LIVE_STEPS=5,6` runs only the steps
with those numbers: 1 to 4 are the calls without a file, 5 is the picture and 6 the PDF. The program ends with a non-zero
exit code when the answer about a file does not have the expected word or its call fails.

A failing call names its `KAIT-E` code. For what each means and what to do, see the [error reference](../errors.md).
