# Releasing Kait

Kait is released from a local machine. Building and publishing need
only a JDK 21 on the `PATH`; the Linux gate before a tag also needs
Docker, which runs it on JDK 21 and repeats the release rehearsal on
JDK 17. The documentation site and the npm package also need Python
3.11 or newer on macOS or Linux, and the npm package Node.js 22 or
newer. Commands are shown for Windows (`gradlew.bat`, PowerShell) and
macOS/Linux (`./gradlew`).

CI: GitHub Actions runs `.github/workflows/ci.yml` on every push to
`main` and on pull requests. It is a second check: the gates in step 3
are still run by hand before a release. The workflow holds the same
Linux gate: on `ubuntu-latest` with JDK 17 and JDK 21, it runs
`./gradlew --console=plain preflight scorecard reliabilityTable --continue`
with a PostgreSQL service container and `KAIT_TEST_POSTGRES_URL` set,
so the PostgreSQL store contract in `kait-store-jdbc` runs instead of
being skipped. It reads the repository only, needs no secrets, and
never publishes. The reports of a run hold the record of the PostgreSQL
tests on its commit, which an upload needs (step 7). To run that
contract by hand, set `KAIT_TEST_POSTGRES_URL` to a JDBC URL that
carries the credentials, for example `jdbc:postgresql://localhost:5432/kait?user=kait&password=kait`.

