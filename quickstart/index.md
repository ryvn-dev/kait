# Quickstart

> Kait 0.4.0-alpha.2. All pages: https://ryvn-dev.github.io/kait/llms.txt

This page begins with a test for a service you already have. Then it goes from an empty directory to an agent and its test.
Neither needs an account or an API key. After that come a real model, a first tool that reads, a streamed answer, and a test
of a tool call. To build an agent, start at [your first agent](#your-first-agent).

> **Note:** These pages describe `0.4.0-alpha.2`, which is on Maven Central. The API may change before 1.0. The
> [changelog](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.2/CHANGELOG.md) lists what to change when you upgrade.

## Test the service you already have

The test stops your service at each commit of its database, starts it again, and fails when a caller is then told something
else than without a stop. The service keeps its framework and its code, and Kait is only in the test. It is experimental.

### 1. Take a service

This one cancels a booking and stands in for yours. In an empty directory, create `src/main/kotlin/BookingDesk.kt`:

```kotlin
import javax.sql.DataSource

class BookingDesk(private val database: DataSource) {
    fun cancel(id: String): String = database.connection.use { connection ->
        val statement = connection.prepareStatement("DELETE FROM bookings WHERE id = ?")
        statement.setString(1, id)
        if (statement.executeUpdate() == 1) "Booking $id is cancelled." else "There is no booking $id."
    }
}
```

### 2. Write the test

Create `src/test/kotlin/BookingDeskTest.kt`:

```kotlin
@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.test.verifyEffects
import kotlinx.coroutines.test.runTest
import org.sqlite.SQLiteDataSource
import java.io.File
import kotlin.test.Test

class BookingDeskTest {
    @Test
    fun `a guest who cancels is told so wherever the service stops`() = runTest {
        verifyEffects(app = { BookingDesk(stopping(kept { newDatabase() })) }) {
            call("cancel") { it.cancel("b1") }
        }
    }

    private fun newDatabase() = SQLiteDataSource().apply {
        url = "jdbc:sqlite:${File.createTempFile("desk", ".db")}"
        connection.use { connection ->
            connection.createStatement().executeUpdate("CREATE TABLE bookings (id TEXT PRIMARY KEY, status TEXT)")
            connection.createStatement().executeUpdate("INSERT INTO bookings VALUES ('b1', 'booked')")
        }
    }
}
```

- `app` builds the service. It is called again after every stop, so make in it all that the service keeps in memory.
- `stopping(...)` wraps the `DataSource` that the service gets. The search stops the service at the commits through it.
- `kept { ... }` makes the database once for each history, so it is still there when the service starts again.
- `call` is what a caller asks for, such as one HTTP request. A caller who got no answer asks again.

This is the whole `build.gradle.kts`. In a project of your own, `kait-test` and `kotlinx-coroutines-test` are what to add:

```kotlin
plugins { kotlin("jvm") version "2.5.0" }
repositories { mavenCentral() }
dependencies {
    testImplementation("io.github.ryvn-dev:kait-test:0.4.0-alpha.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    testImplementation("org.xerial:sqlite-jdbc:3.55.0.0")
    testImplementation(kotlin("test"))
}
tasks.test {
    useJUnitPlatform()
    testLogging.showStandardStreams = true
    testLogging.setExceptionFormat("full")
}
```

`settings.gradle.kts` needs one line: `rootProject.name = "booking-desk"`.

With Maven, start from [this `pom.xml`](https://ryvn-dev.github.io/kait/compatibility/index.md#with-maven). It has `kait-test`, the coroutines test library and the
JUnit one. The test needs one more dependency, the JDBC driver of its database, here SQLite:

```xml
<dependency>
    <groupId>org.xerial</groupId>
    <artifactId>sqlite-jdbc</artifactId>
    <version>3.55.0.0</version>
    <scope>test</scope>
</dependency>
```

The dependency `kait` and the serialization plugin of that `pom.xml` are for the agent further down. This part needs neither.

### 3. Run it and read the story

Run `gradle test`, or `mvn test`. The test fails, and the report says what a caller goes through:

```text
verifyEffects found a counterexample. Broken rule: A stop changes nothing that a caller is told. [...]
[...]
  1. The caller calls "cancel".
  2. The database carries out commit#1 (DELETE FROM bookings).
  3. The process stops right after commit#1 [stop-after@commit#1].
  4. A new process starts.
  5. The caller calls "cancel" again.
  6. The database carries out commit#2 (DELETE FROM bookings: 0 rows).
  7. "cancel" returns "There is no booking b1.".
```

The booking was cancelled, and the guest who asks again hears that there never was one.

### 4. Repair the service

Keep the row and store what was done in it. A repeat finds the row and gives the first answer:

```kotlin
import javax.sql.DataSource

class BookingDesk(private val database: DataSource) {
    fun cancel(id: String): String = database.connection.use { connection ->
        val statement = connection.prepareStatement("UPDATE bookings SET status = 'cancelled' WHERE id = ?")
        statement.setString(1, id)
        if (statement.executeUpdate() == 1) "Booking $id is cancelled." else "There is no booking $id."
    }
}
```

Run the test again. It passes, and the report says what was played and, in its last part, what was not:

```text
[...]
Without a fault the commits were: commit#1 (UPDATE bookings).
verifyEffects: no counterexample found in 26 histories of these kinds:
[...]
```

### 5. Keep the story

Add `keep(Path.of("src/test/resources/kait/cancel-booking"))` under the `call` line, with `import java.nio.file.Path`, before
you repair a service of your own. The search then writes what it finds into that folder. Commit it: every later run plays it
first, so the test fails again when the fault comes back.
[Keep a found history as a test](https://ryvn-dev.github.io/kait/guide/verify/index.md#keep-a-found-history-as-a-test) has the rest.

### Your own service

| Your service | Read |
|---|---|
| gets a `DataSource`, on any framework | [Stop a service at each commit](https://ryvn-dev.github.io/kait/guide/verify/index.md#stop-a-service-at-each-commit) |
| is on Quarkus or Spring Boot, which open the connections | [Test a service on Quarkus or Spring Boot](https://ryvn-dev.github.io/kait/guide/quarkus-spring-boot/index.md) |
| is on LangChain4j | [Search a service on LangChain4j](https://ryvn-dev.github.io/kait/guide/langchain4j/index.md) |
| pays, mails or calls another system | [A write that leaves the database](https://ryvn-dev.github.io/kait/guide/verify/index.md#a-write-that-leaves-the-database) |
| has its tests in Java | [From Java](https://ryvn-dev.github.io/kait/guide/verify/index.md#from-java) |

## Your first agent

A scripted model stands in for the real one, so you need no key and no network once Gradle has the libraries. You need
JDK 17 or newer and Gradle. The first agent takes three steps.

### 1. Write the agent and its test

The agent has one tool, which pays a payout. In an empty directory, create `src/test/kotlin/PayoutsTest.kt`:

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
  to](https://ryvn-dev.github.io/kait/approval-in-the-loop/index.md#who-a-turn-belongs-to) says when to name one.
- `FakeModel` answers from a script: first it asks for the tool, then it says "Paid."

### 2. Write the build file

This is the whole `build.gradle.kts`:

```kotlin
plugins {
    kotlin("jvm") version "2.5.0"
    kotlin("plugin.serialization") version "2.5.0"
    application
}
repositories { mavenCentral() }
dependencies {
    implementation("io.github.ryvn-dev:kait:0.4.0-alpha.2")
    testImplementation("io.github.ryvn-dev:kait-test:0.4.0-alpha.2")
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
[this `pom.xml`](https://ryvn-dev.github.io/kait/compatibility/index.md#with-maven). When you add more Kait modules,
[the BOM `kait-bom`](https://ryvn-dev.github.io/kait/modules/index.md#one-version-for-all-modules) names their version once.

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
verifyWrites: no counterexample found in 332 histories of these kinds:
  1 without a fault
  31 of 31 with one fault
  300 of 300 with two faults, seed 0
```

The report also lists what it did not search, and what the setup of the agent leaves open. One of these is yours to
settle: when the bank's answer is lost, the call throws, and the payout stays open until your code has asked the bank.
[A recovery that passes](https://ryvn-dev.github.io/kait/guide/verify/index.md#a-recovery-that-passes) does that.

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

[Search for a history that writes twice](https://ryvn-dev.github.io/kait/guide/verify/index.md) has the test for an application of your own.

## Ask a real model

The same project can run a program with a model of OpenAI. This step needs an API key.

### 1. Write the program

Create `src/main/kotlin/Main.kt`:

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
[KAIT-E225](https://ryvn-dev.github.io/kait/errors/index.md#kait-e225):

```text
Exception in thread "main" dev.ryvn.kait.KaitConfigurationException: KAIT-E225: openAi has no apiKey for api.openai.com, which needs one, so nothing was sent. Set the environment variable OPENAI_API_KEY, which is read for https://api.openai.com when you pass no apiKey, or pass apiKey = ApiKey(...). A server that needs no key, such as Ollama or vLLM, takes its own baseUrl.
```

If the key is wrong, the first call fails with HTTP 401 and [KAIT-E301](https://ryvn-dev.github.io/kait/errors/index.md#kait-e301):

```text
Exception in thread "main" dev.ryvn.kait.ProviderException: KAIT-E301: Provider error (HTTP 401) from https://api.openai.com/v1/chat/completions: <message from OpenAI> The server refused the key: check OPENAI_API_KEY or the apiKey you passed.
```

The [error reference](https://ryvn-dev.github.io/kait/errors/index.md) has every error code, and what to do about it. A model on your own machine, such as
Ollama, takes `baseUrl = "http://localhost:11434/v1"` and no key: see [Models](https://ryvn-dev.github.io/kait/guide/models/index.md).

## Give it a tool

A tool is a function the model can ask for, with a `@Serializable` data class for its arguments. Replace `Main.kt`:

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
fails, see [Tools](https://ryvn-dev.github.io/kait/guide/tools/index.md).

## Watch it answer

`agent.stream` gives the answer piece by piece as a Kotlin `Flow` ([Streaming](https://ryvn-dev.github.io/kait/guide/streaming/index.md)). In
`Main.kt`, replace the `println` line with this, and add the import at the top of the file:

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

- [Tools](https://ryvn-dev.github.io/kait/guide/tools/index.md): read tools, and tools that change things
- [Approval by a person](https://ryvn-dev.github.io/kait/guide/approval/index.md): stop before a change until someone decides
- [Record a write of your own code](https://ryvn-dev.github.io/kait/guide/record-a-write/index.md): a refund or a booking that a repeated request does not make
  again, in Kotlin or Java, without an agent
- [Structured output](https://ryvn-dev.github.io/kait/guide/structured-output/index.md): a data class back instead of text
- [Memory and per-request context](https://ryvn-dev.github.io/kait/guide/memory/index.md): a conversation over several turns
- [Ktor](https://ryvn-dev.github.io/kait/guide/ktor/index.md): serve an agent over HTTP
- [Go to production](https://ryvn-dev.github.io/kait/guide/production/index.md): the defaults, and what to decide before real users
- [Errors](https://ryvn-dev.github.io/kait/errors/index.md): every `KAIT-E` code and what to do about it
- [Examples](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.2/examples/README.md): small apps that build in the repository
