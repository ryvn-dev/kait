# AI agents in ordinary Kotlin

<img src="assets/kait-kite.png" alt="A kite drawn in coloured pencil, the mark of Kait" width="150" class="kait-kite">

Kait is a Kotlin library for building AI agents. You write a function, a few data classes and your tools. Kait runs the
conversation with the model: it offers your tools, checks the arguments, runs your code, and tells you what happened,
even when a write may or may not have gone through.

Alpha: `@version@` is on Maven Central, and the API may change before 1.0.

=== "Gradle"

    <!-- illustrative: Gradle dependency block; the site build puts the version in. -->
    ```kotlin title="build.gradle.kts"
    dependencies {
        implementation("io.github.ryvn-dev:kait:@version@")
    }
    ```

=== "Your coding agent"

    ```text title="Paste into Cursor, Claude Code or Codex"
    Add Kait (io.github.ryvn-dev:kait:@version@) to this Gradle project and write a first agent.
    Read @site@llms.txt first and follow the links you need.
    ```

<!-- snippet: examples/hello/src/main/kotlin/Main.kt -->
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

- [**Quickstart**](../docs/quickstart.md): an agent and its test without a key, then a real model and a first tool
- [**Use Kait with a coding agent**](../docs/guide/coding-agents.md): give it this documentation to read
- [**Recipes**](../docs/README.md#recipes): one task, one whole program: retry a tool call, approve one, a chat endpoint
- [**Tools**](../docs/guide/tools.md): let the model call your code, and keep control of the calls that change something
- [**Errors**](../docs/errors.md): what a `KAIT-E` code means, and what to do
- [**All pages**](../docs/README.md), with one sentence each
