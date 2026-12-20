# Releasing Kait

Kait is released from a local machine. Building and publishing need
only a JDK 21 on the `PATH`; the Linux gate before a tag also needs
Docker. Commands are shown for Windows (`gradlew.bat`, PowerShell) and
macOS/Linux (`./gradlew`).

CI: GitHub Actions is switched off for this repository, so no CI runs
today and the gates in step 3 are run by hand. `.github/workflows/ci.yml`
holds the same Linux gate for the day it is switched on: on
`ubuntu-latest` with JDK 17 and JDK 21, it runs
`./gradlew --console=plain preflight scorecard reliabilityTable --continue`
with a PostgreSQL service container and `KAIT_TEST_POSTGRES_URL` set,
so the PostgreSQL store contract in `kait-store-jdbc` runs instead of
being skipped. It reads the repository only, needs no secrets, and
never publishes. To run that contract by hand, set
`KAIT_TEST_POSTGRES_URL` to a JDBC URL that carries the credentials,
for example `jdbc:postgresql://localhost:5432/kait?user=kait&password=kait`.

Artifacts: `io.github.ryvn-dev:kait` (the default dependency: no code
of its own, `api` dependencies on `kait-core`, `kait-middleware`, and
`kait-openai`), `kait-api`, `kait-core`, `kait-middleware`,
`kait-openai`, `kait-ktor`, `kait-test`. `kait-api` arrives with
`kait-core`; `kait-ktor` and `kait-test` are not part of `kait`.
`gradle/modules.txt` is the checked list. The version is set in one
place, `version` in the root `build.gradle.kts`. Publishing uses the
[`com.vanniktech.maven.publish`](https://vanniktech.github.io/gradle-maven-publish-plugin/central/)
Gradle plugin against the Sonatype Central Portal.

Credentials are never stored in the repository, in `gradle.properties`
inside the repository, or in shell history files. Supply them at run
time as environment variables in the shell session you publish from.

Only the owner does these: the Central Portal account and namespace,
the user token, the signing key, putting credentials in a shell,
the signing dry run, the upload, **Publish**, and the tag. Everything
else on this page needs no credentials and uploads nothing.

## One-time setup (owner only)

1. Create a Central Portal account at <https://central.sonatype.com>.
   Signing in with the `ryvn-dev` GitHub account verifies the
   `io.github.ryvn-dev` namespace automatically. If the namespace does
   not show as verified under **Namespaces**, add `io.github.ryvn-dev`,
   create the temporary public GitHub repository named with the
   verification key the Portal shows, press **Verify**, and delete the
   repository once it is verified.
2. Generate a user token in the Portal: account menu, **View Account**,
   **Generate User Token**. Keep the token username and password in a
   password manager. These are the `mavenCentralUsername` and
   `mavenCentralPassword` values below, not your login.
3. Install GnuPG (Windows: Gpg4win; macOS: `brew install gnupg`) and
   create a signing key:
   `gpg --full-generate-key` (choose the default ECC or RSA 4096, set
   an expiry and a passphrase).
4. Note the key id: `gpg --list-secret-keys --keyid-format=long`. The
   short id is the last 8 hex characters of the long id.
5. Publish the public key so Central can verify signatures:
   `gpg --keyserver keyserver.ubuntu.com --send-keys <LONG_KEY_ID>`.
   Check it is found at <https://keyserver.ubuntu.com> before the first
   upload.
6. Back up the secret key outside the repository, for example in the
   password manager. Never copy it into the working tree.

## Every release

Steps 1 to 3 are the pre-tag sequence; they need no credentials.
Steps 2 and 4 to 12 are owner only.

1. Start from a clean checkout of the commit you want to release:
   `git status` shows nothing to commit.
2. Owner, in the release commit: set the release version in
   `build.gradle.kts` (`version = "..."`) and cut the version section
   in `CHANGELOG.md`: rename `## [Unreleased]` to
   `## [<version>] - <YYYY-MM-DD>` and drop its "Nothing has been
   released" sentence. Nobody else cuts a version section; between
   releases all changes go under `[Unreleased]`. Then check every
   install snippet:

   ```
   git grep -n "io.github.ryvn-dev:" -- README.md llms.txt llms-full.txt docs/production.md
   ```

   Every line must use the release version and an artifact listed
   above, the default install must be `io.github.ryvn-dev:kait` (plus
   `kait-ktor` for Ktor routes and `kait-test` on test scope), and the
   "not yet published" / "not yet on Maven Central" lines in README.md,
   `llms.txt`, and `llms-full.txt` must go. Commit, push to `main`, and
   run the release guard:

   ```
   gradlew.bat releaseGuard
   ./gradlew releaseGuard
   ```

   It fetches `origin` (tags included), reads nothing else from the
   network, and stops unless the working tree is clean, `HEAD` is
   `origin/main`, and the version in `build.gradle.kts` is newer than the
   latest `v*` tag by semantic-version order (`0.1.0-alpha.1` <
   `0.1.0-alpha.2` < `0.1.0-beta.1` < `0.1.0`; no `-SNAPSHOT`). Its last
   line is the exact tag command for step 11. Run it again right before
   step 6.
3. Run the gates on that commit, in this order, and stop at the first
   one that is not `BUILD SUCCESSFUL`:

   1. Windows gate, on the Windows machine (also run once per batch of
      changes, not only before a release):

      ```
      gradlew.bat preflight
      ```

   2. Linux gate in Docker, once per release, on a clean copy of the
      commit so no local build output or untracked file takes part.
      From the repository root (macOS/Linux shell):

      ```bash
      rm -rf /tmp/kait-release && mkdir /tmp/kait-release
      git archive HEAD | tar -x -C /tmp/kait-release
      cd /tmp/kait-release
      docker run --rm -v "$PWD":/w -v kait-gradle-cache:/root/.gradle -w /w eclipse-temurin:21-jdk \
        ./gradlew --console=plain preflight scorecard reliabilityTable --rerun-tasks
      docker run --rm -v "$PWD":/w -v kait-gradle-cache:/root/.gradle -w /w eclipse-temurin:17-jdk \
        ./gradlew --console=plain rehearseRelease --rerun-tasks
      ```

      The second command repeats the release rehearsal on JDK 17, the
      oldest JDK Kait supports.

      It needs network access for Maven Central and the Gradle plugin
      portal (the consumer project resolves its plugins there).
   3. Read what the gates checked; each is part of `preflight`:
      - Tests: every module is cleaned, built, and tested, including
        the README and `docs/production.md` example contract tests in
        `kait-test` and `kait-ktor`.
      - API dumps: `checkKotlinAbi` compares every published module
        with its committed `<module>/api/<module>.api` (`kait/api/kait.api`
        is empty on purpose: the module has no code), and
        `checkCoreBudget` / `checkMiddlewareBudget` hold the kait-core
        surface and both dependency budgets, and `checkDataClasses`
        allows only the public data classes listed in
        `gradle/data-classes.txt`. A failure means the
        public API changed: review the change, run `updateKotlinAbi`
        (and `updateCoreBudget` for kait-core), commit the dumps in
        their own commit, and start again at step 1. Never update
        dumps on the release commit just to make the gate pass.
      - Release rehearsal: `rehearseRelease` (run it alone with
        `./gradlew rehearseRelease`) holds the checks below. All seven
        modules are published unsigned to `build/preflight-repo`, and
        `verifyPublishedArtifacts` checks each one has a jar, sources
        jar, javadoc jar, POM and Gradle module metadata, that the POM
        has name, description, url, license, developer and scm, that
        POM scopes and module metadata variants declare the same
        dependencies, and that the jar pins its module name. Each
        javadoc jar must hold the module's Dokka HTML: an `index.html`
        and a page for a public class from `<module>/api/<module>.api`
        (`kait` has no code, so its javadoc jar holds only a manifest).
        No POM may put a test library (JUnit, kotlin-test,
        coroutines-test, Ktor test host or client mock) in compile or
        runtime scope, except JUnit Jupiter API in `kait-test`, which
        `ExecutionStoreContract` needs; no POM may declare `runtime` a
        library whose classes appear in the module's public API.
      - External consumer: the separate project in
        `preflight/consumer` resolves `kait`, `kait-ktor`, and
        `kait-test` from there only (other groups from Maven Central).
        It runs a `FakeModel` agent with a `kait-middleware` listener,
        a `kait-ktor` route whose `kait-openai` model calls a stub
        Chat Completions endpoint, and builds the default OpenAI
        client. It also runs a third-party strategy built only on the
        public API (acceptance scenario 12, `docs/acceptance-scenarios.md`).
        `build/preflight-consumer/test-results/test` must show 7 tests,
        0 failures, 0 skipped.
      - API-only consumer: `preflight/api-consumer` builds a toy runtime
        against `kait-api` and `kait-test` alone and fails if `kait` or
        `kait-core` is resolved.
      - Oldest consumer Kotlin: `preflightKotlinFloor` builds
        `preflight/kotlin-floor` with the Kotlin Gradle and
        serialization plugins at `kotlin-consumer-floor`
        (`gradle/libs.versions.toml`), compiles the quickstart against
        `kait` and `kait-test`, and runs it; it must print
        `Kait quickstart compiled by Kotlin <floor> (metadata ...)`.
        `checkKotlinFloor` fails when docs/compatibility.md or README.md
        state another floor. The first run on a machine downloads those
        plugins; later runs work offline.
      - Maven-style consumer: `preflight/maven-consumer` resolves Kait
        from the POMs only, ignoring the Gradle module metadata, as
        Maven does. It checks that every adapter (`kait-middleware`,
        `kait-openai`, `kait-ktor`, `kait-test`) puts `kait-api` and its
        kotlinx dependencies on a consumer's compile classpath and never
        `kait-core`, runs a `FakeModel` agent on the class path, then
        runs it again with every jar on the module path and checks each
        Kait class loads from its pinned module. Its `contractTest`
        extends `ExecutionStoreContract` with one case of its own,
        compiled with no JUnit declared (only a JUnit engine at run
        time), so `kait-test` must bring JUnit Jupiter API itself.
      - Module path: `preflightModulePath` checks that every published
        jar's manifest pins `Automatic-Module-Name` (`kait` is
        `dev.ryvn.kait`, the others `dev.ryvn.kait.<suffix>`), then
        compiles a `module-info.java` that requires them all. It fails
        with "reads package ... from both" when two artifacts share a
        package.
      - `git status` still shows nothing to commit.

   4. Real Maven, once per release, in `/tmp/kait-release` right after
      the Linux gate, which left the artifacts in `build/preflight-repo`
      (needs network for Maven's own plugins and for Kait's third-party
      dependencies; Kait itself comes only from that directory):

      ```bash
      docker run --rm -v "$PWD":/w -w /w/preflight/maven-project maven:3-eclipse-temurin-21 \
        mvn -B -ntp -Dmaven.repo.local=/tmp/m2 verify exec:java
      ```

      `preflight/maven-project` is a plain `pom.xml` that depends on
      `kait`, `kait-ktor`, and `kait-test`, compiles a quickstart agent
      with `kotlin-maven-plugin`, runs `ExecutionStoreContract` under
      Surefire, and runs the agent with `exec:java`. It must end
      `BUILD SUCCESS`, with Surefire reporting 37 tests, 0 failures, and
      the line `Kait quickstart built by Maven, Java 21: ...` showing the
      agent's reply. It is not part of
      `preflight`, because the offline gate cannot download Maven's
      plugins. A fresh local repository (`/tmp/m2` inside the
      container) makes sure no earlier rehearsal's jars are reused.

   5. `releaseGuard`'s git steps, once per release in
      `/tmp/kait-release`: the Docker image has no git, so
      `ReleaseGuardGitTest` skips there with a message. Run it with git
      installed in the same container:

      ```bash
      docker run --rm -v "$PWD":/w -v kait-gradle-cache:/root/.gradle -w /w eclipse-temurin:21-jdk \
        sh -c 'apt-get update -qq && apt-get install -y -qq --no-install-recommends git && ./gradlew --console=plain :release-guard:test --rerun-tasks'
      ```

      It builds a temporary origin and checkout and checks that a dirty
      tree, a `HEAD` ahead of or behind `origin/main`, and a version not
      newer than the latest `v*` tag on origin are refused, and that a
      clean release prints the tag command. Its 5 tests must not be
      skipped (`gradle/release-guard/build/test-results/test`).
