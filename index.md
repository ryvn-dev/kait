# AI agents in ordinary Kotlin

> Kait 0.3.0-alpha.1. All pages: https://ryvn-dev.github.io/kait/llms.txt

<img src="assets/kait-kite.png" alt="A kite drawn in coloured pencil, the mark of Kait" width="150" class="kait-kite">

Kait is a Kotlin library for building AI agents. You write a function, a few data classes and your tools. Kait runs the
conversation with the model: it offers your tools, checks the arguments, runs your code, and tells you what happened,
even when a write may or may not have gone through.

Alpha: `0.3.0-alpha.1` is on Maven Central, and the API may change before 1.0.

**Gradle**

```kotlin title="build.gradle.kts"
dependencies {
    implementation("io.github.ryvn-dev:kait:0.3.0-alpha.1")
}
```

**Your coding agent**

```text title="Paste into Cursor, Claude Code or Codex"
Add Kait (io.github.ryvn-dev:kait:0.3.0-alpha.1) to this Gradle project and write a first agent.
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

- [**Quickstart**](https://ryvn-dev.github.io/kait/quickstart/index.md): an agent and its test without a key, then a real model and a first tool
- [**Use Kait with a coding agent**](https://ryvn-dev.github.io/kait/guide/coding-agents/index.md): give it this documentation to read
- [**Recipes**](https://ryvn-dev.github.io/kait/documentation/index.md#recipes): one task, one whole program: retry a tool call, approve one, a chat endpoint
- [**Tools**](https://ryvn-dev.github.io/kait/guide/tools/index.md): let the model call your code, and keep control of the calls that change something
- [**Errors**](https://ryvn-dev.github.io/kait/errors/index.md): what a `KAIT-E` code means, and what to do
- [**All pages**](https://ryvn-dev.github.io/kait/documentation/index.md), with one sentence each
