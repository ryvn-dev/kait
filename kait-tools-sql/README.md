# kait-tools-sql

Experimental: any of it may change in a minor release, and it needs an opt-in to `ExperimentalKaitApi`.

Three read tools over a SQLite file, and no other database ([what to do for another
one](../docs/guide/sql-tools.md#data-in-another-database)): the model lists the tables, describes one, and runs a
SELECT. The connection cannot write, and every call has a limit on rows, characters and time. The model can read every
row of the database you hand it; which rows a user may see is your application's rule.

## Add it

At the version of your other Kait modules, with the SQLite driver your application runs. It is on Maven Central from
0.3.0-alpha.1 and is not part of `kait`.

<!-- illustrative: Gradle dependency block; versions come from the release, not from a compiled source. -->
```kotlin
dependencies {
    implementation("io.github.ryvn-dev:kait:$kaitVersion")
    implementation("io.github.ryvn-dev:kait-tools-sql:$kaitVersion")
    runtimeOnly("org.xerial:sqlite-jdbc:3.55.0.0")
}
```

## Smallest use

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/sql/SqlGuideTest.kt#sales-agent -->
```kotlin
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.tools.sql.ReadOnlyDatabase
import dev.ryvn.kait.tools.sql.sqlTools
import java.nio.file.Path

@OptIn(ExperimentalKaitApi::class)
fun salesAgent(model: ChatModel, file: Path): SimpleAgent {
    val sales = ReadOnlyDatabase.sqlite(file)
    return createAgent {
        this.model = model
        tools { sqlTools { sales } }
    }
}
```

A database for each tenant, the limits, and what is refused: [SQL tools](../docs/guide/sql-tools.md).
