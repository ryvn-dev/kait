# Kait

> A Kotlin library for building AI agents. This describes release @version@. The API may change before 1.0.

- Install: `implementation("io.github.ryvn-dev:kait:@version@")` from Maven Central, with the Gradle plugins `kotlin("jvm")` and
  `kotlin("plugin.serialization")`. JDK 17 or newer. Oldest consumer Kotlin tested: 2.2.0.
- `openAi` reads the key from `OPENAI_API_KEY`.
- Names marked experimental need `@file:OptIn(ExperimentalKaitApi::class)`, or for the whole module
  `kotlin { compilerOptions { optIn.add("dev.ryvn.kait.ExperimentalKaitApi") } }` in `build.gradle.kts`.
- After 0.2.0-alpha.2 each jar holds its module's public API as text: `META-INF/kait/<artifactId>.api.txt`.
- The links below are plain Markdown. The same address without `index.md` is the page for people.

The smallest agent:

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

The smallest agent with a tool. `readTool` is for a function that only looks something up; one that changes something is a
`writeTool`, which does not compile without a check of each call:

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
