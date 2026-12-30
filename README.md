<p align="center"><img src="site/theme/assets/kait-kite.png" alt="A kite drawn in coloured pencil, the mark of Kait" width="160"></p>

# Kait

[![Maven Central](https://img.shields.io/maven-metadata/v.svg?metadataUrl=https%3A%2F%2Frepo1.maven.org%2Fmaven2%2Fio%2Fgithub%2Fryvn-dev%2Fkait%2Fmaven-metadata.xml&label=maven-central)](https://central.sonatype.com/artifact/io.github.ryvn-dev/kait)
[![CI](https://github.com/ryvn-dev/kait/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/ryvn-dev/kait/actions/workflows/ci.yml?query=branch%3Amain)
[![Kotlin](https://img.shields.io/badge/kotlin-2.2%2B-blue.svg?logo=kotlin)](https://kotlinlang.org)
[![JDK](https://img.shields.io/badge/JDK-17%2B-blue.svg)](docs/compatibility.md)
[![Status](https://img.shields.io/badge/status-alpha-orange.svg)](docs/compatibility.md)
[![Docs](https://img.shields.io/badge/docs-ryvn--dev.github.io%2Fkait-blue.svg)](https://ryvn-dev.github.io/kait/)
[![License](https://img.shields.io/github/license/ryvn-dev/kait)](LICENSE)

AI agents in ordinary Kotlin.

> Status: alpha. `0.3.0-alpha.1` is on Maven Central, and the API may change before 1.0.
> This page describes that version. The [changelog](CHANGELOG.md) lists what to change when you upgrade.

Kait is a library for building AI agents, and a test kit that also works on a service without one.

| You | Start here |
|---|---|
| have a service | [Test the service you already have](#test-the-service-you-already-have): stop it at each commit, and see what its callers are told |
| are starting an agent | [Build an agent](#build-an-agent): a first agent and its test, without a key |
| are a coding agent, or work with one | [Use Kait with a coding agent](docs/guide/coding-agents.md#one-prompt-to-paste): one prompt to paste, and what to read |

## Test the service you already have

A service commits its work and stops before it answers. The caller asks again: what is the caller told? `verifyEffects` in
`kait-test` (experimental) stops your service at each commit of its database, starts it again, and fails when a caller is
then told something else than without a stop. The service keeps its framework and its code. Kait is only in the test.

> Not yet on Maven Central: `0.3.0-alpha.1` does not include `verifyEffects`, the next release publishes it. Until then run
> the test in a clone of this repository, where the service is repaired: `./gradlew :examples:doc-snippets:test --tests "*readme.service.BookingDeskTest"`.

This service, `src/main/kotlin/BookingDesk.kt`, cancels a booking. It stands in for yours:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/service/deleted/BookingDesk.kt -->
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

The test, `src/test/kotlin/BookingDeskTest.kt`, builds the service around a database that the search can stop:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/service/BookingDeskTest.kt -->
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

<details><summary>The whole <code>build.gradle.kts</code></summary>

<!-- illustrative: Gradle build file; the version is the release on Maven Central. -->
```kotlin
plugins { kotlin("jvm") version "2.5.0" }
repositories { mavenCentral() }
dependencies {
    testImplementation("io.github.ryvn-dev:kait-test:0.3.0-alpha.1")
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

</details>

The search makes a repeat by running the block of `call` again, so a repeat is the same call with the same arguments, a
request id included: write the id as a fixed text, such as `it.redeem("ann", "request-1")`. A set-up helper of your service may
run inside `kept { }`: what it commits there is how each history begins, and no place to stop.

`settings.gradle.kts` needs one line: `rootProject.name = "booking-desk"`. Run `gradle test`. The test fails, and tells the story:

```text
  1. The caller calls "cancel".
  2. The database carries out commit#1 (DELETE FROM bookings).
  3. The process stops right after commit#1 [stop-after@commit#1].
  4. A new process starts.
  5. The caller calls "cancel" again.
  6. The database carries out commit#2 (DELETE FROM bookings: 0 rows).
  7. "cancel" returns "There is no booking b1.".
```

The booking was cancelled, and the guest hears that there never was one. Repair the service, not the test: keep the row.
Replace the statement with `UPDATE bookings SET status = 'cancelled' WHERE id = ?`, and the test passes. It prints what it
played and what it did not. The [quickstart](docs/quickstart.md#test-the-service-you-already-have) goes on from here: keep the
story as a file that every later run plays first.

For a service on [Quarkus or Spring Boot](docs/guide/quarkus-spring-boot.md), one on
[LangChain4j](docs/guide/langchain4j.md), a [payment or a mail](docs/guide/verify.md#a-write-that-leaves-the-database) and a
test [in Java](docs/guide/verify.md#from-java), see the guides.

## What to read next

- [Quickstart](docs/quickstart.md): the test above and both programs below step by step, what to do when one stops with an error, a
  first tool that reads, a streamed answer, and a test of a tool call
- [Use Kait with a coding agent](docs/guide/coding-agents.md): give it the documentation to read
- [Recipes](docs/README.md#recipes): one task and one whole program each, such as a chat endpoint or an approval
- [Guides](docs/README.md#guides): tools, structured output, memory, streaming, models, Ktor, testing, production
- [Errors](docs/errors.md): every `KAIT-E` code and what to do about it
- [Modules and requirements](docs/modules.md): what each artifact holds, and [one version for all of them](docs/modules.md#one-version-for-all-modules)
- [Why Kait, and when not to use it](docs/guide/why.md): the design, the status and the roadmap
- [Guarantees](docs/guarantees.md), [limitations](docs/limitations.md) and the [threat model](docs/threat-model.md)
- [Examples](examples/README.md): small apps that build in this repository
- [All documentation](docs/README.md)
- The same documentation as a site: <https://ryvn-dev.github.io/kait/>

## Build an agent

Kait is a Kotlin library for building AI agents. You write a function, a few data classes and your tools. Kait runs the
conversation with the model: it offers your tools, checks the arguments, runs your code, and tells you what happened,
even when a write may or may not have gone through.

### Run it without a key

These tests need no account and no API key: a scripted model stands in for the real one. You need JDK 17 or newer and
Gradle. Oldest consumer Kotlin tested: 2.2.0. The shortest test of an agent asserts what it answers. In an empty directory,
create `src/test/kotlin/HelloAgentTest.kt`:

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
        val agent = createAgent { model = FakeModel.scripted("Hello from the fake model.") }
        assertEquals("Hello from the fake model.", agent.invoke("Hi").text)
    }
}
```

The next agent has one tool, which pays a payout, and its test looks for a way to pay twice. Create
`src/test/kotlin/PayoutsTest.kt` beside the first:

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

`owner = null` means no owner: anyone who can call `resume` with this id can go on with the payout.
[Who a turn belongs to](docs/approval-in-the-loop.md#who-a-turn-belongs-to) says more. This is the whole `build.gradle.kts` for both tests:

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

`settings.gradle.kts` needs one line: `rootProject.name = "hello-kait"`. Then run `gradle test`. `verifyWrites`
(experimental) stops the application at each stored change, loses the bank's answers, repeats the request, has the model
ask once more, and combines two of these. The second test passes: it found no way to pay twice in 332 histories, and lists what
it did not try. The bank drops a repeat of the same `idempotencyKey` for as long as `keyLifetime` says.

Now make the mistake it looks for. In the tool, replace the `idempotencyKey` line with
`repeat = WriteRepeat.NewWrite,`, which makes every call a payout of its own. That test fails and prints how it is paid
twice: the model has its answer and asks once more, and then `The write with key "p1:1:0" takes effect.`
[Search for a history that writes twice](docs/guide/verify.md) has the test for an application of your own.

### Run it with a real model

In the same project, create `src/main/kotlin/Main.kt`:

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

Then set your OpenAI key and run the program. It prints one answer from the model:

```bash
export OPENAI_API_KEY=sk-...
gradle run
```

## Contributing

Issues and pull requests are welcome. If you are new, look for issues labeled
`good first issue`.

## License

Apache License 2.0. See [LICENSE](LICENSE).
