# Test an agent without a network

`FakeModel` from `kait-test` plays the model from a script, so the test needs no key, costs nothing and gives the same
result each time. Your tools and Kait's loop run as they do in production.

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/recipes/offline/WeatherAgentTest.kt -->
```kotlin
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.Message
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals

@Serializable
data class City(val name: String)

// Your application's agent. The model and the weather service come in as arguments.
fun weatherAgent(model: ChatModel, weather: (String) -> String) = createAgent(model) {
    tools { readTool<City>("weather", "Weather in a city") { weather(it.name) } }
}

class WeatherAgentTest {
    @Test
    fun `the agent looks the weather up and answers`() = runBlocking {
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("weather", """{"name":"Oslo"}"""),
            FakeStep.reply("It is sunny in Oslo."),
        )
        val agent = weatherAgent(model) { if (it == "Oslo") "sunny" else "unknown" }

        assertEquals("It is sunny in Oslo.", agent.invoke("How is Oslo today?").text)
        val sent = model.requests.last().messages
        assertEquals("sunny", sent.filterIsInstance<Message.ToolOutput>().single().text)
    }
}
```

The build needs three more lines:

<!-- illustrative: Gradle build lines; the version is the release on Maven Central. -->
```kotlin
dependencies {
    testImplementation("io.github.ryvn-dev:kait-test:0.2.0-alpha.2")
    testImplementation(kotlin("test"))
}
tasks.test { useJUnitPlatform() }
```

- A step is one answer of the model: `FakeStep.reply` for text, `FakeStep.toolCall` for a tool call, `FakeStep.error` for
  a provider that fails.
- `requests` holds what your agent sent, so a test can check the prompt, the tools and what each tool answered.
- Building the agent in a function that takes the model is what lets the test and the application share it.

The full page is [Testing](../guide/testing.md).
