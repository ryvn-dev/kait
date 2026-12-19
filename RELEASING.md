# Releasing Kait

Kait is released from a local machine. The only requirement is a JDK 21
on the `PATH`; no Docker, WSL, bash, or CI service is needed. Commands
are shown for Windows (`gradlew.bat`, PowerShell) and macOS/Linux
(`./gradlew`).

Artifacts: `io.github.ryvn-dev:kait-core`, `kait-middleware`,
`kait-openai`, `kait-ktor`, `kait-test`. The version is set in one place, `version` in the root
`build.gradle.kts`. Publishing uses the
[`com.vanniktech.maven.publish`](https://vanniktech.github.io/gradle-maven-publish-plugin/central/)
Gradle plugin against the Sonatype Central Portal.

Credentials are never stored in the repository, in `gradle.properties`
inside the repository, or in shell history files. Supply them at run
time as environment variables in the shell session you publish from.

## One-time setup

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

1. Start from a clean checkout of the commit you want to release:
   `git status` shows nothing to commit.
2. Set the release version in `build.gradle.kts` (`version = "..."`),
   update the README, `docs/production.md`, and `llms.txt`/`llms-full.txt`
   install snippets and `CHANGELOG.md` to match, and commit.
3. Run the preflight. It needs no credentials and uploads nothing:

   ```
   gradlew.bat preflight
   ./gradlew preflight
   ```

   It cleans every module, builds and runs all tests (including the
   README and `docs/production.md` example contract tests in `kait-test`
   and `kait-ktor`), publishes the five modules to `build/preflight-repo`,
   and builds the separate consumer project in `preflight/consumer` against those
   published artifacts only, running one `FakeModel` agent with a
   `kait-middleware` listener. Stop if it
   is not `BUILD SUCCESSFUL`.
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
   `signingInMemoryKey` is present; without it the build publishes
   unsigned artifacts, which Central rejects.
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
   deployment to reach **Validated** and check it lists `kait-core`,
   `kait-middleware`, `kait-openai`, `kait-ktor`, and `kait-test` with the expected
   version, each with jar, sources, javadoc, pom, module, and `.asc`
   files.
8. Press **Publish** on the deployment. Release is permanent: a
   published version can never be changed or deleted.
9. Close the terminal that holds the credentials.
10. Verify after 10 to 30 minutes:
    `https://repo1.maven.org/maven2/io/github/ryvn-dev/kait-core/<version>/`
    lists the files, and a new project that depends on
    `io.github.ryvn-dev:kait-core:<version>` and `kait-test` resolves
    from `mavenCentral()` alone.
11. Tag the released commit: `git tag v<version>` and
    `git push origin v<version>`.
12. Set the next development version in `build.gradle.kts`, add a new
    `Unreleased` section to `CHANGELOG.md`, and commit.

## Dropping a bad release

1. Before **Publish**: press **Drop** on the deployment in the Portal.
   Nothing reaches Maven Central. Fix the problem, then repeat from
   step 3 of "Every release" with the same version.
2. After **Publish**: the version cannot be removed. Fix the problem,
   release the next version (for example `0.1.0-alpha.2`), and record
   in `CHANGELOG.md` that the previous version must not be used.
