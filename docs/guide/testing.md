# Testing

Test an agent without an API key and without a network. `kait-test` ships `FakeModel`, a scripted
model, so tests run offline and in CI, and the whole agent loop runs as it does with a real model. Every Kotlin
snippet on this page compiles in the repository's build.

## Dependencies

<!-- illustrative: Gradle dependency block; versions come from the release, not from a compiled source. -->
```kotlin
dependencies {
    implementation("io.github.ryvn-dev:kait:0.1.0-alpha.1")
    testImplementation("io.github.ryvn-dev:kait-test:0.1.0-alpha.1")
    testImplementation(kotlin("test"))
}
tasks.test { useJUnitPlatform() }
```

## A scripted reply

`src/test/kotlin/HelloAgentTest.kt`, run with `./gradlew test`:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/testing/HelloAgentTest.kt -->
```kotlin
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class HelloAgentTest {
    @Test
    fun `the agent returns the scripted answer`() = runBlocking {
        val agent = createAgent {
            model = FakeModel.scripted("Hello from the fake model.")
        }
        assertEquals("Hello from the fake model.", agent.invoke("Hi").text)
    }
}
```

## A scripted tool call

Run a first agent offline. `kait-test` ships `FakeModel`, a scripted
model, so this needs no API key and no network; put it in a test
source set:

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

`FakeModel` can also script tool calls, streaming chunks, and errors, so the
full agent loop — middleware included — is testable offline.
[`examples/fake-model-testing`](../../examples/fake-model-testing) tests an agent offline: tool loop, tool error,
provider failure, streaming events.

Authors of an execution store can run `ExecutionStoreContract` (experimental) from `kait-test` against their store;
see [stores](../stores.md).
