# Testing

> Kait 0.4.0-alpha.1. All pages: https://ryvn-dev.github.io/kait/llms.txt

You can test an agent without an API key and without a network. `kait-test` ships `FakeModel`, a scripted model, so
tests run offline and in CI. The whole agent loop runs as it does with a real model. Every Kotlin snippet on this page
compiles in the repository's build.

## Dependencies

```kotlin
dependencies {
    implementation("io.github.ryvn-dev:kait:0.4.0-alpha.1")
    testImplementation("io.github.ryvn-dev:kait-test:0.4.0-alpha.1")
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

```kotlin
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class HelloAgentTest {
    @Test
    fun `the agent returns the scripted answer`() = runBlocking {
        val agent = createAgent { model = FakeModel.scripted("Hello from the fake model.") }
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
| [Test a stored run](#start-and-resume-a-stored-run) | A resumed run asks the model only for the replies that are left. |
| [Choose `runTest` or `runBlocking`](#runtest-or-runblocking) | Searches belong in `runTest`; the SQL tools need `runBlocking`. |
| [Test tools that write](#tools-that-write) | `verifyWrites` (experimental) stops the application at every change it stores. |
| [Keep what a search found](#tools-that-write) | `keep(dir)` (experimental) plays it first in every run, and fails when an approval is taken out. |
| [Test a store of your own](#a-store-of-your-own) | Run `ExecutionStoreContract` (experimental) against it. |

## A scripted tool call

A script can also make the model call a tool. This first agent has one read tool. Put the test in a test source set:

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
[`examples/fake-model-testing`](https://github.com/ryvn-dev/kait/tree/v0.4.0-alpha.1/examples/fake-model-testing) tests an agent offline: tool loop, tool error,
provider failure, streaming events.

## Start and resume a stored run

An agent with an execution store (experimental) runs a turn with `start` and goes on with it with `resume`. Both take the
context, the run id and the owner. This tool waits for a person, so `start` stops before it, and a second agent with a
model of its own resumes the run, as another process would:

```kotlin
@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.hours

@Serializable
data class Booking(val room: String)

class Guest(val name: String)

fun bookingAgent(model: ChatModel, store: ExecutionStore) = createAgent<Guest>(model) {
    executionStore = store
    tools {
        writeTool<Booking>(
            "book",
            "Books a room.",
            allow = { _, _ -> ToolDecision.Allow },
            idempotencyKey = { booking, guest -> "book:${guest.name}:${booking.room}" },
            approval = requireApproval(
                principal = { _, guest -> guest.name },
                tenant = { _, _ -> "harbour" },
                domainVersion = { _, _ -> "1" },
                approvers = { _, decidedBy -> decidedBy == "desk" },
                expiresIn = 1.hours,
            ),
        ) { booking, guest, _ -> "room ${booking.room} is booked for ${guest.name}" }
    }
}

class StoredRunTest {
    private val store = InMemoryExecutionStore()
    private val ada = Guest("ada")
    private val owner = TurnOwner(principal = "ada", tenant = "harbour")
    private val callsTheTool = FakeStep.toolCall("book", """{"room":"12"}""")
    private val answers = FakeStep.reply("Room 12 is yours.")

    private suspend fun startAndResume(first: FakeModel, resumed: FakeModel): Turn {
        val turn = bookingAgent(first, store).start("Book room 12.", context = ada, runId = "stay-7", owner = owner)
        val asked = assertIs<Turn.AwaitingApproval>(turn).approvals.single()
        return bookingAgent(resumed, store).resume("stay-7", ada, owner, ApprovalDecision.approve(asked.approvalId, by = "desk"))
    }

    @Test
    fun `byRound - both models hold the whole script`() = runBlocking {
        val resumed = FakeModel.byRound(callsTheTool, answers)

        val turn = startAndResume(FakeModel.byRound(callsTheTool, answers), resumed)

        assertEquals("Room 12 is yours.", assertIs<Turn.Completed>(turn).result.text)
        val read = resumed.requests.last().messages.filterIsInstance<Message.ToolOutput>().single()
        assertEquals("room 12 is booked for ada", read.text)
        assertEquals(false, read.isError)
    }

    @Test
    fun `ofSteps - the new model holds only the replies that are left`() = runBlocking {
        val turn = startAndResume(FakeModel.ofSteps(callsTheTool), FakeModel.ofSteps(answers))

        assertEquals("Room 12 is yours.", assertIs<Turn.Completed>(turn).result.text)
    }
}
```

The same with a database file in place of the memory is in [a restart in a test](https://ryvn-dev.github.io/kait/stores/index.md#a-restart-in-a-test).

### Read what a tool answered

The result of a tool call goes to the model as a `Message.ToolOutput` in the next request, so it is in `requests` of the
model that was asked next. Its `text` is what the model reads, and `isError` is true when the call failed or was refused.
With several calls, find yours by `toolCallId`.

### What the script must hold

| The model | Which step it answers with | The model of the resumed run holds |
|---|---|---|
| `FakeModel.scripted`, `FakeModel.ofSteps`, `FakeModel(steps)` | The next one no call has taken. A new model starts at its first. | only the replies that are left; the same model object goes on where it was |
| `FakeModel.byRound` (experimental) | The one for the number of assistant messages in the request | the whole script, in the same object or a new one |
| `FakeModel.byPrompt` (experimental) | The same, in the script of the prompt it finds in the request | the whole scripts |
| `FakeModel { request -> ... }` | What your function returns | what your function needs |

Use `byRound` for a run that stops while it waits for the model: the resumed run sends the same request again and gets the
same reply. `ofSteps` in the same object would give it the next one. A middleware that takes assistant messages out of the
request changes the count of `byRound`.

A model that is asked past its last step throws an `AssertionError`, so the test fails also where your code catches
`Exception`. `remainingSteps` counts for the first row only; for the others it is always 0.

## `runTest` or `runBlocking`

One project can need both. The clock of `runTest` is virtual: it jumps over a delay, also while work on a real thread is
still running.

| The test | Use |
|---|---|
| [`verifyWrites`](https://ryvn-dev.github.io/kait/guide/verify/index.md) and [`searchMoves`](https://ryvn-dev.github.io/kait/guide/search-moves/index.md) | `runTest`, so that retries and leases take no time |
| [`verifyEffects`](https://ryvn-dev.github.io/kait/guide/verify/index.md#stop-a-service-at-each-commit) | `runTest`, or `runBlocking` when the service works on threads of its own |
| An agent with the [SQL tools](https://ryvn-dev.github.io/kait/guide/sql-tools/index.md#testing) | `runBlocking`: their queries run on real threads, and under `runTest` the agent's `timeout` passes too early (KAIT-E103) |
| An agent with a scripted model and tools that do not wait | either |

## Tools that write

For a service without an agent of Kait, [stop it at each commit](https://ryvn-dev.github.io/kait/guide/verify/index.md#stop-a-service-at-each-commit) with
`verifyEffects` (experimental), also when [Quarkus or Spring Boot](https://ryvn-dev.github.io/kait/guide/quarkus-spring-boot/index.md) opens its connections.

For an application whose tools write, [search for a history that writes twice](https://ryvn-dev.github.io/kait/guide/verify/index.md). `verifyWrites` (experimental)
stops the application at every change it stores, and loses or delays its outside calls.

To test what a model could do with your tools, [search the model's moves](https://ryvn-dev.github.io/kait/guide/search-moves/index.md): `searchMoves` (experimental)
plays the model, with no script, and looks for a sequence of calls that breaks a rule of yours.

`keep(dir)` in either keeps [what it found](https://ryvn-dev.github.io/kait/guide/verify/index.md#keep-a-found-history-as-a-test) and
[what the agent promises](https://ryvn-dev.github.io/kait/guide/verify/index.md#keep-what-was-searched-as-a-file), such as the approval of a tool, as files in your
repository. The test then fails when an approval is taken out, until somebody accepts that with a reason. For an agent
without a search, or the one your application builds for production, `checkPromises(dir, agent)` compares the settings
[alone](https://ryvn-dev.github.io/kait/guide/verify/index.md#check-the-agent-of-production).

## A store of your own

Authors of an execution store can run `ExecutionStoreContract` (experimental) from `kait-test` against their store
([stores](https://ryvn-dev.github.io/kait/stores/index.md)).
