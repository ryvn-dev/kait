# Structured output

Get a typed value back from the model instead of text. Every snippet on this page compiles in the repository's build. In
the snippets, `agent` is an agent from `createAgent { }`, as in the [quickstart](../quickstart.md#your-first-agent).

## Get a data class back

Define a `@Serializable` data class and call `agent.invoke<MyType>(prompt)`:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/structured/Sentiment.kt#sentiment-type+sentiment-invoke -->
```kotlin
import kotlinx.serialization.Serializable

@Serializable
data class Sentiment(val label: String, val score: Double)

val sentiment = agent.invoke<Sentiment>("Classify: 'Kotlin makes me happy'")
println(sentiment.label) // "positive"
```

Kait generates the JSON schema from the class, sends it to the model, and parses and validates the reply. If the reply
cannot be used, Kait asks the model once more by default (see [How the reply is checked](#how-the-reply-is-checked)).

Your build needs the Kotlin serialization plugin, `kotlin("plugin.serialization")`, as in the quickstart's build file.

## At a glance

| To | Remember |
|---|---|
| [Explain a field to the model](#say-what-a-field-means) | `@Description` is advice to the model, not a check. |
| [Know how a reply is checked](#how-the-reply-is-checked) | JSON syntax, then the schema, then your own rules. A reply that fails gets one repair turn by default. |
| [Pass a context](#with-a-context) | The context is the second argument and the conversation id the third. |
| [Add a rule of your own](#your-own-rules) | The validator returns `null` to accept the reply, or a message for the repair turn. |
| [Handle output that stays invalid](#when-the-output-stays-invalid) | When the repair turns run out, Kait throws `StructuredOutputException` (`KAIT-E105`). |
| [Get the run's usage too](#the-usage-of-the-run) | Call `invokeStructured<T>(...)` instead. |

## Say what a field means

The model sees each field's name and type. If those do not say enough, for example about the ends of a scale or when to
leave a field null, add the experimental `@Description` to the property:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/structured/DescribedAnswer.kt#described-answer+described-invoke -->
```kotlin
@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.Description
import dev.ryvn.kait.ExperimentalKaitApi
import kotlinx.serialization.Serializable

@Serializable
data class Review(
    @Description("From 0.0 (hates it) to 1.0 (loves it).") val score: Double,
    @Description("The product's name as the customer wrote it. Null when none is named.") val product: String?,
)

val review = agent.invoke<Review>("Rate this review: 'The Aeron is the best chair I have owned'")
```

The text becomes the property's `description` in the JSON schema, in nested classes too, and is sent in OpenAI's strict
mode as well. It is advice to the model, not a check. For a rule that must hold, use a [validator](#your-own-rules).

## How the reply is checked

Validation has three layers: JSON syntax, the schema, and your own rules (the [validator](#your-own-rules)). If a reply
fails any of them, Kait feeds the reason back to the model in a repair turn inside the same run. After
`structuredRepairAttempts` repair turns (default 1), it throws `StructuredOutputException`. The repair turn names what
went wrong: no JSON object, several objects, invalid syntax, a schema mismatch, your validator's message, or a truncated
reply.

A repair turn never re-executes tools, because it offers none. It shares the `timeout` of the `invoke` and the lock on
the same `conversationId`. Kait strips the bad reply and the repair turn before it saves the history, so the checkpoint
history holds one clean turn.

### How the schema is sent

Kait sends the JSON schema natively (`response_format` on Chat Completions, `text.format` on Responses) and also
describes it in the prompt. If an endpoint rejects the native format with a 400, Kait retries once with the prompt
schema only. That fallback is in `OpenAiChatModel.complete` only. A streamed call (`stream`) has none, so there the 400
is a `ProviderException` (`KAIT-E301`). To turn strict mode off for compatible endpoints, set
`structuredOutputStrict = false` on `openAi(...)`.

A root that is not an object (`List<Int>`, `String`, `Int`) fails with `KAIT-E207`. Wrap the value in a `@Serializable`
data class.

### How the JSON object is found

Kait finds the JSON object in a reply by these rules:

- The object may sit inside prose or a code fence.
- The object is decoded strictly. Unquoted keys or trailing commas are a syntax failure, and unknown keys are a schema
  mismatch.
- Brace groups are tried in order, and the first that decodes to the type is the answer. A group in leading prose, such
  as `{label, score}` or an object of another shape, is therefore skipped.
- A reply with several JSON objects, such as an example next to the answer, is never guessed at. A JSON object after the
  one that decodes, or two objects of which none decodes, is a syntax failure and takes a repair turn.
- A brace group in trailing prose that is not itself a balanced, parseable JSON object, such as `{label, score}`, does
  not count as a second object.

### A reply the provider cut

If the provider truncates the reply (`finishReason = Length`), that also takes a repair turn. If the reply is still
truncated when the repair turns run out, Kait throws `StructuredOutputException`. Kait never returns truncated JSON as a
successful value. Raise the provider's maximum output tokens or shorten the prompt.

If the provider's content filter cuts the reply (`finishReason = ContentFilter`), Kait does not ask again. The run stops
with `ModelRefusalException` (KAIT-E117), as it does for a refusal, and no tool call of that reply runs.

### With a context

On `createAgent<C> { }`, the context is the second argument and the conversation id the third, as in plain `invoke`. In
this call, `"acme"` is the context and `"chat-42"` the conversation id:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/structured/ContextOrder.kt#context-order -->
```kotlin
// agent comes from createAgent<String> { }; its context is the tenant's name
val sentiment = agent.invoke<Sentiment>("Classify: 'Kotlin makes me happy'", "acme", "chat-42") { s ->
    if (s.score in 0.0..1.0) null else "score must be between 0 and 1"
}
```

> **Warning:** A `String` context in the wrong place still compiles, so name the arguments when in doubt.

| Agent | Overloads |
|---|---|
| `createAgent { }` | `invoke<T>(message: String, conversationId: String? = null, validator: (T) -> String? = { null }): T` |
| `createAgent<C> { }` | `invoke<T>(message: String, context: C, conversationId: String? = null, validator: (T) -> String? = { null }): T` |

## Your own rules

The validator is a plain function, not a `suspend` one. Kait calls it on each decoded reply.

<!-- snippet: kait-test/src/test/kotlin/dev/ryvn/kait/test/ReadmeExamplesTest.kt#validator -->
```kotlin
import dev.ryvn.kait.StructuredOutputException

val checked: Sentiment? = try {
    agent.invoke<Sentiment>("Classify: 'Kotlin makes me happy'") { s ->
        if (s.score in 0.0..1.0) null else "score must be between 0 and 1"
    }
} catch (e: StructuredOutputException) {
    println("${e.causeKind} after ${e.attempts} replies: ${e.message}")
    null
}
```

Return `null` to accept the reply, or a message for the repair turn. A validator that throws counts as a schema failure.

## When the output stays invalid

When the repair turns run out, Kait throws `StructuredOutputException` (`KAIT-E105`). There is one repair turn by default.
Set `structuredRepairAttempts` for more, or to 0 for none. The exception has these properties:

- `kind` is `RepairsExhausted`.
- `attempts` is the number of replies checked.
- `causeKind` is what was wrong with the last reply: `Parse` (no JSON object, several, or invalid JSON), `Schema` (wrong
  fields or types), `Domain` (your validator's message, also in `message`), or `Truncated`.
- `field` names the failing field or path when the decoder knows it.
- `rawReply` holds the model's last reply. It is kept out of `message` so that logs stay clean.

Other failures throw what plain `invoke` throws.

### The usage of the run

`invoke<T>` returns only `T`. If you need the run's usage, call `invokeStructured<T>(...)` with the same arguments. It
returns a `StructuredResult` (`value`, `usage`, `runId`).

### Over HTTP

Over HTTP, the experimental `kaitStructuredOutput` route answers one value of the type the server registered; see
[Ktor](ktor.md#one-typed-value). [`examples/structured-output`](../../examples/structured-output) is a complete app.
