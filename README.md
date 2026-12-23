# Kait

AI agents in ordinary Kotlin.

> Status: alpha. `0.2.0-alpha.2` is on Maven Central, and the API may change before 1.0.
> This page describes that version; the [changelog](CHANGELOG.md) lists what to change when you upgrade.

Kait is a Kotlin library for building AI agents. You write a function, a few data classes and your tools. Kait runs the
conversation with the model: it offers your tools, checks the arguments, runs your code, and tells you what happened,
also when a write may or may not have gone through.

The documentation is at <https://ryvn-dev.github.io/kait/>.

## Install

In `build.gradle.kts`:

<!-- illustrative: Gradle dependency block; the version is the release on Maven Central. -->
```kotlin
dependencies {
    implementation("io.github.ryvn-dev:kait:0.2.0-alpha.2")
}
```

You need JDK 17 or newer. Oldest consumer Kotlin tested: 2.2.0. With Maven, also
[declare `kotlin-stdlib`](docs/compatibility.md#with-maven).

## The smallest agent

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

It reads your OpenAI key from `OPENAI_API_KEY`. The [quickstart](docs/quickstart.md) has the whole build file, the command
that runs it, a first tool, and a test that needs no key.

## What to read next

- [Quickstart](docs/quickstart.md): from an empty directory to an answer, then a first tool
- [Guides](docs/README.md#guides): tools, structured output, memory, streaming, models, Ktor, testing, production
- [Errors](docs/errors.md): every `KAIT-E` code and what to do about it
- [Modules and requirements](docs/modules.md): what each artifact holds
- [Why Kait, and when not to use it](docs/guide/why.md): the design, the status and the roadmap
- [Guarantees](docs/guarantees.md), [limitations](docs/limitations.md) and the [threat model](docs/threat-model.md)
- [Examples](examples/README.md): small apps that build in this repository
- [All documentation](docs/README.md)

## Contributing

Issues and pull requests are welcome. If you are new, look for issues labeled
`good first issue`.

## License

Apache License 2.0. See [LICENSE](LICENSE).
