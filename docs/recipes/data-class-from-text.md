# Get a data class from text

To get a `@Serializable` data class instead of text, call `invoke<T>`. Kait sends its JSON schema to the model, checks
the reply against it, and returns the object. This is structured output.

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/recipes/typed/TypedAnswer.kt -->
```kotlin
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi
import kotlinx.serialization.Serializable

@Serializable
data class Contact(val name: String, val company: String?, val email: String?)

suspend fun contactIn(message: String, model: ChatModel): Contact {
    val agent = createAgent(model) { systemPrompt = "Find the contact details." }
    return agent.invoke<Contact>(message)
}

suspend fun main() {
    val message = "Hi, Ada here, from Lovelace Ltd. Can you call me back?"
    val contact = contactIn(message, openAi("gpt-6-luna"))
    println("${contact.name} of ${contact.company}, ${contact.email ?: "no address"}")
}
```

- A nullable field is one the model may leave empty. Without the `?` it has to put something there.
- When the reply does not fit, Kait tells the model why and asks once more, then throws `StructuredOutputException`
  ([KAIT-E105](../errors.md#kait-e105)).
- Your build needs the Kotlin serialization plugin, as in the [quickstart](../quickstart.md#your-first-agent)'s build file.
- To say what a field means, add [`@Description`](../guide/structured-output.md#say-what-a-field-means). For a rule that
  must hold, add [a validator](../guide/structured-output.md#your-own-rules).

The full page is [Structured output](../guide/structured-output.md).
