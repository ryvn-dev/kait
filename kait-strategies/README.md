# kait-strategies

Experimental: any of it may change in a minor release, and it needs an opt-in to `ExperimentalKaitApi`.

Strategies that keep their position in the execution store, built from the steps of a run scope. The main code depends
on `kait-api` alone (`checkStrategiesBudget`).

## Add it

At the version of your other Kait modules. It is on Maven Central after 0.2.0-alpha.2 and is not part of `kait`.

<!-- illustrative: Gradle dependency block; versions come from the release, not from a compiled source. -->
```kotlin
dependencies {
    implementation("io.github.ryvn-dev:kait:$kaitVersion")
    implementation("io.github.ryvn-dev:kait-strategies:$kaitVersion")
}
```

## What is in it

| Name | What it does |
|---|---|
| `readChildren` | Asks several read-only branches at once inside a run scope. Each answer is a read step, and the keys that were kept are one more, so a later entry returns the same answers. |
| `Keep` | Which answers are kept: `Keep.All`, `Keep.first(n)`, `Keep.atLeast(n)`. |

A refused call is `KaitConfigurationException` KAIT-E239, before any branch runs.

The page to read is [Ask several, keep n](../docs/guide/ask-several.md): the recipe in memory, the stored form and its
rules. The cases are in `src/test`: `ReadChildrenCases` runs on the in-memory store, on SQLite and, when
`KAIT_TEST_POSTGRES_URL` is set, on PostgreSQL.

A plan whose steps write or wait for a person is a loop over `turnStep`, which is on the run scope and not in this
module: [Run a plan](../docs/guide/run-a-plan.md). Its cases are here too, in `TurnStepCases`, on the same stores.

Fixed numbers, neither measured: at most 16 branches in one call, and 10 seconds of waiting for a cancelled branch
to end.
