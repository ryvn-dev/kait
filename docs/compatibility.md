# Compatibility

What Kait promises about its API, and which platforms it is checked on.
This page covers the 0.x series. Kait is pre-release: the API may change
in any 0.x version.

## Platforms

| | Built with | Checked on |
|---|---|---|
| JVM bytecode | Java 17 target (`jvmTarget = 17`) in every module | JDK 21 (Temurin) for the release gate `preflight`, run by hand while GitHub Actions is switched off; `.github/workflows/ci.yml` holds the same gate on JDK 17 and 21 for when it is switched on (see RELEASING.md) |
| Kotlin | 2.5.0 | The library and the separate consumer project in `preflight/consumer` both compile with Kotlin 2.5.0 |
| Ktor (`kait-ktor`) | 3.6.3 | Ktor 3.6.3 test host |
| kotlinx.coroutines, kotlinx.serialization | 1.11.0, 1.13.0 | The same versions in every test |

These versions come from `gradle/libs.versions.toml` and the module
build files. No other Kotlin version is tested, and no JDK other
than the gate JDKs above is checked: compiling against Kait with a
Kotlin version other than 2.5.0 is not checked by any test.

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
  `withX(...)` function for every other field.
- The consumer projects in `preflight/consumer` and
  `preflight/api-consumer` build against the locally published
  artifacts, as an application and as a `kait-api`-only runtime
  would.

## Not covered

- Binary compatibility between 0.x releases is not promised for either
  stable or experimental API; recompile when you upgrade.