4. Open a new terminal for the credentials, so they disappear when it
   closes. PowerShell:

   ```powershell
   function Read-Secret($prompt) { [System.Net.NetworkCredential]::new("", (Read-Host $prompt -AsSecureString)).Password }
   $env:ORG_GRADLE_PROJECT_mavenCentralUsername = Read-Host "Token username"
   $env:ORG_GRADLE_PROJECT_mavenCentralPassword = Read-Secret "Token password"
   $env:ORG_GRADLE_PROJECT_signingInMemoryKeyPassword = Read-Secret "Key passphrase"
   $env:ORG_GRADLE_PROJECT_signingInMemoryKey = (gpg --armor --export-secret-keys <LONG_KEY_ID> | Out-String)
   ```

   macOS/Linux:

   ```bash
   read -r -p "Token username: " ORG_GRADLE_PROJECT_mavenCentralUsername
   read -r -s -p "Token password: " ORG_GRADLE_PROJECT_mavenCentralPassword; echo
   read -r -s -p "Key passphrase: " ORG_GRADLE_PROJECT_signingInMemoryKeyPassword; echo
   ORG_GRADLE_PROJECT_signingInMemoryKey="$(gpg --armor --export-secret-keys <LONG_KEY_ID>)"
   export ORG_GRADLE_PROJECT_mavenCentralUsername ORG_GRADLE_PROJECT_mavenCentralPassword \
     ORG_GRADLE_PROJECT_signingInMemoryKeyPassword ORG_GRADLE_PROJECT_signingInMemoryKey
   ```

   Optionally set `ORG_GRADLE_PROJECT_signingInMemoryKeyId` to the short
   key id if the key has subkeys. Signing is switched on only when
   `signingInMemoryKey` is set and not blank. Without it, any task that
   publishes to a repository other than `build/preflight-repo`
   (`publishToMavenCentral`, `publish`) fails before the first task
   runs. A build also fails if the repository's `gradle.properties`
   sets any signing or Central credential property.
