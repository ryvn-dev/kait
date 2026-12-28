# Quickstart

This page goes from an empty directory to an agent and its test, without an account or an API key. Then it goes to a
real model, a first tool that reads, a streamed answer, and a test of a tool call.

> **Note:** These pages describe `0.3.0-alpha.1`, which is on Maven Central. The API may change before 1.0. The
> [changelog](../CHANGELOG.md) lists what to change when you upgrade.

## Your first agent

A scripted model stands in for the real one, so you need no key and no network once Gradle has the libraries. You need
JDK 17 or newer and Gradle. The first agent takes three steps.

### 1. Write the agent and its test

The agent has one tool, which pays a payout. In an empty directory, create `src/test/kotlin/PayoutsTest.kt`:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/payouts/PayoutsTest.kt -->
```kotlin
@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.*
import dev.ryvn.kait.core.*
import dev.ryvn.kait.test.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.time.Duration.Companion.hours

@Serializable
data class Payout(val id: String)

fun payoutAgent(chatModel: ChatModel, store: ExecutionStore, bank: suspend (key: String) -> String) = createAgent {
    model = chatModel
    executionStore = store
    tools {
        writeTool<Payout>(
            "pay",
            "Pays a payout.",
            allow = { payout, _ -> if (payout.id == "p1") ToolDecision.Allow else ToolDecision.Deny("No such payout.") },
            idempotencyKey = { payout, _ -> "pay-${payout.id}" },
        ) { _, _, key -> bank(key) }
    }
}

class PayoutsTest {
    private fun scriptedModel() = FakeModel.byRound(FakeStep.toolCall("pay", """{"id":"p1"}"""), FakeStep.reply("Paid."))

    @Test
    fun `no payout is made twice`() = runTest {
        verifyWrites(
            createStore = { clock -> InMemoryExecutionStore(clock = clock) },
            app = { payoutAgent(scriptedModel(), store, bank = { key -> system.act(key) }) },
            keyLifetime = 24.hours,
        ) {
            call("pay") { agent ->
                if (store.loadRun("p1") == null) agent.start("Pay p1.", runId = "p1", owner = null)
                else agent.resume("p1", owner = null)
            }
        }
    }
}
```

- `allow` is your check of each call. It runs before the tool does.
- `idempotencyKey` names the payout: the same request gets the same key, also when the model asks for it twice. The
  tool's handler gets it as `key`. Hand it to the system you write to.
- `keyLifetime` says for how long that system drops a repeated key. Look it up for yours.
- A caller who asks again with the same run id goes on with the same payout. `owner = null` means no owner: anyone who
  can call `resume` with this id can go on with it. [Who a turn belongs
  to](approval-in-the-loop.md#who-a-turn-belongs-to) says when to name one.
- `FakeModel` answers from a script: first it asks for the tool, then it says "Paid."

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
    implementation("io.github.ryvn-dev:kait:0.3.0-alpha.1")
    testImplementation("io.github.ryvn-dev:kait-test:0.3.0-alpha.1")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    testImplementation(kotlin("test"))
}
application { mainClass.set("MainKt") }
tasks.test {
    useJUnitPlatform()
    testLogging.showStandardStreams = true
    testLogging.setExceptionFormat("full")
}
```

`settings.gradle.kts` needs one line: `rootProject.name = "hello-kait"`. With Maven, start from
[this `pom.xml`](compatibility.md#with-maven). When you add more Kait modules,
[the BOM `kait-bom`](modules.md#one-version-for-all-modules) names their version once.

Without the two `testLogging` lines Gradle prints only the class of a failed assertion and where it was thrown, and
nothing of what a passing test prints.

### 3. Run the test

`./gradlew` is the Gradle wrapper. An installed Gradle adds it to a new project: run `gradle wrapper` once in the project
directory. Without it, `gradle test` does the same:

```bash
./gradlew test
```

`verifyWrites` (experimental) makes the payout many times, each time with another history. It stops the application at a
change it stores, loses or delays the bank's answer, repeats the request, or has the model ask for the payout once more:
one fault at a time, then two. The test passes. The first line of its report says what was played, and a later part how
much:

```text
The model asked as your script says, and once more for each write. Other orders of calls: searchMoves.
[...]
verifyWrites: no counterexample found in 342 histories of these kinds:
  1 without a fault
  31 of 31 with one fault
  310 of 310 with two faults, seed 0
```

The report also lists what it did not search, and what the setup of the agent leaves open. One of these is yours to
settle: when the bank's answer is lost, the call throws, and the payout stays open until your code has asked the bank.
[A recovery that passes](guide/verify.md#a-recovery-that-passes) does that.

### See it fail

Now make the mistake the test looks for. In the tool, replace the `idempotencyKey` line with
`repeat = WriteRepeat.NewWrite,`, which makes every call a payout of its own. Run the test again. It fails, and the
report has the history that pays twice:

```text
  4. The write with key "p1:0:0" takes effect.
  5. The end of step "tool-call:0:0" of run "p1", completed, is stored.
  6. The model has the result and asks for "pay" once more, with the same arguments [asked-again@model#1].
  7. The start of step "tool-call:1:0" of run "p1" is stored.
  8. The outside system gets a call with key "p1:1:0".
  9. The write with key "p1:1:0" takes effect.
```

[Search for a history that writes twice](guide/verify.md) has the test for an application of your own.

## Ask a real model

The same project can run a program with a model of OpenAI. This step needs an API key.

### 1. Write the program

Create `src/main/kotlin/Main.kt`:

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

### 2. Set the key and run it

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

`FakeModel`, the scripted model of `kait-test`, also tests an agent like this one. The build file above has the library.
Create `src/test/kotlin/FirstAgentTest.kt` and run it with `./gradlew test`. The test has its own `City`. In the same
project as the program of [Give it a tool](#give-it-a-tool), leave that data class out:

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
- [Record a write of your own code](guide/record-a-write.md): a refund or a booking that a repeated request does not make
  again, in Kotlin or Java, without an agent
- [Structured output](guide/structured-output.md): a data class back instead of text
- [Memory and per-request context](guide/memory.md): a conversation over several turns
- [Ktor](guide/ktor.md): serve an agent over HTTP
- [Go to production](guide/production.md): the defaults, and what to decide before real users
- [Errors](errors.md): every `KAIT-E` code and what to do about it
- [Examples](../examples/README.md): small apps that build in the repository
