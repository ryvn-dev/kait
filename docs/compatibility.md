# Compatibility

What Kait promises about its API, and which platforms it is checked on.
This page covers the 0.x series. Kait is pre-release: the API may change
in any 0.x version.

## Platforms

Oldest consumer Kotlin tested: 2.2.0

| | Built with | Checked on |
|---|---|---|
| JVM bytecode | Java 17 target (`jvmTarget = 17`) in every module | JDK 21 (Temurin) for the release gate `preflight`, and JDK 17 (Temurin) for `rehearseRelease` before each release, both run by hand while GitHub Actions is switched off; `.github/workflows/ci.yml` holds the gate on JDK 17 and 21 for when it is switched on (see RELEASING.md) |
| Kotlin, library | Kotlin 2.5.0 compiler; the published modules' main code uses `languageVersion` and `apiVersion` 2.2, so their class metadata is version 2.2.0 | Every module's tests run on Kotlin 2.5.0 |
| Kotlin, consumer | | `preflight/kotlin-floor` with the Kotlin Gradle and serialization plugins 2.2.0; `preflight/consumer`, `preflight/api-consumer` and `preflight/maven-consumer` with 2.5.0 |
| kotlin-stdlib | POMs declare 2.2.0 | Resolved by each build: the 2.2.0 consumer runs on 2.3.21, which Ktor 3.6.3 requires |
| Ktor (`kait-openai`, `kait-ktor`) | 3.6.3 | Ktor 3.6.3 client and test host |
| kotlinx.coroutines | 1.11.0 | 1.11.0 in every test |
| kotlinx.serialization | 1.11.0 | 1.11.0 in every test |

Versions come from `gradle/libs.versions.toml` (`kotlin-consumer-floor`
is the consumer floor) and the root `build.gradle.kts`.

### What the consumer floor test proves

`preflightKotlinFloor` (part of `rehearseRelease`, so of `preflight`)
builds `preflight/kotlin-floor` against `build/preflight-repo` with the
Kotlin Gradle plugin and serialization plugin 2.2.0, on the repository's
Gradle wrapper and JDK 21. It compiles the quickstart against `kait` and
`kait-test`: `createAgent`, `openAi(...)`, a `readTool` with a
`@Serializable` input, and structured output with `invoke<T>`, then runs
it with `FakeModel` and checks the replies. The program also checks that
its own class metadata is 2.2.0, so it was compiled by a 2.2 compiler.
`checkKotlinFloor` (part of `preflight`) fails when this page or
README.md states a floor other than `kotlin-consumer-floor`.

To try another consumer Kotlin version (this downloads its plugins, so
it needs the network once):

```bash
./gradlew publishAllPublicationsToPreflightRepository
./gradlew -p preflight/kotlin-floor run \
  -PkaitRepository=file://$PWD/build/preflight-repo/ -PkaitVersion=0.1.0-alpha.1 \
  -PconsumerKotlin=<version>
```

### Measured consumer matrix

The same quickstart, compiled by each consumer Kotlin version, on Gradle
9.8.1 and JDK 21 (measured 2026-12-20):

| Consumer Kotlin | Kait compiled with language 2.5 (before) | Kait compiled with language 2.2, serialization 1.11.0 (now) |
|---|---|---|
| 2.5.0 | compiles and runs | compiles and runs (`preflight/consumer`) |
| 2.4.21 | compiles and runs | compiles and runs |
| 2.3.21 | fails: Kait, kotlin-stdlib 2.5.0 | compiles and runs |
| 2.2.21 | fails: Kait, kotlin-stdlib 2.5.0, kotlinx-serialization 1.13.0 | compiles and runs |
| 2.2.0 | not tried | compiles and runs (the gate) |
| 2.1.21 | fails | fails: Ktor 3.6.3, kotlinx-io 0.9.3, kotlinx-serialization 1.11.0, kotlin-stdlib 2.3.21 |
| 2.0.21 | fails | fails: the same, and Kait and kotlinx-coroutines 1.11.0 |

A Kotlin compiler reads class metadata up to one minor version newer
than its own. The failures read, for example, "Module was compiled with
an incompatible version of Kotlin. The binary version of its metadata is
2.3.0, expected version is 2.1.0."

### Why the floor is 2.2

- Kotlin 2.5.0 accepts no language version below 2.2: `-language-version
  1.9` fails with "Language version 1.9 is no longer supported; use
  version 2.2 or greater instead." It still accepts 2.2 with a
  deprecation warning (suppressed in the build), so a later compiler
  upgrade may raise the floor.
- Ktor 3.6.3, which `kait-openai` (in the default `kait` artifact) and
  `kait-ktor` expose, carries metadata 2.3.0 and requires kotlin-stdlib
  2.3.21. No Kotlin below 2.2 can read them, whatever Kait does.
