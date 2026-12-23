# Kait

AI agents in ordinary Kotlin.

> Status: alpha. `0.2.0-alpha.2` is on Maven Central, and the API may change before 1.0.
> This page describes that version; the [changelog](CHANGELOG.md) lists what to change when you upgrade.

Kait is a Kotlin library for building AI agents. You write a function, a few data classes and your tools. Kait runs the
conversation with the model: it offers your tools, checks the arguments, runs your code, and tells you what happened,
also when a write may or may not have gone through.

The documentation is at <https://ryvn-dev.github.io/kait/>.

## Install and run the smallest agent

You need JDK 17 or newer and Gradle. Oldest consumer Kotlin tested: 2.2.0. In an empty directory, create
`src/main/kotlin/Main.kt`:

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

`build.gradle.kts`, the whole file:

<!-- illustrative: Gradle build file; the version is the release on Maven Central. -->
```kotlin
plugins {
    kotlin("jvm") version "2.5.0"
    kotlin("plugin.serialization") version "2.5.0"
    application
}

repositories { mavenCentral() }

dependencies {
    implementation("io.github.ryvn-dev:kait:0.2.0-alpha.2")
}

application { mainClass.set("MainKt") }
```

`settings.gradle.kts` needs one line: `rootProject.name = "hello-kait"`. Then set your OpenAI key and run it; it prints one
answer from the model:

```bash
export OPENAI_API_KEY=sk-...
gradle run
```

The [quickstart](docs/quickstart.md) goes on from here: what to do when it stops with an error, a first tool, a streamed
answer, and a test that needs no key.

## What to read next

- [Quickstart](docs/quickstart.md): this program step by step, then a first tool, streaming, and a test without a key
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