5. Dry run of signing, still without uploading:

   ```
   gradlew.bat cleanPreflightRepository publishAllPublicationsToPreflightRepository
   ./gradlew cleanPreflightRepository publishAllPublicationsToPreflightRepository
   ```

   Every `.jar`, `.pom`, and `.module` under
   `build/preflight-repo/io/github/ryvn-dev/` must now have a matching
   `.asc` file. Verify one: `gpg --verify <file>.pom.asc <file>.pom`.
6. Upload to the Central Portal as a deployment that is not released
   yet:

   ```
   gradlew.bat publishToMavenCentral
   ./gradlew publishToMavenCentral
   ```

   The build uploads the deployment and waits until the Portal has
   validated it; it never releases it (`automaticRelease = false` in
   `build.gradle.kts`, which no Gradle property overrides).
7. Open **Deployments** on <https://central.sonatype.com>. Wait for the
   deployment to reach **Validated** and check it lists every published
   artifact with the expected version:

   <!-- published-artifacts:start -->
   - `kait`
   - `kait-api`
   - `kait-core`
   - `kait-middleware`
   - `kait-openai`
   - `kait-ktor`
   - `kait-test`
   <!-- published-artifacts:end -->

   This list is `gradle/modules.txt` rows marked `published`;
   `checkModuleManifest` fails when they differ. Each artifact has jar,
   sources, javadoc, pom, module, and `.asc` files. The `kait` jar and
   sources jar hold only a manifest, and so does its javadoc jar. Every
   other javadoc jar holds that module's Dokka HTML, from the publishing
   plugin's `JavadocJar.Dokka("dokkaGeneratePublicationHtml")` option.
