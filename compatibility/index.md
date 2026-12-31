# Compatibility

> Kait 0.4.0-alpha.2. All pages: https://ryvn-dev.github.io/kait/llms.txt

What Kait promises about its API, and which platforms it is checked on.
This page covers the 0.x series. Kait is pre-release: the API may change
in any 0.x version.

## Platforms

Oldest consumer Kotlin tested: 2.2.0

| | Built with | Checked on |
|---|---|---|
| JVM bytecode | Java 17 target (`jvmTarget = 17`) in every module | JDK 21 (Temurin) for the release gate `preflight`, and JDK 17 (Temurin) for `rehearseRelease` before each release, both run by hand before a release; `.github/workflows/ci.yml` runs the gate on JDK 17 and 21 on every push to `main` (see RELEASING.md) |
| Kotlin, library | Kotlin 2.5.0 compiler; the published modules' main code uses `languageVersion` and `apiVersion` 2.2, so their class metadata is version 2.2.0 | Every module's tests run on Kotlin 2.5.0 |
| Kotlin, consumer | | `preflight/kotlin-floor` with the Kotlin Gradle and serialization plugins 2.2.0; `preflight/consumer`, `preflight/api-consumer`, `preflight/bom-consumer` and `preflight/maven-consumer` with 2.5.0 |
| kotlin-stdlib | POMs declare 2.2.0, the floor for compiling against Kait. Kait's own dependencies need a newer one at run time: kotlinx-serialization-json 1.11.0 declares 2.3.20 and Ktor 3.6.3 declares 2.3.21 | Resolved by each build: the 2.2.0 consumer compiles with 2.2.0 and runs on 2.3.21, because Gradle takes the newest. Maven takes the 2.2.0 of Kait's POMs, so a Maven project declares its own ([With Maven](#with-maven)) |
| Ktor (`kait-openai`, `kait-ktor`) | 3.6.3 | Ktor 3.6.3 client and test host |
| kotlinx.coroutines | 1.11.0 | The catalog version in the repository's builds; not pinned, so a dependency may raise it, and no check fails then |
| kotlinx.serialization | 1.11.0 | The catalog version in the repository's builds; not pinned, so a dependency may raise it, and no check fails then |

Versions come from `gradle/libs.versions.toml` (`kotlin-consumer-floor`
is the consumer floor) and the root `build.gradle.kts`.

### What the consumer floor test checks

`preflightKotlinFloor` (part of `rehearseRelease`, so of `preflight`)
builds `preflight/kotlin-floor` against `build/preflight-repo` with the
Kotlin Gradle plugin and serialization plugin 2.2.0, on the repository's
Gradle wrapper and JDK 21. It compiles the quickstart against `kait` and
`kait-test`: `createAgent`, `openAi(...)`, a `readTool` with a
`@Serializable` input, and structured output with `invoke<T>`, then runs
it with `FakeModel` and checks the replies. The program also checks that
its own class metadata is 2.2.0, so it was compiled by a 2.2 compiler.
`checkKotlinFloor` (part of `preflight`) fails when this page or
README.md states a floor other than `kotlin-consumer-floor`, and
`DocsPagesTest` does the same for [Modules and requirements](https://ryvn-dev.github.io/kait/modules/index.md).

Oldest consumer Kotlin tested with `kait-mcp`: 2.3.21

`kait-mcp` has this floor of its own (`kotlin-mcp-consumer-floor`;
`checkKotlinFloor` fails when the line above states another), because
the MCP Kotlin SDK it brings needs a Kotlin 2.3 compiler in the build that uses it: Kotlin 2.2.0
cannot read the SDK's kotlin-stdlib 2.4.21. `preflightMcpKotlinFloor`
(part of `rehearseRelease`) builds `preflight/mcp-kotlin-floor` with
the Kotlin Gradle and serialization plugins 2.3.21 against the
`kait-mcp` jar of the build, `kait-api` from `build/preflight-repo` and
the SDK. It exports one tool with `Server.kaitTools`, imports it with
`mcpTools` over a connection inside the process, calls it, and checks
that its own class metadata is 2.3.0. It fails when a later SDK, or
`kait-mcp` itself, needs a newer compiler. It does not try any version
between 2.3.0 and 2.3.20.

A server that `kait-mcp` imports from can be on an older MCP Kotlin SDK
than `kait-mcp` is. A server on 0.2.0 or later works; a server on 0.1.0
does not, because it never answers a request whose id is a string, so
the client's `connect` ends with "Request timed out" before `kait-mcp`
is called. This was tried by hand over stdio with servers on eleven SDK
versions from 0.1.0 to 0.17.0, and no check in the build repeats it.

To try another consumer Kotlin version (this downloads its plugins, so
it needs the network once):

```bash
./gradlew publishAllPublicationsToPreflightRepository
./gradlew -p preflight/kotlin-floor run \
  -PkaitRepository=file://$PWD/build/preflight-repo/ -PkaitVersion=0.4.0-alpha.2 \
  -PconsumerKotlin=<version>
```

### Consumer versions a gate checks

The quickstart, on Gradle 9.8.1 and JDK 21:

| Consumer Kotlin | Result | Gate |
|---|---|---|
| 2.5.0 | compiles and runs | `preflight/consumer` |
| 2.2.0 | compiles and runs | `preflight/kotlin-floor` |

Other versions are not checked by any gate; try one with the command
above. A Kotlin compiler reads class metadata up to one minor version
newer than its own.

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

### kait-mcp needs Kotlin 2.3

`kait-mcp` exposes the MCP Kotlin SDK 0.17.0, which requires
kotlin-stdlib 2.4.21. A Kotlin 2.2 compiler cannot read that library, so
a build with `kait-mcp` needs Kotlin 2.3 or newer: tried once by hand,
2.2.0 fails with "Module was compiled with an incompatible version of
Kotlin" and 2.3.21 compiles and runs. The other modules compile and run
with 2.2.0; `kait-otel`, `kait-rag`, `kait-rag-langchain4j`,
`kait-rag-pdf`, `kait-strategies`, `kait-tools-code`,
`kait-tools-sheets` and `kait-tools-sql` were tried by
hand too.

The SDK also requires kotlinx-serialization-json 1.12.0, so `kait-mcp`
declares 1.12.0 where the other modules declare 1.11.0. A build with
`kait-mcp` resolves 1.12.0 for all of them.

The SDK is a 0.x library and may break its API in any minor release, so
keep the version `kait-mcp` names and upgrade the two together. The
OpenTelemetry API that `kait-otel` names (1.69.1) keeps its stable API
within 1.x, so a newer 1.x in your build is fine.

### With Maven

This is a whole `pom.xml` for the agent and test of the [quickstart](https://ryvn-dev.github.io/kait/quickstart/index.md), with sources in `src/main/kotlin`
and tests in `src/test/kotlin`; run it with `mvn test`. The first part of that page, the test of a service, needs
[one more dependency](https://ryvn-dev.github.io/kait/quickstart/index.md#2-write-the-test), the JDBC driver:

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>com.example</groupId>
    <artifactId>hello-kait</artifactId>
    <version>1.0</version>

    <properties>
        <kait.version>0.4.0-alpha.2</kait.version>
        <kotlin.version>2.5.0</kotlin.version>
        <kotlin.compiler.jvmTarget>17</kotlin.compiler.jvmTarget>
        <maven.compiler.release>17</maven.compiler.release>
        <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
    </properties>

    <dependencyManagement>
        <dependencies>
            <dependency>
                <groupId>io.github.ryvn-dev</groupId>
                <artifactId>kait-bom</artifactId>
                <version>${kait.version}</version>
                <type>pom</type>
                <scope>import</scope>
            </dependency>
        </dependencies>
    </dependencyManagement>

    <dependencies>
        <dependency>
            <groupId>org.jetbrains.kotlin</groupId>
            <artifactId>kotlin-stdlib</artifactId>
            <version>${kotlin.version}</version>
        </dependency>
        <dependency>
            <groupId>io.github.ryvn-dev</groupId>
            <artifactId>kait</artifactId>
        </dependency>
        <dependency>
            <groupId>io.github.ryvn-dev</groupId>
            <artifactId>kait-test</artifactId>
            <scope>test</scope>
        </dependency>
        <dependency>
            <groupId>org.jetbrains.kotlinx</groupId>
            <artifactId>kotlinx-coroutines-test-jvm</artifactId>
            <version>1.11.0</version>
            <scope>test</scope>
        </dependency>
        <dependency>
            <groupId>org.jetbrains.kotlin</groupId>
            <artifactId>kotlin-test-junit5</artifactId>
            <version>${kotlin.version}</version>
            <scope>test</scope>
        </dependency>
    </dependencies>

    <build>
        <sourceDirectory>src/main/kotlin</sourceDirectory>
        <testSourceDirectory>src/test/kotlin</testSourceDirectory>
        <plugins>
            <plugin>
                <groupId>org.jetbrains.kotlin</groupId>
                <artifactId>kotlin-maven-plugin</artifactId>
                <version>${kotlin.version}</version>
                <executions>
                    <execution>
                        <id>compile</id>
                        <goals><goal>compile</goal></goals>
                    </execution>
                    <execution>
                        <id>test-compile</id>
                        <goals><goal>test-compile</goal></goals>
                    </execution>
                </executions>
                <configuration>
                    <compilerPlugins>
                        <plugin>kotlinx-serialization</plugin>
                    </compilerPlugins>
                </configuration>
                <dependencies>
                    <dependency>
                        <groupId>org.jetbrains.kotlin</groupId>
                        <artifactId>kotlin-maven-serialization</artifactId>
                        <version>${kotlin.version}</version>
                    </dependency>
                </dependencies>
            </plugin>
            <plugin>
                <groupId>org.apache.maven.plugins</groupId>
                <artifactId>maven-surefire-plugin</artifactId>
                <version>3.5.4</version>
            </plugin>
        </plugins>
    </build>
</project>
```

In a `pom.xml` you already have, declare `kotlin-stdlib` yourself, at
the version of your Kotlin compiler, as above. Maven takes the nearest
declaration of a library, not the newest, so without this one it takes
the 2.2.0 that Kait's POMs declare. A program compiled by Kotlin 2.5.0
can then fail with `NoClassDefFoundError` when it runs, once it calls
something that 2.2.0 does not have.

With `kait-ktor` the version must also be 2.3.21 or newer, whatever
compiler you use: `ktor-server-core` 3.6.3 brings
`kotlin-reflect` 2.3.21, which needs classes that 2.2.0 does not have,
and the first model call fails without them. Gradle takes the newest
version by itself and needs nothing here.

### Not tested

- Consumer Kotlin versions other than 2.2.0 and 2.5.0, and any
  consumer Kotlin below 2.5.0 on JDK 17 or with Maven
  (`preflight/maven-project` and `preflight/maven-consumer` use 2.5.0).
- The BOM import and the serialization plugin of the `pom.xml` under
  [With Maven](#with-maven), at each release: `preflight/maven-project`
  uses neither. That `pom.xml` was run once by hand, on 2026-12-28 with
  Maven 3.10.3 on JDK 21: `mvn test` took 0.3.0-alpha.1 from Maven
  Central, compiled the program of the quickstart and passed two of
  its tests. The program itself was not run. Nor was the first part of
  the quickstart run with that `pom.xml`: 0.3.0-alpha.1 has no
  `verifyEffects`. `preflight/maven-project` runs the test of that part
  with the same added dependencies, against the artifacts of the release.
- Running with kotlin-stdlib forced down to the declared 2.2.0, below
  what kotlinx-serialization and Ktor declare.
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
`kait-openai`, `kait-ktor`, `kait-test`, the experimental
`kait-store-jdbc`, `kait-mcp`, `kait-otel`, `kait-rag`,
`kait-rag-langchain4j`, `kait-rag-pdf`, `kait-strategies`, `kait-tools-code`,
`kait-tools-files`, `kait-tools-sheets` and `kait-tools-sql`, and `kait-bom`, which
[names one version for all of them](https://ryvn-dev.github.io/kait/modules/index.md#one-version-for-all-modules).
`kait-api` holds the
contracts (package `dev.ryvn.kait`); `kait-core` is the default
runtime (package `dev.ryvn.kait.core`) and brings `kait-api` in.
Providers, middleware, stores, Ktor routes and the test kit depend
on `kait-api` alone in their main code, so depending on `kait-api`
alone is enough to write a provider, middleware, store or runtime.

Everything in an experimental module may change or be removed in a
minor release. `kait-store-jdbc` is published from 0.2.0-alpha.2; the
others and `kait-bom` from 0.3.0-alpha.1, `kait-tools-files` from
0.4.0-alpha.1. The POMs of `kait-store-jdbc`,
`kait-tools-sheets` and `kait-tools-sql` name no JDBC driver, and that of
`kait-otel` no OpenTelemetry SDK or exporter. `kait-store-jdbc` holds
`JdbcConversationStore` behind the versioned `ConversationStore` port and `JdbcExecutionStore` for runs, durable
steps and approvals, so a paused turn resumes after a restart.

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

APIs marked `@ExperimentalKaitApi` may
change before 1.0 and require opt-in
(`@OptIn(ExperimentalKaitApi::class)`). That currently covers: the
runtime seam (`AgentSpec`, `AgentRuntime`,
`runtime.createAgent { }`, `KaitRuntime`, `AgentCalls`,
subclassing `Agent`); `maxReasks`, `streamOnlyAcceptedText`, `clock`,
`ModelTurn.reask`, subclassing `KaitRun`, `KaitRun.attributes`,
`KaitRun.counter` and `KaitRun.callModel`; the builder's
`toolCallTimeout`, `toolErrorText` and `onToolError`; the manifest (`manifest()` / `manifestJson()`,
`ChatModel.modelName`, `Tool.origin`, `Tool.withOrigin`, `ToolOrigin`, `RunRecords.runConfigurations`),
`invokeStructuredOutput`, `stream(..., runId)`, and `runScope`;
`Description` and `Tool.timeout`; the `readTool` overloads with an
`Output`, with a `timeout` or without an input; `AgentMiddleware.runsAfterAgent`;
what a tool returns beside its text (`ToolContent`, `ToolArtifact`,
`NextToolCall`, `ToolResult.content`, `ToolResult.withContent`,
`Message.ToolOutput.parts`, `Message.ToolOutput.withParts`,
`Admitted.executeForContent`, `ManagedTool.callForContent`,
`ExecutionStore.stepOutput`) and `maxToolOutputChars`;
what a run says of its tool calls (`RunToolCall`, `toolCalls`,
`allToolCallsRecorded`, `withToolCalls`, `withAllToolCallsRecorded`,
`allWritesCompleted`, `StoredRun.toolWrites`);
a write whose outcome may be unknown (`WriteOutcome`, `UnknownWhy`,
`UnknownToolOutcomeException.forTheModel`, `ExecutionStore.openWrites`,
`OpenWrite`, `StepRecord.settledBy`, `SettledBy`); a write of your own
code on record (`recordedWrite`, `RecordedWrites`, `ExecutionStore.runScope`,
`StoreRunScope`, `StoredRuns`, `transactionStep`, `transactionStepIn`,
`TransactionSteps`);
`StructuredOutput`, `StructuredCheck`, `RunBudget`, and `FailureRules`; content parts
and event envelopes (`ContentPart.toJson`, `contentPartFromJson`,
`AgentEvent.Custom`, `AgentEvent.eventId`, `AgentEvent.sequence`,
`AgentEvent.schemaVersion`, `encodeAgentEvent` / `decodeAgentEvent`,
`AgentEventStamper`); what an adapter for a provider or a runtime says of
a failure or a call (`providerFailure`, `ProviderException.retryAfter`,
`ProviderException.shouldRetry`, `ProviderException.requestId`,
`KaitTimeoutException.withBound`, `KaitTimeoutException.withStillRunning`,
`ToolCall.withArgumentsJson`, `ToolCall.withinArgumentLimits`); the ports and gated tools
(`ExecutionGuarantees`, `ModelPort`, `ModelPortRequest`, `ToolPort`, `asUnmanagedPort`,
`ToolRestriction`, `Tool.admit`, `ToolAdmission`, `ManagedTool`,
`buildManaged`, `externalTool`, `externalContentTool`, `addAll`, `ToolContract`); the run scope
(`KaitRunScope`, `childScope`, `durableStep`, `readStep`, `turnStep`, `callAfterApproval`,
`withDeadline`, `withoutWrites`, `ApprovalCall`, `DurableStepFailedException`,
`ReadStepNotStoredException`, `ReadStepFailedException`, `ReadStepFailure`);
the limit on one tool (`toolCallLimitMiddleware(tool, maxToolCalls)`)
and the reason of a limit (`because` of it and of `budgetMiddleware`,
`BudgetExceededException.withReason`);
tool search (`toolSearchMiddleware`, `ToolMatcher`);
one line in place of old tool results (`oldToolResultsMiddleware`);
`summarizationMiddleware` with `maxSummaryInputTokens`; `openAi` with
`allowKeyOverHttp` or with a typed `ReasoningEffort`;
the limits over every run (`limitTotal`, `ToolLimit`, `LimitClaim`,
`LimitTotal`, `Tool.limits`, the `writeTool` overloads with `limits`,
`Agent.limitClaims`, `budgetMiddleware(maxTokens, key)`,
`ExecutionStore.limitTotal` and `ExecutionStore.addToLimitTotal`);
stopping a run (`stopRun`, `runStop`, `RunStop`, `RunStops`, `StopRequest`,
`Agent.requestStop`, `Turn.Stopped`);
approval in the agent loop (`requireApproval`, `ToolApproval`,
`Tool.approval`, `executionStore`, `start`, `resume`, `streamTurn`,
`streamResume`, `decide`, `pendingApprovals`, `pendingApprovalsFor`,
`decideAsApprover`, `approvalByReference`, `finishExpiredTurns`, `finishRun`, `reconcileCompleted`, `reconcileFailed`, `recoverTurns`, `RecoveredTurn`, `turnOwner`, `childAgent`, `Turn`, `TurnEvent`, `TurnOwner`,
`PendingApproval`, `ApprovalDecision`, `WriteCallRecorder`, `InterruptedWriteRecorder`); the
conversation and execution stores and their record, conflict, and
hash types (`RunLeases`, `StoreConnectionException` and
`canonicalArgumentsHash` among them), the in-memory and JDBC store implementations,
`StoredContentCodec` and `StoredPlace`, `ConversationStoreCheckpointer`,
`CheckpointVersioning.CompareAndSet`, and `ExecutionStoreContract`; the
file stores (`FileContentPart`, `FileStore`, `SavedFile`,
`InMemoryFileStore`, `JdbcFileStore`, `FileStoreContract`,
`FileStoreProvider`, the builder's `fileStore`, `maxFileBytes`,
`maxFilesPerRun`, `maxFileBytesPerRun` and `fileMediaTypes`, `toolFile`,
`ToolFiles`, `AgentResult.files`, `Agent.openFile`,
`deleteUnnamedFiles`); a message with files (`UserInput`, `InputFile`,
`messageFile`, `MessageFiles`, and the calls of an agent that take a
`UserInput`); the
crash tests of `kait-test` (`FakeStep.toolCalls`, `ToolCallStep.moreCalls`, `FakeModel.byRound`,
`FakeModel.byPrompt`, `CountingSystem`, `FaultyStore`, `StorePoint`,
`ProcessStopped`, `CrashTest`, `WriteRequest`, `assertSameWriteKey`,
`verifyWrites`, `WriteScenario`, `verifyEffects`, `EffectScenario`,
`VerifyEffects`, `HostProcess`, `StoppingDriver`, `searchMoves`,
`MoveScenario`, `MoveProcess`, `MoveEvent`, `MoveWrite`, `MoveOutcome`,
`checkPromises`); the run
registry (`RunRegistry` and its conflict, capacity, gap, and cancellation
exceptions); the Ktor helpers (`conversationIdFor`, `writeAgentSse`,
`kaitHttpError`, `kaitRuns`, `runIdFor`, `kaitTurns`, `turnOwnerFor`, `turnRunIdFor`, `anonymousRunIdFor`, `tenantOf`,
`kaitStructuredOutput`, `maxRequestBytes`, `maxMessageChars`,
`KaitError.why`, `KaitError.since`); the MCP adapter
(`mcpTools`, `pinnedMcpTools`, `Server.kaitTools`, `HttpClientConfig.kaitMcpTimeouts`);
`openTelemetryListener`, `openTelemetryMetrics` and `GenAiMetricNames` in kait-otel;
`AgentMiddleware.onToolRefused`, `AgentListener.onToolRefused`, `ToolRefusedBy` and `ToolRefusalRecord`; `sqlTools`, `sqlToolsContract` and
`ReadOnlyDatabase` in kait-tools-sql; `readChildren` and `Keep` in kait-strategies; `codeTools`, `codeToolsContract`,
`CodeSandbox` and `CodeFile` in kait-tools-code; and all of kait-rag,
kait-rag-langchain4j, kait-rag-pdf, kait-tools-files and kait-tools-sheets.
Everything else is the stable surface; experimental APIs graduate by
removing the annotation in a release note, never silently.

The API reference (`./gradlew apiDocs`, written to `build/api-docs`)
shows `@ExperimentalKaitApi` on each experimental declaration.

## Upgrading JDBC tables

The order of an upgrade for an application that keeps runs or conversations in `kait-store-jdbc`. Every other page links
here. An application that keeps no JDBC tables has nothing to move.

Which version made the tables decides whether its processes may go on:

| Tables made by | What `migrateSchema()` moves | Processes of that version |
|---|---|---|
| 0.3.0-alpha.1 | nothing, so skip the steps below and call `createSchema()` at start-up as before | may go on and may start beside this version; the Upgrading part of the changelog says what to leave to this version |
| 0.2.0-alpha.2 | execution tables from version 6 to 7; conversation tables stay at version 2 | the ones already running may go on beside this version, before and after the move; one that starts after the move is refused with KAIT-E217 |
| any build before 0.2.0-alpha.2 | execution tables of version 3, 4 or 5 to version 7, conversation tables of version 1 to version 2 | stop every one before step 3 |

1. **Look at the open turns.** The [query below](#open-turns-by-format) counts them by format. Finish what you can. A turn
   that stays open goes on after the upgrade.
2. **Back up all tables of the stores, taken together.**
3. **Stop every process of a version earlier than 0.2.0-alpha.2.** Before you move conversation tables of version 1, also
   [drain the versions callers hold](https://ryvn-dev.github.io/kait/stores/index.md#moving-version-1-tables).
4. **From one process of this version, call `migrateSchema()` on each store**, before `createSchema()`. This is the point
   of no return. Each store moves in one transaction: until it commits, or when it fails or its process is killed, the
   tables are the old ones and the old version starts on them as before. After it, the old version no longer starts on
   them, and going back needs the backup.
5. **Start the processes of this version**, one at a time if you like. Each calls `createSchema()` when it starts. Do not
   let a process of 0.2.0-alpha.2 restart from here on. What the two versions make of each other's turns is in
   [Two versions on one store](#two-versions-on-one-store).
6. **When the last process of 0.2.0-alpha.2 has ended, call `migrateSchema()` again.** It fills the new columns of the
   steps they stored. Until then `listRuns(idempotencyKey = ...)` does not find those writes.

**Going back.** Before step 4 there is nothing to undo. After it, stop every process and restore the backup. The backup
does not know what ran since: a turn that was open in it and went on afterwards asks and writes again when it is resumed.
So first compare the outside system with the turns that were open.

Tested on SQLite and PostgreSQL, from 0.2.0-alpha.2: its running processes go on beside this version after the move, one
that starts then is refused, and a second move fills what they left empty (`TwoVersionTest`). This version goes on with
the runs 0.2.0-alpha.2 stored, and with those of 0.3.0-alpha.1 and 0.4.0-alpha.1 (`ReleasedRunsTest`). A turn that
0.3.0-alpha.1 or this version left paused or killed goes on in the other (`EarlierReleaseTurnsTest`), also with child
agents, `stopRun`, `limitTotal`, files that tools hand over, read steps and `finishExpiredTurns`
(`EarlierReleaseOperationsTest`). A move killed at its statements leaves the old tables or the new ones, from version 3,
4, 5 and 6 (`KilledMigrationTest`). Not tested: a process of 0.2.0-alpha.2 that writes at the moment the tables move,
which is what the move's lock is for, and processes of any earlier version beside this one.

### Open turns by format

For the default prefix; put your own in place of `kait_`. A child agent's turn is a row of its own. The row without a
format counts the runs that hold no turn, such as a run scope. SQL cannot look into rows that [a codec
encrypted](https://ryvn-dev.github.io/kait/guide/encrypt-stored-text/index.md): SQLite reports malformed JSON, and PostgreSQL counts them without a format.

SQLite (its JSON functions are built in from 3.38):

```sql
SELECT json_extract(payload, '$.state.kaitTurn') AS turn_format, count(*) AS open_turns
FROM kait_runs WHERE status <> 'finished' GROUP BY 1 ORDER BY 1;
```

PostgreSQL:

```sql
SELECT substring(payload from '"kaitTurn":([0-9]+)') AS turn_format, count(*) AS open_turns
FROM kait_runs WHERE status <> 'finished' GROUP BY 1 ORDER BY 1;
```

This version stores turn format 6 and reads the formats 2 to 5 of earlier builds. 0.2.0-alpha.2 stores format 5, and
cannot go on with a turn in format 6.

## Two versions on one store

Processes of 0.2.0-alpha.2 that already run and processes of this version
work on one store while an application is upgraded one process at a time
(`TwoVersionTest`); the order of the steps is in
[Upgrading JDBC tables](#upgrading-jdbc-tables). No
write is sent twice, and a call limit goes on counting where the other
version stopped. This version stores a turn in format 6, which
0.2.0-alpha.2 does not read:

- **A turn this version started or went on with is closed to
  0.2.0-alpha.2.** Listing its approvals, answering them and resuming it
  there fail with KAIT-E138 and change nothing; do it in a process of this
  version. Before you stop the processes of this version and leave the
  work to those of 0.2.0-alpha.2, finish these turns.
- **A turn 0.2.0-alpha.2 stopped or paused** goes on with either version.
  This version stores it in format 6 before it runs a tool or asks the
  model for it. A resume that finds the turn waiting for the same
  approvals leaves it as it was, unless a child agent is what waits.
- **A rule that counts earlier calls** (`requireApproval` with `because`
  and `earlier`) counts what 0.2.0-alpha.2 wrote in the turn before this
  version went on with it. In a turn that 0.2.0-alpha.2 runs, its own
  agent's rule sees one call at a time.
- **What a tool returned beside its text** (`ToolContent`) is kept in the
  call's step, next to the text. 0.2.0-alpha.2 reads the text of such a
  step and nothing else of it. An output this version cut is that text:
  the head and the sentence after it.
- **A conversation with parts in a tool's output** (`withParts`) is
  stored by `JdbcConversationStore` in payload format 2, which
  0.2.0-alpha.2 refuses with KAIT-E217 before it asks the model. A
  conversation without such parts stays in format 1, artifacts and cut
  outputs included.
- **A read step** (`readStep`) in the run of a turn 0.2.0-alpha.2 paused:
  0.2.0-alpha.2 finishes the turn and leaves the step's record as it is. A
  `durableStep` under the id and version of the read step is refused
  with KAIT-E133 and its block does not run, as in this version.
  The rows of `readChildren` (kait-strategies) are read steps, one for
  each branch and one for the kept keys, and the same holds for them.
- **A turn step** (`turnStep`): 0.2.0-alpha.2 takes the turn's run for a
  child agent's and neither shows, answers nor resumes it (KAIT-E126,
  `RunNotFound`). To it the plan's run has a started step whose outcome
  is unknown, so it does not finish that run (KAIT-E126). Go on with a
  plan in a process of this version.
- **A limit over every run** (`limitTotal`): an agent of 0.2.0-alpha.2
  has none, so the calls of a turn it runs are not counted. When it
  records the end of a step this version started, or deletes such a run,
  the call's amount stays held: later calls are refused too early, never
  let through too late. [Correct the
  total](https://ryvn-dev.github.io/kait/stores/index.md#totals-of-limits) with SQL.
- **A stop** (`stopRun`): 0.2.0-alpha.2 does not look for the request. A
  run it is working on goes on to its end, and `stopped` stays false. The
  first process of this version that resumes the run stops there. A turn
  that waits for a person is finished by the request itself, whichever
  version paused it.
- **The file tables and a run's files** ([File store](https://ryvn-dev.github.io/kait/stores/index.md#file-store)):
  0.2.0-alpha.2 does not read them. A process of it that is running
  views, resumes and finishes a run that has files as one that has
  none. Its `deleteFinishedRuns` deletes the run and leaves
  the files; delete those with `JdbcFileStore.delete(runId)`, or with
  `deleteUnnamedFiles`, to which they are the files of a run that is
  gone.
- **A file a tool handed over** (`toolFile`, [Files](https://ryvn-dev.github.io/kait/guide/files/index.md)) is
  a part of the tool's output, so the two entries on `ToolContent` and
  on parts above hold for it: 0.2.0-alpha.2 reads the text of a step
  whose end names a file, with the file's line in it, and refuses a
  conversation that holds a file part with KAIT-E217. It has no
  `toolFile` and no `openFile`. An execution store compiled against it
  offers no file store: set `fileStore` beside it, or the first
  `toolFile` is refused with KAIT-E247.
- **A message with files** (`UserInput`,
  [Files](https://ryvn-dev.github.io/kait/guide/files/index.md#sending-files-with-a-message)): 0.3.0-alpha.1
  refuses with KAIT-E138 a turn that has not asked its model yet, and
  leaves it as it is; resume it with this version. It reads a
  conversation that holds such a message, and its `openAi(...)` refuses
  to send the file part (KAIT-E212). To 0.2.0-alpha.2 the turn is closed
  as every turn of this version is; what it makes of such a conversation
  was not tested.

## How changes are caught

- Every published module has a committed API dump
  (`<module>/api/<module>.api`). `checkKotlinAbi` runs in `preflight` and
  fails when the public API differs from the dump, so an API change
  cannot be released without an explicit dump update in its own commit
  (see RELEASING.md). The test fixtures of `kait-rag`, which hold
  `PassageSearchContract`, are the one published jar without a dump.
- `checkCoreBudget` (for `kait-api` and `kait-core`),
  `checkMiddlewareBudget`, `checkStoreJdbcBudget`, `checkToolsSqlBudget`,
  `checkOpenTelemetryBudget`, `checkRagBudget`, `checkRagLangChain4jBudget`, `checkRagPdfBudget`,
  `checkStrategiesBudget`, `checkToolsCodeBudget`, `checkToolsFilesBudget` and `checkToolsSheetsBudget` hold the size of
  the `kait-api` and `kait-core` surfaces and the dependency budgets
  of `kait-api`, `kait-core`, `kait-middleware`, `kait-store-jdbc` and
  `kait-tools-sql` (which bring no JDBC driver: the application adds its own),
  `kait-otel` (the OpenTelemetry API, no SDK or exporter), `kait-rag`,
  `kait-rag-langchain4j` (LangChain4j's core artifact, no store or model provider),
  `kait-rag-pdf`, `kait-strategies`, `kait-tools-code` (which starts the `docker` command and brings no client
  library), `kait-tools-files` and `kait-tools-sheets`. `checkApiOnly` fails when the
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
  would. `preflight/bom-consumer` takes every Kait version from
  `kait-bom` and calls each of the modules first published in
  0.3.0-alpha.1. `preflight/kotlin-floor` builds the quickstart with the
  oldest consumer Kotlin stated above, and `checkKotlinFloor` keeps
  that statement equal to the version it uses.

## Not covered

- Binary compatibility between 0.x releases is not promised for either
  stable or experimental API; recompile when you upgrade.
- The texts of messages, on an exception or in the error body of a Ktor
  route, are not part of the promise and may change in any release. A
  program compares the code: the exception's `code` property, or `code`
  in the error body. [errors.md](https://ryvn-dev.github.io/kait/errors/index.md) lists every code.
