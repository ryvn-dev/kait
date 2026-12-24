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

> Status: alpha. `0.2.0-alpha.2` is on Maven Central, and the API may change before 1.0.
> This page describes that version. The [changelog](CHANGELOG.md) lists what to change when you upgrade.

Kait is a Kotlin library for building AI agents. You write a function, a few data classes and your tools. Kait runs the
conversation with the model: it offers your tools, checks the arguments, runs your code, and tells you what happened,
even when a write may or may not have gone through.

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
    implementation("io.github.ryvn-dev:kait:0.2.0-alpha.2")
}

application { mainClass.set("MainKt") }
```

`settings.gradle.kts` needs one line: `rootProject.name = "hello-kait"`. Then set your OpenAI key and run the program.
It prints one answer from the model:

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