8. Press **Publish** on the deployment. Release is permanent: a
   published version can never be changed or deleted.
9. Close the terminal that holds the credentials.
10. Verify after 10 to 30 minutes:
    `https://repo1.maven.org/maven2/io/github/ryvn-dev/kait-core/<version>/`
    lists the files, and a new project that depends on
    `io.github.ryvn-dev:kait:<version>`, `kait-ktor`, and `kait-test`
    resolves from `mavenCentral()` alone.
11. Tag the released commit with the last line `releaseGuard` printed
    (`git tag v<version> <commit>`), then `git push origin v<version>`.
12. Set the next development version in `build.gradle.kts`, add a new
    empty `## [Unreleased]` section above the released one in
    `CHANGELOG.md`, and commit.

## Version policy

Versions follow semantic versioning, and `releaseGuard` orders them
that way. In an alpha (`0.1.0-alpha.N`) any API may change between
alphas, stable API included; every breaking change to stable API is
listed in `CHANGELOG.md` with an upgrade note. In a beta (`-beta.N`)
the stable API is the one intended for 1.0 and changes only to fix a
defect found in the beta, recorded the same way. From 1.0 on, stable
API keeps source and binary compatibility within a major version
(`checkKotlinAbi` guards the binary side), and breaking it needs the
next major version. Experimental API, declarations behind
`@ExperimentalKaitApi` and modules marked `experimental` in
`gradle/modules.txt`, may change or disappear in any release, before
and after 1.0.

## No BOM

Kait publishes no BOM (`kait-bom`). Every artifact has the same
version, set once in `build.gradle.kts`; `kait` pins `kait-core`,
`kait-middleware`, and `kait-openai` to its own version, and users add
`kait-ktor` and `kait-test` with that same version. Revisit when an
artifact gets a version of its own, when a module outside the default
artifact and its two add-ons is published (for example `kait-mcp` or
`kait-store-jdbc`), or when a user reports two Kait versions on one
classpath.

## No snapshot channel

Kait publishes no `-SNAPSHOT` builds, and `releaseGuard` refuses a
snapshot version. To try unreleased changes, run
`./gradlew publishToMavenLocal`, or `./gradlew rehearseRelease` and
point a project at `build/preflight-repo`. Revisit when CI is switched
on (a snapshot channel needs an unattended publisher, so credentials
in CI) or when someone outside the project needs an unreleased fix
before the next release.

## Dropping a bad release

1. Before **Publish**: press **Drop** on the deployment in the Portal.
   Nothing reaches Maven Central. Fix the problem, then repeat from
   step 1 of "Every release" with the same version.
2. After **Publish**: the version cannot be removed. Fix the problem,
   release the next version (for example `0.1.0-alpha.2`), and record
   in `CHANGELOG.md` that the previous version must not be used.