Artifacts: `io.github.ryvn-dev:kait` (the default dependency: no code
of its own, `api` dependencies on `kait-core`, `kait-middleware`, and
`kait-openai`), `kait-api`, `kait-core`, `kait-middleware`,
`kait-openai`, `kait-ktor`, `kait-test`, `kait-store-jdbc`,
`kait-mcp`, `kait-otel`, `kait-rag`, `kait-rag-langchain4j`,
`kait-rag-pdf`, `kait-strategies`, `kait-tools-code`,
`kait-tools-files`, `kait-tools-sheets`, `kait-tools-sql`, and `kait-bom`, which has no code and gives the
others one version. `kait-api` arrives with `kait-core`; everything
from `kait-ktor` on is not part of `kait`. `kait-store-jdbc`
(published from 0.2.0-alpha.2 on) and the modules after it in this
list (published from 0.3.0-alpha.1 on, `kait-tools-files` from
0.4.0-alpha.1 on) are experimental, `kait-bom` apart. The POMs of `kait-store-jdbc`, `kait-tools-sheets` and
`kait-tools-sql` name no JDBC driver and that of `kait-otel` no
OpenTelemetry SDK; these stay the application's own dependencies.
`gradle/modules.txt` is the checked list. The version is set in one
place, `version` in the root `build.gradle.kts`. The npm package of the
documentation server, `@ryvn-dev/kait` in `site/docs-server`, is
published under the same version: step 2 copies it, and
`checkDocsServerVersion` fails when the two differ. Publishing uses the
[`com.vanniktech.maven.publish`](https://vanniktech.github.io/gradle-maven-publish-plugin/central/)
Gradle plugin against the Sonatype Central Portal.

Credentials are never stored in the repository, in `gradle.properties`
inside the repository, or in shell history files. Supply them at run
time as environment variables in the shell session you publish from.

Only the owner does what needs his credentials: the Central Portal
account and namespace, the user token, the signing key, putting
credentials in a shell, the signing dry run, the upload, **Publish**,
the npm account and `npm publish`. The push to `main`, the tag and the
documentation site need a GitHub login that may push, and the hosted
documentation server a token for it; the owner can leave these to
whoever prepares the release. Everything else on this page needs no
credentials and uploads nothing.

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
7. For the npm package, have an npm account that may publish under the
   scope `@ryvn-dev`, with two-factor authentication switched on. On
   the page of the package, under **Settings**, **Publishing access**,
   choose **Require two-factor authentication and disallow tokens**, so
   that no token can publish it.

## Every release

Steps 1 to 4 are the pre-tag sequence; they need no publishing
credentials. Steps 5 to 9 and 12 are owner only. The tests of a commit
run once, in step 3: the upload in step 7 runs no test and asks for the
record of that run. Each step says where its commands run: the
repository checkout (its root directory), the clean copy in
`/tmp/kait-release`, or a Windows machine.

1. In the repository checkout, start from a clean checkout of the
   commit you want to release: `git status` shows nothing to commit
   and `HEAD` is `origin/main`.
2. In the repository checkout, make the release commit locally
   and do not push it yet. Set the release version in
   `build.gradle.kts` (`version = "..."`) and copy it to the npm
   package, which writes its `package.json` and `package-lock.json`
   and prints the version:

   ```bash
   npm --prefix site/docs-server version "$(sed -n 's/^ *version = "\(.*\)"$/\1/p' build.gradle.kts)" --no-git-tag-version
   ```

   Cut the version section in `CHANGELOG.md`: rename
   `## [Unreleased]` to `## [<version>] - <YYYY-MM-DD>` and drop its
   "Nothing has been released" sentence. Nobody else cuts a version
   section; between releases all changes go under `[Unreleased]`. Then
   check every install snippet:

   ```
   git grep -n "io.github.ryvn-dev:" -- README.md llms.txt llms-full.txt docs examples/README.md
   ```

   Every line must use the release version or `$kaitVersion`, and an
   artifact listed above, the default install must be `io.github.ryvn-dev:kait` (plus
   `kait-ktor` for Ktor routes, `kait-test` on test scope, and
   `kait-store-jdbc` for the JDBC stores), and the "not yet published"
   / "not yet on Maven Central" lines in README.md, `llms.txt`,
   `llms-full.txt`, `AGENTS.md`, `DESIGN.md` and `docs/` must go, and so
   must every line that calls what this release ships unreleased ("not
   released yet", "the next release publishes it", "fixed for the next
   release", "after <the last version>"), in those files and in the
   READMEs of the modules and the examples. Some of them
   wrap across two lines, so search for the shorter phrases and read
   every line it prints:

   ```
   git grep -n -i -E "not yet|not released|next release|unreleased|after [0-9]+\.[0-9]+\.[0-9]+" -- README.md llms.txt llms-full.txt AGENTS.md DESIGN.md docs examples site "kait*/README.md"
   ```

   A line about something still to come ("Not yet: ...") stays; a line
   about what this release ships is reworded to the release version.

   Commit.
3. Run the gates on that commit before it reaches `main`, in this
   order, and stop at the first one that is not `BUILD SUCCESSFUL`.
   If one fails, nothing has reached `main`: drop the local release
   commit, fix the problem in a normal change, and start again at
   step 1. The Linux gates (sub-steps 1, 3 and 4) and the npm package
   (sub-step 7) are required; the Windows gate (sub-step 5) is
   recommended.

   1. Linux gate in Docker, on a clean copy of the commit so no local
      build output or untracked file takes part. Start in the
      repository checkout, in a macOS/Linux shell; the commands copy
      the commit to `/tmp/kait-release` and run there:

      ```bash
      rm -rf /tmp/kait-release && mkdir /tmp/kait-release
      git archive HEAD | tar -x -C /tmp/kait-release
      cd /tmp/kait-release
      docker network create kait-gate
      docker run -d --name kait-gate-pg --network kait-gate \
        -e POSTGRES_USER=kait -e POSTGRES_PASSWORD=kait -e POSTGRES_DB=kait postgres:17
      docker run --rm --network kait-gate -v "$PWD":/w -v kait-gradle-cache:/root/.gradle -w /w \
        -e KAIT_TEST_POSTGRES_URL='jdbc:postgresql://kait-gate-pg:5432/kait?user=kait&password=kait' eclipse-temurin:21-jdk \
        ./gradlew --console=plain preflight scorecard reliabilityTable --rerun-tasks
      docker rm -f -v kait-gate-pg && docker network rm kait-gate
      docker run --rm -v "$PWD":/w -v kait-gradle-cache:/root/.gradle -w /w eclipse-temurin:17-jdk \
        ./gradlew --console=plain rehearseRelease --rerun-tasks
      mkdir -p "$OLDPWD/release-records" && cp release-records/*.properties "$OLDPWD/release-records/"
      ```

      The first Gradle command is the gate on JDK 21; the second repeats
      the release rehearsal on JDK 17, the oldest JDK Kait supports. The
      last line brings the record of the PostgreSQL tests into the
      repository checkout, where the upload looks for it (step 7).
      The copy has no `.git`; `git archive` writes the hash of the
      commit into `gradle/release-guard/commit.txt`, and the record takes
      it from there. The gate may run on another machine: bring its file
      in `release-records/` over in the same way.

      It needs network access for Maven Central and the Gradle plugin
      portal (the consumer project resolves its plugins there).
   2. Read what the gates checked; each is part of `preflight`:
      - Tests: every module is cleaned, built, and tested, including
        the README and `docs/production.md` example contract tests in
        `kait-test` and `kait-ktor`. With `KAIT_TEST_POSTGRES_URL` set,
        as in step 1, `preflight` prints `PostgreSQL record:
        release-records/<commit>.properties`, or why it wrote none.
        Without it the PostgreSQL tests of `kait-store-jdbc`,
        `kait-strategies` and `kait-ktor` are skipped, and `preflight`
        ends with
        `PostgreSQL: <n> of <m> PostgreSQL tests SKIPPED ...;
        requirePostgresSuite is required before a release`: a green
        preflight then says nothing about the PostgreSQL store, and the
        upload in step 7 refuses the commit. The tests of
        `kait-tools-code` that start containers are skipped where no
        Docker daemon can start one, so also in the Linux gate, whose
        container has none; the line
        `Docker: ...` of `preflight` counts them. When
        `kait-tools-code/src/main` changed since the commit that [code
        tools](docs/guide/code-tools.md#state-of-the-evidence) names,
        run `kait-tools-code/docker-tests.sh` in the repository
        checkout, on a machine with a Docker daemon and a JDK 21, before
        step 1, and commit there what it reported.
      - API dumps: `checkKotlinAbi` compares every published module
        with its committed `<module>/api/<module>.api` (`kait/api/kait.api`
        is empty on purpose: the module has no code), and
        `checkCoreBudget` / `checkMiddlewareBudget` /
        `checkStoreJdbcBudget` / `checkToolsSqlBudget` /
        `checkOpenTelemetryBudget` / `checkRagBudget` /
        `checkRagLangChain4jBudget` /
        `checkRagPdfBudget` / `checkStrategiesBudget` /
        `checkToolsCodeBudget` / `checkToolsFilesBudget` /
        `checkToolsSheetsBudget` hold the
        kait-core surface and the dependency budgets (kait-store-jdbc,
        kait-tools-sheets and kait-tools-sql may bring no JDBC driver,
        kait-otel no SDK, kait-tools-code no Docker library),
        and `checkDataClasses`
        allows only the public data classes listed in
        `gradle/data-classes.txt`. A failure means the
        public API changed: review the change, run `updateKotlinAbi`
        (and `updateCoreBudget` for kait-core) in the repository
        checkout, commit the dumps in their own commit, and start again
        at step 1. Never update dumps on the release commit just to
        make the gate pass.
      - API text: `checkApiText` compares the
        `META-INF/kait/<artifactId>.api.txt` inside every library jar
        with what the module's sources give now and with its committed
        API dump, and fails when the jars of two modules share a path
        under `META-INF/kait/`. The file is generated by
        `generateApiText` at build time and never committed.
      - npm package: `checkDocsServerVersion` compares the version in
        `site/docs-server/package.json` and `package-lock.json` with
        `build.gradle.kts`; its message has the command that copies it.
      - Reports: `scorecard` and `reliabilityTable` write
        `build/reports/scorecard.md` and `build/reports/reliability.md`
        from the test results. `reliabilityTable` fails when a test
        class whose name holds Contract, Middleware, Stream, Retry,
        Timeout or Cancel has no line in
        `gradle/reliability-scenarios.txt`; its message names the class
        and the line to add. Naming the two tasks beside `preflight`,
        as step 1 does, runs each once.
      - Release rehearsal: `rehearseRelease` (run it alone with
        `./gradlew rehearseRelease`) holds the checks below. Every
        module that `gradle/modules.txt` marks as published is published
        unsigned to `build/preflight-repo`, `kait-bom` included, and
        `verifyPublishedArtifacts` checks each module has a jar, sources
        jar, javadoc jar, POM and Gradle module metadata, that the POM
        has name, description, url, license, developer and scm, that
        POM scopes and module metadata variants declare the same
        dependencies, that jar and sources jar hold the same
        `META-INF/kait/<artifactId>.api.txt`, headed with the module's
        name and version, and that the jar pins its module name. Each
        javadoc jar must hold the module's Dokka HTML: an `index.html`
        and a page for a public class from `<module>/api/<module>.api`,
        or for a public function where the module has no class
        (`kait` has no code, so its javadoc jar holds only a manifest).
        `kait-bom` must hold a POM and module metadata, no jar, and
        list every other published module at this version and nothing
        else.
        No POM may put a test library (JUnit, kotlin-test,
        coroutines-test, Ktor test host or client mock) in compile or
        runtime scope, `kait-test` included: `ExecutionStoreContract`
        is compiled against JUnit Jupiter API, and the store author
        declares JUnit Jupiter; no POM may declare `runtime` a
        library whose classes appear in the module's public API.
      - External consumer: the separate project in
        `preflight/consumer` resolves `kait`, `kait-ktor`, and
        `kait-test` from there only (other groups from Maven Central).
        It runs a `FakeModel` agent with a `kait-middleware` listener,
        a `kait-ktor` route whose `kait-openai` model calls a stub
        Chat Completions endpoint, and builds the default OpenAI
        client. It also runs a third-party strategy built only on the
        public API (acceptance scenario 12, `docs/acceptance-scenarios.md`).
        `preflightConsumer` counts the `@Test` functions in
        `preflight/consumer/src/test/kotlin`, fails unless the results
        in `build/preflight-consumer/test-results/test` report that
        many tests with no failure and none skipped, and prints
        `External consumer: <n> tests, 0 failures, 0 skipped.`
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
      - BOM consumer: `preflight/bom-consumer` names a version for
        `kait-bom` alone. Every Kait module it resolves must have that
        version; it runs one agent with `kait-rag`, `kait-tools-sql` and
        `kait-otel`, offers tools through `kait-mcp`, runs
        `PassageSearchContract` from the test fixtures of `kait-rag`,
        searches a LangChain4j store in memory with
        `kait-rag-langchain4j`, reads a PDF with `kait-rag-pdf`, imports a CSV file with
        `kait-tools-sheets`, asks two branches with `kait-strategies`,
        reads a text file with `kait-tools-files`, and reads the
        contract of `kait-tools-code`, which starts no container.
      - Oldest consumer Kotlin of `kait-mcp`: `preflightMcpKotlinFloor`
        builds `preflight/mcp-kotlin-floor` with the plugins at
        `kotlin-mcp-consumer-floor`, compiles one `mcpTools` import
        against the `kait-mcp` jar and the MCP Kotlin SDK of the build,
        and runs it; it must print
        `kait-mcp import compiled by Kotlin <floor> (metadata ...)`.
        `checkKotlinFloor` fails when docs/compatibility.md states
        another floor for `kait-mcp`. The first run downloads those
        plugins; later runs work offline.
      - Maven-style consumer: `preflight/maven-consumer` resolves Kait
        from the POMs only, ignoring the Gradle module metadata, as
        Maven does. It checks that every adapter (`kait-middleware`,
        `kait-openai`, `kait-ktor`, `kait-test`, `kait-store-jdbc`,
        `kait-mcp`, `kait-otel`, `kait-rag`, `kait-rag-langchain4j`,
        `kait-rag-pdf`,
        `kait-strategies`, `kait-tools-code`, `kait-tools-files`,
        `kait-tools-sheets`,
        `kait-tools-sql`) puts `kait-api` and its kotlinx dependencies
        on a consumer's compile classpath and never `kait-core`, that
        `kait-rag-pdf` puts Apache PDFBox on the runtime classpath
        only, that `kait-store-jdbc`, `kait-tools-sheets` and
        `kait-tools-sql` bring no JDBC driver (`org.xerial:sqlite-jdbc`,
        `org.postgresql:postgresql`), `kait-otel` no OpenTelemetry SDK,
        `kait-rag-langchain4j` no more of LangChain4j than its core,
        `kait-rag` no JUnit and `kait-mcp` no Ktor engine to the compile
        or runtime classpath, and that the POM of `kait-bom` supplies
        the version of a module named without one. It runs a
        `FakeModel` agent on the class path, then
        runs it again with every jar on the module path and checks each
        Kait class loads from its pinned module. Its `contractTest`
        extends `ExecutionStoreContract` with one case of its own,
        declaring JUnit Jupiter API and engine itself, as a store
        author does; `kait-test` must put no JUnit on a consumer's
        compile or runtime classpath.
      - Module path: `preflightModulePath` checks that every published
        jar's manifest pins `Automatic-Module-Name` (`kait` is
        `dev.ryvn.kait`, the others `dev.ryvn.kait.<suffix>`), then
        compiles a `module-info.java` that requires them all. It fails
        with "reads package ... from both" when two artifacts share a
        package.
      - In the repository checkout, `git status` shows only the
        unpushed release commit and nothing to commit.

   3. Real Maven, in `/tmp/kait-release` right after the Linux gate,
      which left the artifacts in `build/preflight-repo`
      (needs network for Maven's own plugins and for Kait's third-party
      dependencies; Kait itself comes only from that directory):

      ```bash
      docker run --rm -v "$PWD":/w -w /w/preflight/maven-project maven:3-eclipse-temurin-21 \
        mvn -B -ntp -Dmaven.repo.local=/tmp/m2 \
        -Dkait.version="$(sed -n 's/^ *version = "\(.*\)"$/\1/p' build.gradle.kts)" verify exec:java
      ```

      The version comes from `build.gradle.kts`, so the project tests the
      artifacts this release built; its `pom.xml` has no version of its
      own, and Maven stops with an invalid version when the option is
      missing.

      `preflight/maven-project` is a plain `pom.xml` that depends on
      `kait`, `kait-ktor`, and `kait-test`, compiles a quickstart agent
      with `kotlin-maven-plugin`, declares `kotlin-stdlib` at the
      compiler's version as a Maven user must
      ([compatibility](docs/compatibility.md#with-maven)), runs `ExecutionStoreContract` under
      Surefire, runs the service test that the first part of the
      quickstart shows, with the SQLite driver, and runs the agent with
      `exec:java`. It must end
      `BUILD SUCCESS`, with Surefire reporting every `ExecutionStoreContract`
      case, the project's own test, `BookingDeskTest` and
      `DeletedBookingTest`, 0 failures, and
      the line `Kait quickstart built by Maven, Java 21: ...` showing the
      agent's reply. It is not part of
      `preflight`, because the offline gate cannot download Maven's
      plugins. A fresh local repository (`/tmp/m2` inside the
      container) makes sure no earlier rehearsal's jars are reused.

   4. The git steps of `releaseGuard` and of the PostgreSQL record, in
      `/tmp/kait-release`: the Docker image has no git, so
      `ReleaseGuardGitTest` and `PostgresRecordGitTest` skip there with a
      message. Run them with git installed in the same container:

      ```bash
      docker run --rm -v "$PWD":/w -v kait-gradle-cache:/root/.gradle -w /w eclipse-temurin:21-jdk \
        sh -c 'apt-get update -qq && apt-get install -y -qq --no-install-recommends git && ./gradlew --console=plain :release-guard:test --rerun-tasks'
      ```

      It builds a temporary origin and checkout and checks that a dirty
      tree, a `HEAD` ahead of or behind `origin/main`, and a version not
      newer than the latest `v*` tag on origin are refused, and that a
      clean release prints the tag command. It also checks that a record
      counts for its own commit only, that none is written when the tree
      was dirty, `HEAD` moved during the tests or `--tests` left some
      out, and that one made in a `git archive` copy is accepted in the
      checkout. The 13 tests of the two classes must not be skipped
      (`gradle/release-guard/build/test-results/test`).

   5. Windows gate, recommended, on a Windows machine (also run once
      per batch of changes, not only before a release). To get the
      unpushed commit there, push it from the repository checkout to a
      branch that is not `main`
      (`git push origin HEAD:refs/heads/release-check`), check that
      branch out on the Windows machine, and run:

      ```
      gradlew.bat preflight
      ```

      Delete the branch afterwards
      (`git push origin --delete release-check`). Without a Windows
      machine, skip this sub-step: the Linux gates above are the
      required ones.

   6. Fresh-project install test, recommended, in `/tmp/kait-release`
      right after the Linux gate. Publish every module unsigned to a
      Maven repository inside the Gradle cache volume, nothing uploaded:

      ```bash
      docker run --rm -v "$PWD":/w -v kait-gradle-cache:/root/.gradle -w /w eclipse-temurin:21-jdk \
        ./gradlew --console=plain --offline publishToMavenLocal -Dmaven.repo.local=/root/.gradle/kait-install-m2
      ```

      In a new directory outside the repository, make a Gradle Kotlin
      project (a copy of `gradlew` and `gradle/wrapper` is enough to
      build it) that resolves `io.github.ryvn-dev` only from
      `/root/.gradle/kait-install-m2` (`exclusiveContent`) and depends on
      `kait`, `kait-store-jdbc`, `kait-test` and the PostgreSQL driver.
      Its `main` takes a phase: `start` starts a turn on a `FakeModel`
      that answers from the history (a fresh JVM has no call count),
      with a write tool declared with `requireApproval` over a
      `JdbcExecutionStore` on PostgreSQL, and prints
      `Turn.AwaitingApproval`; `approve-resume` lists the pending
      approval, decides it with `decideAsApprover` and resumes; and
      `resume-again` resumes once more. Build it with
      `./gradlew --offline installDist` in the same image, then start a
      PostgreSQL container on a network of its own and run each phase
      in its own container, so each is a new JVM:

      ```bash
      docker network create kait-install-test
      docker run -d --name kait-install-test --network kait-install-test \
        -e POSTGRES_USER=kait -e POSTGRES_PASSWORD=kait -e POSTGRES_DB=kait postgres:17-alpine
      for phase in start approve-resume resume-again; do
        docker run --rm --network kait-install-test \
          -e DB_URL='jdbc:postgresql://kait-install-test:5432/kait?user=kait&password=kait' \
          -v "$PWD":/p -w /p eclipse-temurin:21-jdk build/install/<project>/bin/<project> $phase
      done
      ```

      The write must run once, in `approve-resume`, and `resume-again`
      must get KAIT-E126 `RunFinished` with the write still counted
      once. Run the example's own PostgreSQL test against the same
      database too, then remove the container, its volume and the
      network:

      ```bash
      docker run --rm --network kait-install-test \
        -e KAIT_TEST_POSTGRES_URL='jdbc:postgresql://kait-install-test:5432/kait?user=kait&password=kait' \
        -v "$PWD":/w -v kait-gradle-cache:/root/.gradle -w /w eclipse-temurin:21-jdk \
        ./gradlew --console=plain --offline :examples:approval-ktor-postgres:test
      docker rm -f -v kait-install-test && docker network rm kait-install-test
      ```

      `PostgresApprovalServiceTest` must report 1 test, not skipped.

   7. npm package, back in the repository checkout:

      ```bash
      (cd site/docs-server && npm ci && npm run build-package)
      ```

      Step 12 publishes this package when the release can no longer be
      changed, so whatever breaks it must show here. The command builds
      the site, tests the package, packs it and tries it, and publishes
      nothing. It must end with
      `The pages are those of Kait <version>`, and `git status` must
      still show nothing to commit.
4. Back in the repository checkout (`cd` to its root; the
   `/tmp/kait-release` copy has no `.git`, so nothing below works
   there): push the release commit to `main` (`git push origin
   HEAD:main`) and run the release guard:

   ```
   gradlew.bat releaseGuard
   ./gradlew releaseGuard
   ```

   It fetches `origin` (tags included), reads nothing else from the
   network, and stops unless the working tree is clean, `HEAD` is
   `origin/main`, and the version in `build.gradle.kts` is newer than the
   latest `v*` tag by semantic-version order (`0.1.0-alpha.1` <
   `0.1.0-alpha.2` < `0.1.0-beta.1` < `0.1.0`; no `-SNAPSHOT`). Its last
   line is the exact tag command for step 11. Every Central upload task
   (step 7) runs it again first, with `checkPostgresRecord`, and stops
   when either fails. Run `./gradlew checkPostgresRecord` here too: it
   needs no credentials, and it says now whether the upload will accept
   the record of step 3. Steps 5 to 9 and 11 to 13 run in the
   repository checkout.
5. Open a new terminal for the credentials, so they disappear when it
   closes, and `cd` to the repository root in it. PowerShell:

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
6. Dry run of signing, still without uploading:

   ```
   gradlew.bat cleanPreflightRepository publishAllPublicationsToPreflightRepository
   ./gradlew cleanPreflightRepository publishAllPublicationsToPreflightRepository
   ```

   Every `.jar`, `.pom`, and `.module` under
   `build/preflight-repo/io/github/ryvn-dev/` must now have a matching
   `.asc` file. Verify one: `gpg --verify <file>.pom.asc <file>.pom`.
7. Upload to the Central Portal as a deployment that is not released
   yet:

   ```
   gradlew.bat publishToMavenCentral
   ./gradlew publishToMavenCentral
   ```

   The build runs `releaseGuard` and `checkPostgresRecord` first, and no
   test. `checkPostgresRecord` stops the upload unless
   `release-records/<commit>.properties` says that the `Postgres*` test
   classes of `kait-store-jdbc`, `kait-strategies` and `kait-ktor` ran
   with none skipped on exactly the commit at `HEAD`, and the working
   tree is clean. The gate of step 3 made that file. It trusts the file:
   it holds the commit, the time, the JDK and the number of tests of
   each module, and nothing stops a person from writing one by hand.

   Without a record of this commit, make one before you open the
   terminal of step 5, once. It takes as long as the tests of three
   modules (30 minutes and more). `requirePostgresSuite` runs them, writes
   the record and prints `PostgreSQL suite: <n> tests, none skipped` with
   the number of each module; it stops before the tests when
   `KAIT_TEST_POSTGRES_URL` is not set, the tree is dirty, or `--tests`
   or `-x` leaves tests out, and after them when one was skipped. It
   needs a PostgreSQL database (Docker; stop it afterwards with
   `docker stop kait-release-pg`):

   ```
   docker run -d --rm --name kait-release-pg -p 5432:5432 -e POSTGRES_USER=kait -e POSTGRES_PASSWORD=kait -e POSTGRES_DB=kait postgres:17
   ```

   PowerShell:
   `$env:KAIT_TEST_POSTGRES_URL = "jdbc:postgresql://localhost:5432/kait?user=kait&password=kait"`;
   macOS/Linux:
   `export KAIT_TEST_POSTGRES_URL='jdbc:postgresql://localhost:5432/kait?user=kait&password=kait'`.
   Then:

   ```
   gradlew.bat requirePostgresSuite
   ./gradlew requirePostgresSuite
   ```

   The everyday `preflight` skips those tests without a database, writes
   no record, and says so in its last lines.

   The upload sends the deployment to the Portal and ends. It does not
   wait for the Portal to validate it, and prints
   `Skipping deployment validation!`; it never releases it
   (`automaticRelease = false` in `build.gradle.kts`, which no Gradle
   property overrides).
8. Open **Deployments** on <https://central.sonatype.com>. Wait for the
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
   - `kait-store-jdbc`
   - `kait-mcp`
   - `kait-otel`
   - `kait-rag`
   - `kait-rag-langchain4j`
   - `kait-rag-pdf`
   - `kait-strategies`
   - `kait-tools-code`
   - `kait-tools-files`
   - `kait-tools-sheets`
   - `kait-tools-sql`
   - `kait-bom`
   <!-- published-artifacts:end -->

   This list is `gradle/modules.txt` rows marked `published`;
   `checkModuleManifest` fails when they differ. Each artifact has jar,
   sources, javadoc, pom, module, and `.asc` files, except `kait-bom`,
   which has only pom, module and their `.asc`. `kait-rag` also has
   `-test-fixtures.jar` and `-test-fixtures-sources.jar`. The `kait` jar and
   sources jar hold only a manifest and `META-INF/kait/kait.api.txt`,
   and its javadoc jar only a manifest. Every
   other javadoc jar holds that module's Dokka HTML, from the publishing
   plugin's `JavadocJar.Dokka("dokkaGeneratePublicationHtml")` option.
9. Press **Publish** on the deployment. Release is permanent: a
   published version can never be changed or deleted. Then close the
   terminal that holds the credentials.
10. Verify after 10 to 30 minutes:
    `https://repo1.maven.org/maven2/io/github/ryvn-dev/kait-core/<version>/`
    lists the files, and a new project that depends on
    `io.github.ryvn-dev:kait:<version>`, `kait-ktor`, and `kait-test`
    resolves from `mavenCentral()` alone. Resolve `kait-rag` without a
    version through `platform("io.github.ryvn-dev:kait-bom:<version>")`
    in the same project.
11. Tag the released commit with the last line `releaseGuard` printed
    (`git tag v<version> <commit>`), then `git push origin v<version>`.
    Then publish the documentation site from that commit, as
    [site/README.md](site/README.md#publish-it) says.
12. Owner: publish the npm package of the documentation server from the
    same commit, once its site is up: the package holds the pages of that
    site, and its search returns their addresses. The commands run in
    `site/docs-server`.

    1. Build the package:

       ```bash
       cd site/docs-server
       npm ci
       npm run build-package
       ```

       It builds the site (`./gradlew site`) and `dist/index.json` from
       it, runs `npm test`, and packs
       `dist/ryvn-dev-kait-<version>.tgz`. Then `scripts/try-package.js`
       serves the tarball from a registry on this machine and uses it as
       a user will: `npx`, an empty npm cache, an empty directory. The
       last lines must be:

       ```text
       kait-docs <version> answered after <n> ms
       search_kait_docs found https://ryvn-dev.github.io/kait/..., and read_kait_page returned <n> characters of it
       The pages are those of Kait <version>
       ```

    2. List what would be published, without publishing it:

       ```bash
       npm publish ./dist/ryvn-dev-kait-<version>.tgz --tag latest --dry-run
       ```

       It must show `version: <version>`, `total files: 8` (`LICENSE`,
       `README.md`, `package.json`, `dist/index.json` and four files in
       `src/`) and `with tag latest and public access (dry-run)`. A
       warning that you are not logged in is expected here. Keep the
       `./`: npm reads `dist/<name>` as a GitHub repository.
    3. Publish:

       ```bash
       npm login
       npm publish ./dist/ryvn-dev-kait-<version>.tgz --tag latest
       ```

       npm asks for the second factor and must end with
       `+ @ryvn-dev/kait@<version>`. This is permanent: a published
       version can never be changed or used again, not even after it was
       removed.

       The tag is always written out. npm refuses a version with a
       suffix, such as `0.3.0-alpha.1`, without one, and everybody runs
       `@ryvn-dev/kait@latest`. As long as every Kait release has a
       suffix, the newest is `latest`. From the first release without a
       suffix on, `latest` stays on the newest release without one, and
       a release with a suffix is published with `--tag next`.
    4. Check what the registry has:

       ```bash
       npm view @ryvn-dev/kait dist-tags --json --prefer-online
       npm view @ryvn-dev/kait@<version> dist.shasum --prefer-online
       shasum dist/ryvn-dev-kait-<version>.tgz
       (cd "$(mktemp -d)" && npm_config_cache="$PWD/cache" npx --yes @ryvn-dev/kait@latest --version)
       ```

       `latest` must be `<version>`, the two checksums the same, and the
       last command must print `<version>`. When the registry still
       gives the state before, wait some minutes and ask again. When
       `next` is listed with an older version than `latest`, remove it:
       `npm dist-tag rm @ryvn-dev/kait next`. Then `npm logout`.
    5. Deploy the hosted server with the same `dist/index.json`, as
       [CONTRIBUTING.md](site/docs-server/CONTRIBUTING.md#the-hosted-server)
       says.

    When `npm publish` ends with an error or without an answer, do not
    run it again before you know what the registry has:

    ```bash
    npm view @ryvn-dev/kait@<version> dist.shasum --prefer-online
    ```

    - `E404`, some minutes later too: nothing was published. Remove the
      cause (`ENEEDAUTH` means `npm login`) and publish the same tarball
      again.
    - The checksum of your tarball: it was published, and only the answer
      was lost. Go on with the checks. When `latest` is not this version:
      `npm dist-tag add @ryvn-dev/kait@<version> latest`.
    - Another checksum: another tarball has this version, and it cannot
      be replaced. Go on as for a bad release
      ([below](#dropping-a-bad-release)).
13. Add a new empty `## [Unreleased]` section above the released one
    in `CHANGELOG.md`, commit, and push to `main`. The version in
    `build.gradle.kts` stays the released one: Kait has no `-SNAPSHOT`
    or development version (see "No snapshot channel"), and the next
    release commit (step 2) sets the next version.
    Then set `kait-released` in `gradle/libs.versions.toml` to the
    released version and, with `KAIT_TEST_POSTGRES_URL` set and
    `pg_dump` on the `PATH`, run
    `./gradlew :released-version:writeStoredRuns`. It resolves the new
    artifacts from Maven Central and has them store runs in every phase
    under `kait-store-jdbc/src/test/resources/released/<version>`;
    commit that directory and keep the older ones, which the tests also
    read and continue. Then run `./gradlew :kait-store-jdbc:test`. It
    runs processes of `kait-released` beside this build, and processes
    of `kait-released-earlier`, in the same file: an earlier release
    whose processes may still run beside this version
    (`docs/compatibility.md`). A test that now fails with
    `kait-released` shows where the new release differs from the one
    before. Keep that test for the release the docs name, as in
    `EarlierReleaseTurnsTest`, and add a test of what the new release
    does, as in `NewestReleaseTurnsTest`. `kait-upgraded-from` is the
    release whose processes `TwoVersionTest` runs beside this build and
    against which `CompiledConsumerTest` is compiled. Both
    `kait-released-earlier` and `kait-upgraded-from` stay as long as
    `docs/compatibility.md` tells how to upgrade from that release; move
    them with that page and with the tests.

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

## The BOM

`kait-bom` is a Gradle `java-platform`: it constrains every module in
`publishedModules` (`build.gradle.kts`) to the version of the build, and
`verifyPublishedArtifacts` fails when one is missing. A module added to
`publishedModules` is in the BOM without another step. It lists Kait's
own modules only. A third-party version in it would override the
version an application or its framework chose, and Kait has no reason
to pick those. Every artifact has the same version, the experimental
ones included, so one BOM covers them. Revisit when an artifact gets a
version of its own.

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
3. The npm package after `npm publish`: this version cannot be replaced
   either. Give `latest` back to the last good version and put a warning
   on the bad one:

   ```bash
   npm dist-tag add @ryvn-dev/kait@<last good version> latest
   npm deprecate @ryvn-dev/kait@<version> "<what is wrong>"
   ```

   The package has Kait's version, so the corrected one comes with the
   next Kait release.
