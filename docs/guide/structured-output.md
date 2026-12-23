# Structured output

Get a typed value back from the model instead of text. Every snippet on this page compiles in the repository's
build; `agent` is an agent from `createAgent { }` as in the [quickstart](../quickstart.md#your-first-agent).

## Get a data class back

Ask for your data class back, validated:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/structured/Sentiment.kt#sentiment-type+sentiment-invoke -->
```kotlin
import kotlinx.serialization.Serializable

@Serializable
data class Sentiment(val label: String, val score: Double)

val sentiment = agent.invoke<Sentiment>("Classify: 'Kotlin makes me happy'")
println(sentiment.label) // "positive"
```

Define a `@Serializable` data class and call `agent.invoke<MyType>(prompt)`.
The JSON schema is generated from the class, sent to providers that
support native structured output, described in the prompt for those
that do not, and the reply is parsed and validated, with one
error-feedback retry. Your build needs the Kotlin serialization plugin, `kotlin("plugin.serialization")`, as in the
quickstart's build file.

## Say what a field means

The model sees each field's name and type. When those do not say enough, such as the ends of a scale or when to leave a
field null, add the experimental `@Description` to the property:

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

The text goes into the JSON schema as the property's `description`, in nested classes too, and is sent in OpenAI's
strict mode as well. It is advice to the model, not a check: use a [validator](#your-own-rules) for a rule that must
hold.

## How the reply is checked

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

If the provider's content filter cuts the reply (`finishReason =
ContentFilter`), Kait does not ask again: the run stops with
`ModelRefusalException` (KAIT-E117), as it does for a refusal, and no
tool call of that reply runs.

| Agent | Overloads |
|---|---|
| `createAgent { }` | `invoke<T>(message: String, conversationId: String? = null, validator: (T) -> String? = { null }): T` |
| `createAgent<C> { }` | `invoke<T>(message: String, context: C, conversationId: String? = null, validator: (T) -> String? = { null }): T` |

On `createAgent<C> { }` the context is the second argument and the conversation id the third, as in plain `invoke`. A
`String` context in the wrong place still compiles, so name the arguments when in doubt:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/structured/ContextOrder.kt#context-order -->
```kotlin
// agent comes from createAgent<String> { }; its context is the tenant's name
val sentiment = agent.invoke<Sentiment>("Classify: 'Kotlin makes me happy'", "acme", "chat-42") { s ->
    if (s.score in 0.0..1.0) null else "score must be between 0 and 1"
}
```

## Your own rules

The validator is a plain (not `suspend`) function called on each
decoded reply: return `null` to accept it, or a message for the
correction turn. A validator that throws counts as a schema failure.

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

## When the output stays invalid

When the repair turns run out (there is one by default; set
`structuredRepairAttempts` for more, or 0 for none), `StructuredOutputException` (`KAIT-E105`)
has `kind = RepairsExhausted`, `attempts` (replies checked), and
`causeKind` for the last reply: `Parse` (no JSON object, several, or invalid JSON),
`Schema` (wrong fields or types), `Domain` (your validator's message, also
in `message`), or `Truncated`. `field` names the failing field or path
when the decoder knows it, and `rawReply` holds the model's last reply
(it is kept out of `message` so logs stay clean). Other failures throw
what plain `invoke` throws. `invoke<T>` returns only `T`;
`invokeStructured<T>(...)` (same arguments) returns
a `StructuredResult` (`value`, `usage`, `runId`) when you need the run's usage.

Over HTTP, the experimental `kaitStructuredOutput` route answers one
value of the type the server registered; see [Ktor](ktor.md#one-typed-value).
[`examples/structured-output`](../../examples/structured-output) is a complete app.
