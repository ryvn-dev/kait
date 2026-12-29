# kait-tools-files

Experimental: any of it may change in a minor release, and it needs an opt-in to `ExperimentalKaitApi`.

Tools over the text files of one folder that your application picks from the run's context on every call: the model lists,
reads and searches them, with a limit on lines, characters and time. With a check of yours it also writes and edits them,
and a write that is asked again is not made twice. The model can read every file of the folder you hand it; which files a
user may see is your application's rule.

## Add it

At the version of your other Kait modules. It is on Maven Central from the release after 0.3.0-alpha.1 and is not part of
`kait`. It brings no library of its own.

<!-- illustrative: Gradle dependency block; versions come from the release, not from a compiled source. -->
```kotlin
dependencies {
    implementation("io.github.ryvn-dev:kait:$kaitVersion")
    implementation("io.github.ryvn-dev:kait-tools-files:$kaitVersion")
}
```

## Smallest use

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/files/FileToolsGuideTest.kt#reader-agent -->
```kotlin
import dev.ryvn.kait.Agent
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.tools.files.fileTools
import java.nio.file.Path

class Clerk(val folder: Path)

@OptIn(ExperimentalKaitApi::class)
fun readerAgent(model: ChatModel): Agent<Clerk> = createAgent<Clerk> {
    this.model = model
    tools { fileTools { clerk -> clerk.folder } }
}
```

Letting the model write, settling a write whose end nobody saw, the limits, and what is refused:
[File tools](../docs/guide/file-tools.md). An application that uses them: [`examples/meeting-notes`](../examples/meeting-notes).
