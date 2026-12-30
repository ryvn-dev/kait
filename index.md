# AI agents in ordinary Kotlin

> Kait 0.4.0-alpha.1. All pages: https://ryvn-dev.github.io/kait/llms.txt

<img src="assets/kait-kite.png" alt="A kite drawn in coloured pencil, the mark of Kait" width="150" class="kait-kite">

Kait is a library for building AI agents, and a test kit that also works on a service without one.

- **You have a service:** [test the service you already have](#test-the-service-you-already-have)
- **You are starting an agent:** [build an agent](#build-an-agent)
- **You are a coding agent, or work with one:** [one prompt to paste](https://ryvn-dev.github.io/kait/guide/coding-agents/index.md#one-prompt-to-paste)

Alpha: `0.4.0-alpha.1` is on Maven Central, and the API may change before 1.0.

## Test the service you already have

The test stops your service at each commit of its database, starts it again, and fails when a caller is then told something
else than without a stop. The service keeps its framework and its code. It is experimental.

```kotlin title="src/test/kotlin/BookingDeskTest.kt"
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

For a desk that deletes the booking and then answers, it fails and tells this story:

```text
  1. The caller calls "cancel".
  2. The database carries out commit#1 (DELETE FROM bookings).
  3. The process stops right after commit#1 [stop-after@commit#1].
  4. A new process starts.
  5. The caller calls "cancel" again.
  6. The database carries out commit#2 (DELETE FROM bookings: 0 rows).
  7. "cancel" returns "There is no booking b1.".
```

[The quickstart](https://ryvn-dev.github.io/kait/quickstart/index.md#test-the-service-you-already-have) has the service, the build file and the repair.

## Build an agent

Kait is a Kotlin library for building AI agents. You write a function, a few data classes and your tools. Kait runs the
conversation with the model: it offers your tools, checks the arguments, runs your code, and tells you what happened,
even when a write may or may not have gone through.

**Gradle**

```kotlin title="build.gradle.kts"
dependencies {
    implementation("io.github.ryvn-dev:kait:0.4.0-alpha.1")
}
```

**Your coding agent**

```text title="Paste into Cursor, Claude Code or Codex"
Add Kait (io.github.ryvn-dev:kait:0.4.0-alpha.1) to this Gradle project and write a first agent.
Read https://ryvn-dev.github.io/kait/llms.txt first and follow the links you need.
```

```kotlin title="src/main/kotlin/Main.kt"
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

## What to read next

- [**Quickstart**](https://ryvn-dev.github.io/kait/quickstart/index.md): a test for a service you have, then an agent and its test without a key, a real model and a first tool
- [**Use Kait with a coding agent**](https://ryvn-dev.github.io/kait/guide/coding-agents/index.md): give it this documentation to read
- [**Recipes**](https://ryvn-dev.github.io/kait/documentation/index.md#recipes): one task, one whole program: retry a tool call, approve one, a chat endpoint
- [**Tools**](https://ryvn-dev.github.io/kait/guide/tools/index.md): let the model call your code, and keep control of the calls that change something
- [**Errors**](https://ryvn-dev.github.io/kait/errors/index.md): what a `KAIT-E` code means, and what to do
- [**All pages**](https://ryvn-dev.github.io/kait/documentation/index.md), with one sentence each
