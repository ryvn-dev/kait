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

Kait is a Kotlin library for building AI agents. You write a function, a few data classes and your tools. Kait runs the
conversation with the model: it offers your tools, checks the arguments, runs your code, and tells you what happened,
even when a write may or may not have gone through.

The documentation is at <https://ryvn-dev.github.io/kait/>.

## Run it without a key

This example needs no account and no API key: a scripted model stands in for the real one. The agent has one tool, which
pays a payout, and the test looks for a way to pay twice. You need JDK 17 or newer and Gradle.
Oldest consumer Kotlin tested: 2.2.0. In an empty directory, create `src/test/kotlin/PayoutsTest.kt`:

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
[Who a turn belongs to](docs/approval-in-the-loop.md#who-a-turn-belongs-to) says when to name one.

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

`settings.gradle.kts` needs one line: `rootProject.name = "hello-kait"`. Then run `gradle test`. `verifyWrites`
(experimental) stops the application at each stored change, loses the bank's answers, repeats the request, has the model
ask once more, and combines two of these. The test passes: it found no way to pay twice in 342 histories, and lists what
it did not try. The bank drops a repeat of the same `idempotencyKey` for as long as `keyLifetime` says.

Now make the mistake it looks for. In the tool, replace the `idempotencyKey` line with
`repeat = WriteRepeat.NewWrite,`, which makes every call a payout of its own. The test fails and prints how it is paid
twice: the model has its answer and asks once more, and then `The write with key "p1:1:0" takes effect.`
[Search for a history that writes twice](docs/guide/verify.md) has the test for an application of your own.

## Run it with a real model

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

## What to read next

- [Quickstart](docs/quickstart.md): both programs step by step, what to do when one stops with an error, a first tool
  that reads, a streamed answer, and a test of a tool call
- [Use Kait with a coding agent](docs/guide/coding-agents.md): give it the documentation to read
- [Recipes](docs/README.md#recipes): one task and one whole program each, such as a chat endpoint or a tool call a person
  approves
- [Guides](docs/README.md#guides): tools, structured output, memory, streaming, models, Ktor, testing, production
- [Errors](docs/errors.md): every `KAIT-E` code and what to do about it
- [Modules and requirements](docs/modules.md): what each artifact holds, and
  [one version for all of them](docs/modules.md#one-version-for-all-modules)
- [Why Kait, and when not to use it](docs/guide/why.md): the design, the status and the roadmap
- [Guarantees](docs/guarantees.md), [limitations](docs/limitations.md) and the [threat model](docs/threat-model.md)
- [Examples](examples/README.md): small apps that build in this repository
- [All documentation](docs/README.md)

## Contributing

Issues and pull requests are welcome. If you are new, look for issues labeled
`good first issue`.

## License

Apache License 2.0. See [LICENSE](LICENSE).
