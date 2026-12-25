# Testing

You can test an agent without an API key and without a network. `kait-test` ships `FakeModel`, a scripted model, so
tests run offline and in CI. The whole agent loop runs as it does with a real model. Every Kotlin snippet on this page
compiles in the repository's build.

## Dependencies

<!-- illustrative: Gradle dependency block; versions come from the release, not from a compiled source. -->
```kotlin
dependencies {
    implementation("io.github.ryvn-dev:kait:0.3.0-alpha.1")
    testImplementation("io.github.ryvn-dev:kait-test:0.3.0-alpha.1")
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

## A scripted reply

Save this test as `src/test/kotlin/HelloAgentTest.kt` and run it with `./gradlew test`:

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

## At a glance

| To | Remember |
|---|---|
| [Script a reply](#a-scripted-reply) | `FakeModel.scripted` answers with the text you give. |
| [Script a tool call](#a-scripted-tool-call) | Arguments that are not a JSON object fail when the script is built. |
| [Script a stream](#a-scripted-stream) | `FakeStep.replyChunks` streams exactly the chunks you give. |
| [Script an error](#a-scripted-error-and-what-the-agent-sent) | `FakeStep.error` throws the exception you give it. |
| [See what the agent sent](#a-scripted-error-and-what-the-agent-sent) | `requests` holds every request in order, the failed ones included. |
| [Choose `runTest` or `runBlocking`](#runtest-or-runblocking) | The two searches need `runTest`; the SQL tools need `runBlocking`. |
| [Test tools that write](#tools-that-write) | `verifyWrites` (experimental) stops the application at every change it stores. |
| [Test a store of your own](#a-store-of-your-own) | Run `ExecutionStoreContract` (experimental) against it. |

## A scripted tool call

A script can also make the model call a tool. This first agent has one read tool. Put the test in a test source set:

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

The fake model asks for the `weather` tool and then answers. Between the two calls Kait decodes the arguments, runs the
tool and sends its result back, as it does for a real model.

### Check the script

Arguments that are not a JSON object fail when the script is built. `model.remainingSteps` is the number of scripted
steps no call has taken. To show that the run used the whole script, assert that it is 0. A model call past the last step
throws an AssertionError that names the call, so the test fails even where it expects an exception of your application.

> **Note:** `0.1.0-alpha.1` has no `remainingSteps` and takes no JSON text: there, pass
> `buildJsonObject { put("name", "Oslo") }` as the arguments.

## A scripted stream

`FakeStep.replyChunks` streams an answer in exactly the chunks you give. `FakeStep.reply` streams it word by word. This
test scripts three chunks:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/testing/ScriptedStreamTest.kt -->
```kotlin
import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class ScriptedStreamTest {
    @Test
    fun `the answer arrives in the scripted chunks`() = runBlocking {
        val agent = createAgent {
            model = FakeModel.ofSteps(FakeStep.replyChunks("It is ", "sunny ", "in Oslo."))
        }

        val events = agent.stream("What is the weather in Oslo?").toList()

        assertEquals(listOf("It is ", "sunny ", "in Oslo."), events.filterIsInstance<AgentEvent.Token>().map { it.text })
        assertEquals("It is sunny in Oslo.", events.filterIsInstance<AgentEvent.Completed>().single().text)
    }
}
```

## A scripted error, and what the agent sent

`FakeStep.error` throws the exception you give it, so a test can show what your agent does when the provider fails.

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/testing/ScriptedErrorTest.kt -->
```kotlin
import dev.ryvn.kait.Message
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ScriptedErrorTest {
    @Test
    fun `an unavailable provider is asked again with the same message`() = runBlocking {
        val fake = FakeModel.ofSteps(
            FakeStep.error(ProviderException(503, "unavailable")),
            FakeStep.reply("Hello."),
        )
        val agent = createAgent { model = fake }

        assertEquals("Hello.", agent.invoke("Hi").text)

        val asked = fake.requests.map { request -> request.messages.filterIsInstance<Message.User>().last().text }
        assertEquals(listOf("Hi", "Hi"), asked)
    }

    @Test
    fun `a request the provider rejects fails the call`() = runBlocking {
        val fake = FakeModel.ofSteps(FakeStep.error(ProviderException(400, "bad request")))
        val agent = createAgent { model = fake }

        val error = assertFailsWith<ProviderException> { agent.invoke("Hi") }

        assertEquals(400, error.statusCode)
        assertEquals(1, fake.requests.size)
    }
}
```

`requests` on the fake model holds every request the agent sent, in order, with the messages and tools of each. It
includes the requests that failed.

Scripted steps go through the full agent loop, middleware included.
[`examples/fake-model-testing`](../../examples/fake-model-testing) tests an agent offline: tool loop, tool error,
provider failure, streaming events.

## `runTest` or `runBlocking`

One project can need both. The clock of `runTest` is virtual: it jumps over a delay, also while work on a real thread is
still running.

| The test | Use |
|---|---|
| [`verifyWrites`](verify.md) and [`searchMoves`](search-moves.md) | `runTest`, so that retries and leases take no time |
| An agent with the [SQL tools](sql-tools.md#testing) | `runBlocking`: their queries run on real threads, and under `runTest` the agent's `timeout` passes too early (KAIT-E103) |
| An agent with a scripted model and tools that do not wait | either |

## Tools that write

For an application whose tools write, [search for a history that writes twice](verify.md). `verifyWrites` (experimental)
stops the application at every change it stores, and loses or delays its outside calls.

To test what a model could do with your tools, [search the model's moves](search-moves.md): `searchMoves` (experimental)
plays the model, with no script, and looks for a sequence of calls that breaks a rule of yours.

## A store of your own

Authors of an execution store can run `ExecutionStoreContract` (experimental) from `kait-test` against their store
([stores](../stores.md)).
