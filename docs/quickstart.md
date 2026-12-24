# Quickstart

This page goes from an empty directory to an answer, then to a first tool, a streamed answer, and a test that needs no
key.

> **Note:** These pages describe `0.2.0-alpha.2`, which is on Maven Central. The API may change before 1.0. The
> [changelog](../CHANGELOG.md) lists what to change when you upgrade.

## Your first agent

You need JDK 17 or newer and Gradle. The first agent takes three steps.

### 1. Write the program

In an empty directory, create `src/main/kotlin/Main.kt`:

<!-- snippet: examples/hello/src/main/kotlin/Main.kt -->
```kotlin
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi

suspend fun main() {
    val agent = createAgent {
        model = openAi("gpt-6-luna")
        systemPrompt = "You are a helpful assistant."
    }
    println(agent.invoke("Explain coroutines in one sentence.").text)
}
```

### 2. Write the build file

This is the whole `build.gradle.kts`:

<!-- illustrative: Gradle build file; the version is the release on Maven Central. -->
```kotlin
plugins {
    kotlin("jvm") version "2.5.0"
    kotlin("plugin.serialization") version "2.5.0"
    application
}

repositories { mavenCentral() }

dependencies {
    implementation("io.github.ryvn-dev:kait:0.2.0-alpha.2")
}

application { mainClass.set("MainKt") }
```

`settings.gradle.kts` needs one line: `rootProject.name = "hello-kait"`. With Maven, also
[declare `kotlin-stdlib`](compatibility.md#with-maven).

### 3. Set the key and run it

Set your OpenAI key and run it. In a directory without the Gradle wrapper, `gradle run` does the same:

```bash
export OPENAI_API_KEY=sk-...
./gradlew run
```

It prints one answer from the model. The wording changes from run to run. Until your project adds an SLF4J logging
backend, three `SLF4J(W)` warning lines come first. An example:

```text
Coroutines let a function pause while it waits, so asynchronous code reads like ordinary sequential code.
```

[`createAgent`](https://ryvn-dev.github.io/kait/api/kait-core/dev.ryvn.kait.core/create-agent.html) builds the agent.
[`AgentBuilder`](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-agent-builder/index.html) lists everything
you can set inside its block.

### If it stops with an error

`openAi` reads the key from `OPENAI_API_KEY`, for OpenAI's own host only. To use a key from elsewhere, pass it:
`openAi("gpt-6-luna", ApiKey(secret))`. If the variable is not set, nothing is sent and the program stops with
[KAIT-E225](errors.md#kait-e225):

```text
Exception in thread "main" dev.ryvn.kait.KaitConfigurationException: KAIT-E225: openAi has no apiKey for api.openai.com, which needs one, so nothing was sent. Set the environment variable OPENAI_API_KEY, which is read for https://api.openai.com when you pass no apiKey, or pass apiKey = ApiKey(...). A server that needs no key, such as Ollama or vLLM, takes its own baseUrl.
```

If the key is wrong, the first call fails with HTTP 401 and [KAIT-E301](errors.md#kait-e301):

```text
Exception in thread "main" dev.ryvn.kait.ProviderException: KAIT-E301: Provider error (HTTP 401) from https://api.openai.com/v1/chat/completions: <message from OpenAI> The server refused the key: check OPENAI_API_KEY or the apiKey you passed.
```

The [error reference](errors.md) has every error code, and what to do about it. A model on your own machine, such as
Ollama, takes `baseUrl = "http://localhost:11434/v1"` and no key: see [Models](guide/models.md).

## Give it a tool

A tool is a function the model can ask for, with a `@Serializable` data class for its arguments. Replace `Main.kt`:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/firsttool/FirstTool.kt -->
```kotlin
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi
import kotlinx.serialization.Serializable

@Serializable
data class City(val name: String)

suspend fun main() {
    val agent = createAgent {
        model = openAi("gpt-6-luna", reasoningEffort = "none")
        tools {
            readTool<City>("weather", "Current weather in a city") { city ->
                "Sunny, 21 °C in ${city.name}"
            }
        }
    }
    println(agent.invoke("What is the weather in Oslo?").text)
}
```

Kait sends the tool's name, description and argument schema to the model. It runs your function when the model asks, and
sends the result back until the model answers. `reasoningEffort = "none"` is there because `gpt-6-luna` calls tools on
Chat Completions only with it. For tools that change things, such as placing an order, and for what happens when a tool
fails, see [Tools](guide/tools.md).

## Watch it answer

`agent.stream` gives the answer piece by piece as a Kotlin `Flow` ([Streaming](guide/streaming.md)). In
`Main.kt`, replace the `println` line with this, and add the import at the top of the file:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/streaming/Streaming.kt#stream -->
```kotlin
import dev.ryvn.kait.AgentEvent

agent.stream("Write a haiku about Kotlin.").collect { event ->
    when (event) {
        is AgentEvent.Token -> print(event.text)
        is AgentEvent.ToolStarted -> println("\n[calling ${event.name}]")
        is AgentEvent.Completed -> println("\n[done: ${event.usage}]")
        else -> Unit
    }
}
```

## Test it without an API key

`kait-test` ships `FakeModel`, a model that answers from a script, so a test needs no key and no network.

### 1. Add the test library

Add to `build.gradle.kts`:

<!-- illustrative: Gradle build file; the version is the release on Maven Central. -->
```kotlin
dependencies {
    testImplementation("io.github.ryvn-dev:kait-test:0.2.0-alpha.2")
    testImplementation(kotlin("test"))
}
tasks.test {
    useJUnitPlatform()
    testLogging {
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStandardStreams = true
    }
}
```

Without the `testLogging` lines Gradle prints only the class of a failed assertion and where it was thrown, and nothing
of what a passing test prints.

### 2. Write the test and run it

Then create `src/test/kotlin/FirstAgentTest.kt` and run it with `./gradlew test`. The test has its own `City`. In the
same project as the program of [Give it a tool](#give-it-a-tool), leave that data class out:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/offline/FirstAgentTest.kt -->
```kotlin
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals

@Serializable
data class City(val name: String)

class FirstAgentTest {
    @Test
    fun `the agent calls the weather tool, then answers`() = runBlocking {
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("weather", """{"name":"Oslo"}"""),
                FakeStep.reply("It is sunny in Oslo."),
            )
            tools { readTool<City>("weather", "Weather in a city") { city -> "sunny in ${city.name}" } }
        }
        assertEquals("It is sunny in Oslo.", agent.invoke("What is the weather in Oslo?").text)
    }
}
```

## Next

- [Tools](guide/tools.md): read tools, and tools that change things
- [Approval by a person](guide/approval.md): stop before a change until someone decides
- [Structured output](guide/structured-output.md): a data class back instead of text
- [Memory and per-request context](guide/memory.md): a conversation over several turns
- [Ktor](guide/ktor.md): serve an agent over HTTP
- [Go to production](guide/production.md): the defaults, and what to decide before real users
- [Errors](errors.md): every `KAIT-E` code and what to do about it
- [Examples](../examples/README.md): small apps that build in the repository
