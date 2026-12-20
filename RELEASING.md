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
      ```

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
      - External consumer: all seven modules are published unsigned to
        `build/preflight-repo`, and the separate project in
        `preflight/consumer` resolves `kait`, `kait-ktor`, and
        `kait-test` from there only (other groups from Maven Central).
        It runs a `FakeModel` agent with a `kait-middleware` listener,
        a `kait-ktor` route whose `kait-openai` model calls a stub
        Chat Completions endpoint, and builds the default OpenAI
        client. It also runs a third-party strategy built only on the
        public API (acceptance scenario 12, `docs/acceptance-scenarios.md`).
        `build/preflight-consumer/test-results/test` must show 7 tests,
        0 failures, 0 skipped.
      - Module path: `preflightModulePath` checks that every published
        jar's manifest pins `Automatic-Module-Name` (`kait` is
        `dev.ryvn.kait`, the others `dev.ryvn.kait.<suffix>`), then
        compiles a `module-info.java` that requires them all. It fails
        with "reads package ... from both" when two artifacts share a
        package.
      - `git status` still shows nothing to commit.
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

7. Open **Deployments** on <https://central.sonatype.com>. Wait for the
   deployment to reach **Validated** and check it lists `kait`,
   `kait-core`, `kait-middleware`, `kait-openai`, `kait-ktor`, and
   `kait-test` with the expected version, each with jar, sources,
   javadoc, pom, module, and `.asc` files. The `kait` jar and sources
   jar hold only a manifest, and every javadoc jar is empty (no Dokka
   yet).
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

## Dropping a bad release

1. Before **Publish**: press **Drop** on the deployment in the Portal.
   Nothing reaches Maven Central. Fix the problem, then repeat from
   step 1 of "Every release" with the same version.
2. After **Publish**: the version cannot be removed. Fix the problem,
   release the next version (for example `0.1.0-alpha.2`), and record
   in `CHANGELOG.md` that the previous version must not be used.