- kotlinx-serialization 1.12.0 and later require kotlin-stdlib 2.4.10,
  which a 2.2 compiler cannot read, so Kait declares 1.11.0, the newest
  version a 2.2 consumer can compile against. A build may still resolve
  a newer one.
- kotlinx-coroutines stays at 1.11.0: Ktor 3.6.3 requires 1.11.0, so a
  lower declaration would not reach `kait` users, and its metadata
  (2.2.0) does not limit the floor.

### Not tested

- Consumer Kotlin versions other than those in the matrix, and any
  consumer Kotlin below 2.5.0 on JDK 17 or with Maven
  (`preflight/maven-project` and `preflight/maven-consumer` use 2.5.0).
- Other Gradle versions for consumers, Kotlin Multiplatform, Android.
- A `kait-api`-only consumer on Kotlin below 2.2: Kait's own metadata
  would allow 2.1, but kotlinx-serialization 1.11.0 (metadata 2.3.0)
  does not, and no test tries it.
- Mixing Kait with dependencies that require a newer kotlin-stdlib than
  the consumer's compiler can read.

## Modules

`gradle/modules.txt` lists every library module, whether it is
published, and whether the whole module is experimental. The published
modules are `kait`, `kait-api`, `kait-core`, `kait-middleware`,
`kait-openai`, `kait-ktor`, and `kait-test`. `kait-api` holds the
contracts (package `dev.ryvn.kait`); `kait-core` is the default
runtime (package `dev.ryvn.kait.core`) and brings `kait-api` in.
Providers, middleware, stores, Ktor routes and the test kit depend
on `kait-api` alone in their main code, so depending on `kait-api`
alone is enough to write a provider, middleware, store or runtime.
`kait-mcp` and `kait-store-jdbc` are experimental and unpublished:
they exist only as source in this repository, and everything in
them may change or be removed.

## Stable and experimental API

Library modules compile with Kotlin `explicitApi()`, so every public
declaration is deliberate.

- **Stable API** is every public declaration in a published module that
  is not marked `@ExperimentalKaitApi`. A release that changes or removes
  stable API in an incompatible way says so in `CHANGELOG.md`, under
  Changed or Removed, with what to use instead.
- **Experimental API** is marked `@ExperimentalKaitApi`. Using it does
  not compile until you opt in, with `@OptIn(ExperimentalKaitApi::class)`
  or the compiler option `-opt-in=dev.ryvn.kait.ExperimentalKaitApi`. It
  may change or be removed in any release. Changes are still recorded in
  `CHANGELOG.md`, but without a migration path.
- An experimental declaration becomes stable when a release removes its
  `@ExperimentalKaitApi` annotation and says so in `CHANGELOG.md`.

The API reference (`./gradlew apiDocs`, written to `build/api-docs`)
shows `@ExperimentalKaitApi` on each experimental declaration.

## How changes are caught

- Every published module has a committed API dump
  (`<module>/api/<module>.api`). `checkKotlinAbi` runs in `preflight` and
  fails when the public API differs from the dump, so an API change
  cannot be released without an explicit dump update in its own commit
  (see RELEASING.md).
- `checkCoreBudget` (for `kait-api` and `kait-core`) and
  `checkMiddlewareBudget` hold the size of the `kait-api` and
  `kait-core` surfaces and the dependency budgets of `kait-api`,
  `kait-core` and `kait-middleware`. `checkApiOnly` fails when the
  main code of a provider, middleware, store, Ktor or test-kit
  module depends on `kait-core` instead of `kait-api`, and
  `preflight/api-consumer` builds a toy runtime against the
  published `kait-api` alone.
- `checkDataClasses` fails when a published module gains a public data
  class that `gradle/data-classes.txt` does not list. A data class
  cannot gain a field without breaking binary compatibility, so a type
  that may grow is a plain class: value `equals`, `hashCode` and
  `toString`, a constructor that takes only its base fields, and a
  `withX(...)` function for each of its properties (computed
  properties and the event envelope Kait stamps excepted). A class
  with a single property, such as `Message.System` or
  `AgentEvent.Token`, gets no `withX(...)`: construct a new one.
- The consumer projects in `preflight/consumer` and
  `preflight/api-consumer` build against the locally published
  artifacts, as an application and as a `kait-api`-only runtime
  would. `preflight/kotlin-floor` builds the quickstart with the
  oldest consumer Kotlin stated above, and `checkKotlinFloor` keeps
  that statement equal to the version it uses.

## Not covered

- Binary compatibility between 0.x releases is not promised for either
  stable or experimental API; recompile when you upgrade.
