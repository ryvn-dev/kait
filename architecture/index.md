# Architecture

> Kait 0.4.0-alpha.1. All pages: https://ryvn-dev.github.io/kait/llms.txt

This page shows which modules there are, which depends on which, and the path one approved write takes through them.

## At a glance

| Part | What it shows |
|---|---|
| [Modules](#modules) | Which module depends on which |
| [What each module is for](#what-each-module-is-for) | One sentence for each module |
| [One approved write](#one-approved-write) | The path of a write that waits for a person |
| [The functions behind each step](#the-functions-behind-each-step) | Function and file for each step |

## Modules

An arrow means "its main code depends on". The graph is written from the build by `./gradlew updateArchitecture`. When
it is stale, `./gradlew checkArchitecture` fails.

```mermaid
flowchart TD
    kait["kait"]
    kait_api["kait-api"]
    kait_core["kait-core"]
    kait_ktor["kait-ktor"]
    kait_mcp["kait-mcp<br/>experimental"]
    kait_middleware["kait-middleware"]
    kait_openai["kait-openai"]
    kait_otel["kait-otel<br/>experimental"]
    kait_rag["kait-rag<br/>experimental"]
    kait_rag_langchain4j["kait-rag-langchain4j<br/>experimental"]
    kait_rag_pdf["kait-rag-pdf<br/>experimental"]
    kait_store_jdbc["kait-store-jdbc<br/>experimental"]
    kait_strategies["kait-strategies<br/>experimental"]
    kait_test["kait-test"]
    kait_tools_code["kait-tools-code<br/>experimental"]
    kait_tools_files["kait-tools-files<br/>experimental"]
    kait_tools_sheets["kait-tools-sheets<br/>experimental"]
    kait_tools_sql["kait-tools-sql<br/>experimental"]
    kait --> kait_core
    kait --> kait_middleware
    kait --> kait_openai
    kait_core --> kait_api
    kait_ktor --> kait_api
    kait_mcp --> kait_api
    kait_middleware --> kait_api
    kait_openai --> kait_api
    kait_otel --> kait_middleware
    kait_rag --> kait_api
    kait_rag_langchain4j --> kait_rag
    kait_rag_pdf --> kait_rag
    kait_store_jdbc --> kait_api
    kait_strategies --> kait_api
    kait_test --> kait_api
    kait_tools_code --> kait_api
    kait_tools_files --> kait_api
    kait_tools_sheets --> kait_api
    kait_tools_sql --> kait_api
```

### What each module is for

- `kait-api` holds the contracts: agents, tools, messages, events,
  stores, errors. A library that offers tools needs only this one.
- `kait-core` is the runtime behind `createAgent`: the loop, the gate,
  retries, budgets, call limits, durable steps and the in-memory stores.
- `kait-middleware` adds guardrails, listeners, summaries, tool search, tool timeouts and output limits.
- `kait-openai` is the model client.
- `kait-ktor` has the HTTP routes.
- `kait-store-jdbc` has the SQLite and PostgreSQL stores.
- `kait-mcp` imports tools from MCP servers and offers yours to MCP clients.
- `kait-tools-sql` lets the model read a SQLite database.
- `kait-tools-sheets` lets the model read an uploaded workbook or CSV file, and imports it into SQLite.
- `kait-tools-files` lets the model read the text files of one folder, and write there when your check allows it.
- `kait-tools-code` runs the model's Python programs in Docker containers.
- `kait-rag` searches your documents.
- `kait-rag-langchain4j` keeps the index of `kait-rag` in a LangChain4j embedding store.
- `kait-rag-pdf` reads the text of an uploaded PDF by page for `kait-rag`.
- `kait-strategies` asks several read-only branches at once and stores which answers were kept.
- `kait-otel` reports runs to OpenTelemetry.
- `kait-test` has `FakeModel` and the execution store contract.
- `kait` is the one dependency most applications name.
- `kait-bom` has no code and is not in the graph: it gives all the
  published ones one version.

[Compatibility](https://ryvn-dev.github.io/kait/compatibility/index.md#modules) says what is published and what is experimental.

## One approved write

The diagram follows a turn started with `start` whose model asks for a tool declared with `requireApproval`. The turn
pauses, a person approves, and `resume` runs the call. The store's version check lets only one process start it.

```mermaid
sequenceDiagram
    participant M as Model
    participant R as Runtime
    participant S as Execution store
    participant P as Approver
    participant H as Tool handler
    M->>R: asks for the write
    R->>R: enforcePolicyGate(): allow, then restrictions
    R->>S: requestApproval()
    Note over R,S: the turn is paused, nothing has run
    P->>S: approves, through decideApproval()
    Note over R: resume reads the approval and asks the gate again
    R->>R: admitWith(): approved, same call, not expired
    R->>S: startStep(): owner, lease, idempotency key
    Note over R,S: refused when another process moved the run first
    R->>H: withinLease(), executeWithRetry()
    H-->>R: result, error or no answer
    alt completed
        R->>S: completeStep()
    else failed, nothing happened
        R->>S: failStep()
    else may have happened
        Note over R,S: the step stays started and the outcome is unknown
    end
    R-->>M: the tool result
```

### The functions behind each step

| Step | Function | File |
|---|---|---|
| Gate | `enforcePolicyGate()`, `admitWith()` | [`ToolGate.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/ToolGate.kt) |
| Approval | `requestApproval()`, `decideApproval()` | [`ExecutionStore.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-api/src/main/kotlin/dev/ryvn/kait/ExecutionStore.kt) |
| Store start | `startStep()` | [`ExecutionStore.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-api/src/main/kotlin/dev/ryvn/kait/ExecutionStore.kt) |
| Handler | `withinLease()`, `executeWithRetry()` | [`ToolAttempts.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-core/src/main/kotlin/dev/ryvn/kait/core/ToolAttempts.kt) |
| Store end | `completeStep()`, `failStep()` | [`ExecutionStore.kt`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-api/src/main/kotlin/dev/ryvn/kait/ExecutionStore.kt) |

`ApprovalCalls.kt` in `kait-core` joins these steps for one call. The diagram is drawn by hand. `checkArchitecture`
checks that each function it names is still declared in the file beside it, not that the order is right.

Every state a call can be in, and every move between them, is in [tool call states](https://ryvn-dev.github.io/kait/tool-operation-states/index.md). What each
step promises is in [guarantees](https://ryvn-dev.github.io/kait/guarantees/index.md), and what it relies on is in the [threat model](https://ryvn-dev.github.io/kait/threat-model/index.md).
