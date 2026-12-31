# Why Kait, and when not to use it

> Kait 0.4.0-alpha.2. All pages: https://ryvn-dev.github.io/kait/llms.txt

**Build freely. Verify by design.**

This page helps you decide whether to use Kait: the design behind it, when to use it and when not to, and what is
shipped and what is planned. To build something first, start with the [quickstart](https://ryvn-dev.github.io/kait/quickstart/index.md).

The aim is an agent that people and coding agents can reason about. The following tool shows the design.

```kotlin
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi

val agent = createAgent<Caller> {
    model = openAi("gpt-6-luna", reasoningEffort = "none")
    tools {
        writeTool<CreateOrder>(
            "purchase_create", "Create a purchase order",
            allow = { input, caller ->
                val confirmed = caller.confirmed
                when {
                    confirmed == null -> ToolDecision.Deny("order needs user confirmation")
                    input.storeId != confirmed.storeId || input.totalUsd != confirmed.totalUsd ->
                        ToolDecision.Deny("order differs from what the user confirmed")
                    else -> ToolDecision.Allow
                }
            },
            idempotencyKey = { _, caller -> caller.confirmed?.intentId ?: "unconfirmed" },
        ) { input, _, key -> orders.createOnce(input, key) }
    }
}
```

1. The model proposes an order.
2. Your `allow` code compares the proposal with what the user confirmed.
3. The last block runs only if `allow` allows the call, and it receives a key by which your own system can recognise a
    repeat.

The whole program is in [Tools](https://ryvn-dev.github.io/kait/guide/tools/index.md#a-write-tool).

## At a glance

| Question | Short answer |
|---|---|
| [What does verification-native mean?](#what-verification-native-means) | Verifiability is a condition of the design. It does not mean that Kait is formally verified. |
| [Which ideas shape it?](#three-ideas-shape-it) | Calm Technology, agent experience (AX) and thinking-order writing. |
| [Why Kait?](#why-kait) | AI features inside a Kotlin backend, without a whole new programming model. |
| [How deep can I go?](#three-levels-one-capability-set) | Ready-to-use strategies, building blocks, or Kotlin execution primitives, in one runtime. |
| [Should I use it?](#when-to-use-kait--and-when-not-to) | Kait is pre-release and not production-ready yet. |
| [What is shipped?](#status) | `0.4.0-alpha.2` is on Maven Central. The features new in `0.4.0-alpha.1` are experimental. |
| [What is planned?](#roadmap) | Do not generate code using what is listed there as not shipped. |

## What Kait is

Kait is the Kotlin AI Toolkit. The name is pronounced "kite".

Kait is a verification-native agent runtime for Kotlin. You write ordinary Kotlin: coroutines, `Flow`, DSLs and data
classes. Kait runs the agent loop under that code, and keeps execution predictable, guarantees explicit and correctness
checkable. For what the loop relies on from you, see the [threat model](https://ryvn-dev.github.io/kait/threat-model/index.md).

The design follows one principle: use a model where there is uncertainty, and use software everywhere else.

## What verification-native means

Verification-native means that verifiability is a condition of the design:

- Execution state is precise. A tool call the model proposes, the check that allows it, the moment it starts, and
  whether its outcome is confirmed or unknown are distinct states with defined meaning.
- State transitions can be analysed. Retry, cancellation, budgets, approval and recovery follow stated rules, and your
  agent does not have to become a graph. The three models cover part of those rules, as a design. No check compares the
  code with a model yet.
- Verification constrains real execution. A guarantee counts only where neither the model nor a request can get past
  the runtime boundary that enforces it. Code in the same process can get past it. If a host bypasses the tool gate,
  Kait stops claiming the guarantee for that path.

### What it does not mean

Verification-native does not mean that Kait is formally verified. There is no proof of any part of it, and the Kotlin
code is not checked against a model. What exists is narrower: three TLA+ models of the design, checked with TLC within
stated bounds. They cover one tool operation, durable steps under a run lease, and a child run under two leases.
[Verification](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.2/verification/README.md) names the properties, the bounds, the assumptions and how to rerun the
models. No trace of the implementation has been replayed into any model yet, so for the code the verification boundary
is still tests.

### What Kait may claim

One rule decides what Kait may claim: each guarantee must have an enforcement boundary and a verification boundary. The
enforcement boundary is the code that makes the guarantee hold. The verification boundary is what checks it.

[Guarantees](https://ryvn-dev.github.io/kait/guarantees/index.md) lists each guarantee with both: the module, file and functions that enforce it, and the
test classes that exercise it. Each entry also gives an evidence level (`Tested`, `Trusted` or `Unverified`), the
premises the guarantee rests on, and what it leaves out. If a sentence elsewhere promises more than the entry there,
that sentence is a mistake. Today every verification boundary is tests, and a guarantee that no test backs yet is marked
`Unverified`. See also the [coverage ledger](https://ryvn-dev.github.io/kait/coverage-ledger/index.md).

### What stays yours

Strategies stay ordinary Kotlin: you write ReAct, search and multi-agent code yourself. Kait's part is that the
execution of any strategy you choose can be constrained, observed and checked.

## Three ideas shape it

Kait is designed for developers and for the coding agents that increasingly write their code.

### Calm Technology

The first idea is Calm Technology: quiet by default, explicit at risk. A read tool is one lambda. Nothing asks for your
attention until a call can move money, delete data, or retry a side effect. For such a call you declare a `writeTool`.
Its `allow` check is a required parameter and its `idempotencyKey` is a required choice, so a `writeTool` without a
check, or without a decision about repeats, does not compile.

> **Warning:** A tool that writes but is declared with `readTool` is not caught.

### Agent experience

The second idea is agent experience (AX): correctness by construction. The design target is that even the weakest coding
agent can build a highly customised agent. Kait has one obvious way per task, constrained and validated building blocks,
standardized `KAIT-E*` error codes, a machine-readable agent manifest, and examples that compile verbatim. Whether
coding agents reach that target is not measured yet and is not claimed ([Roadmap](#roadmap)). A coding agent should not
have to remember what the system can enforce.

### Thinking-order writing

The third idea is thinking-order writing. You express intent in the order you think it: model, tools, prompt,
middleware. No graph runtime dictates that order. The execution model is separate from the programming model, so you
wire no nodes, edges or state reducers before the first answer. Orchestration stays in your Kotlin: `coroutineScope`,
`async`, `Flow`, and ordinary functions.

### What Kait does without

Kait has no annotation-driven wiring, no reflection, no code generation and no graph runtime. The only annotation you
need is `@Serializable` on your own data classes. The experimental `@Description` on a property is optional. Running a
Kait capability inside another framework is experimental, and has been shown once so far (see [Why Kait?](#why-kait)).

## Why Kait?

Kait is for Kotlin developers who want AI features inside their backend without adopting a whole new programming model:

- The API is Kotlin: `suspend` hooks in one async form (no sync and async twins), `Flow` streaming, immutable state, and
  `@Serializable` data classes for tool inputs and structured outputs.
- The core depends only on coroutines, kotlinx.serialization and the SLF4J API. Providers and integrations are separate
  modules, so you add only what you use.
- Integration is Ktor-first. Install the `kait-ktor` plugin for ready-made JSON and SSE agent endpoints with
  auth-namespaced conversation history, or call Kait from any JVM backend through its own runtime.
- A fake model ships with Kait, so your tests, in CI too, never need a network connection or an API key.

### Inside another agent framework

Hosting a Kait capability inside another agent framework is experimental and is not a shipped feature. An unpublished
proof of concept showed it once: an agent of another framework runs a capability written against `kait-api` only, with
no Kait runtime on the classpath. In that proof of concept:

- The allow check, declared idempotency keys, typed context, cancellation, and unknown-outcome reporting survive.
- The host replaces model retries, the attempt cap, and events for model calls.
- Restrictions, middleware hooks, Kait events and streaming, the run deadline, operation-id reuse detection, tool
  retries, and refusal mapping are lost.
- The budget survives only in part.

Adding `kait-api` also forces dependency upgrades on the host application. The
[README of the proof of concept](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.2/proofs/koog-host/README.md) names the host and its version, the test behind each
row of its table, and each forced upgrade. There is no compatibility promise. You bring your own host, and you should
expect no more than an experiment.

## Three levels, one capability set

Kait gives you the same capabilities at three depths, in one runtime. Simple things take one line, complex things are
composed freely, and a new agent architecture does not have to reinvent the bottom layer:

### 1. Ready-to-use strategies and components

You call `createAgent { }` with typed tools, structured output, streaming and middleware. Bounded steps, a timeout and
retries with backoff are on by default. For example, a booking agent has read tools for search and availability, and a
`writeTool` for the booking itself. The code is in [Tools](https://ryvn-dev.github.io/kait/guide/tools/index.md#a-booking-agent).

### 2. Composable recipes and building blocks

You replace one part and keep the rest. Parallel searches across sources are ordinary `coroutineScope` and `async`, a
planner is a structured-output invoke, and an evaluator is a function. There is no parallel-agent node to learn. Kait
runs and observes the calls, and asks them to stop when the run is cancelled.

### 3. Kotlin execution primitives

Research-grade architectures are plain `suspend` functions over the same model, tool, budget, and streaming contracts,
with no new graph node and no core change.

> **Note:** The experimental run scope belongs to this level. It runs the agent's middleware hooks (`beforeAgent` and
> `afterAgent` once around the block, `beforeModel` and `afterModel` around each model port call), the budget checks,
> streaming model calls, and an optional event collector for tool and token events. It still lacks conversation history
> and a checkpointer, so `beforeAgent` and `afterAgent` see no messages there and their returned state is unused.

You can package a tested composition as a ready-to-use strategy for the next developer.

### How mature each part is

Features differ in maturity, and the level is always labelled. An experimental name is marked `@ExperimentalKaitApi` in
code and listed under [API stability](https://ryvn-dev.github.io/kait/compatibility/index.md#stable-and-experimental-api). Stable is every public name of a
published module that is not marked `@ExperimentalKaitApi`. Complete examples to copy and modify, such as
`examples/booking` and `examples/react-chat`, ship today. A recipe registry with versioned, compiling entries and
research labs are on the roadmap and not shipped.

Rich features and a low abstraction burden are separate axes. If a capability is missing, a coding agent has to reinvent
it, and does so inconsistently. Breadth is therefore an AX feature, as long as each feature states its maturity.

### How a coding agent finds it

Discovery is part of the product, because a coding agent cannot use an API it cannot find. Shipped today:

- the README and guides, with compiling examples
- `AGENTS.md`, `llms.txt` and `llms-full.txt`
- the experimental agent manifest (`agent.manifestJson()`)
- typed contracts that fail at compile or registration time
- diagnostics that name the fix

On the roadmap, not shipped:

- task-oriented skills for coding agents
- a recipe registry
- a capability manifest covering what Kait does not have yet, so that agents stop inventing APIs

Correct usage should come from discoverable APIs, strong types, executable examples, and contract tests. It should not
depend on remembering a long best-practices document.

## When to use Kait — and when not to

Use Kait if you are building a Kotlin backend (Ktor or any JVM service) and want an agent loop with tools, middleware,
streaming, and structured output, with minimal dependencies. It fits chatbots, internal copilots, and structured
extraction from LLM replies. Hosting Kait inside another framework is experimental and rests on one unpublished proof of
concept, so do not pick Kait for that today.

You can also use the test kit alone, for a service that has no agent: `verifyEffects` needs no line of Kait outside the test.
It is experimental, and on Maven Central from `0.4.0-alpha.1`.

Do not use Kait yet if you need one of these:

- a large catalog of prebuilt integrations (vector stores, document loaders, chains)
- deep Spring integration
- graph-based multi-agent orchestration, which this release does not have
- a stable human-in-the-loop pause and resume inside the agent loop, which exists but is experimental (`start` and
  `resume`; a plain Kotlin run scope can wait for approval with the experimental `callAfterApproval`)
- a stable 1.0 API, because Kait is pre-release and the API might still change

### Is it ready for production?

Kait is not production-ready yet: it is pre-release, and the API might change before 1.0. The defaults are bounded
steps, a timeout, retries with jittered backoff, parallel tool calls, and `afterAgent` hooks that still run after a
cancellation, for at most `cleanupTimeout`. The core is reflection-free. Even so, treat this alpha as software for early
adopters.

### For coding agents

Kait is designed for coding agents: agent experience is a design target alongside developer experience. It includes:

- typed context, and typed tools and outputs
- middleware contracts with documented authority tiers
- bounded retries and budgets
- idempotency keys on tool calls
- offline `FakeModel` tests
- diagnostics that name the fix, and standardized `KAIT-E*` error codes
- write tools that do not compile without an `allow` check
- an experimental agent manifest (`agent.manifestJson()`, opt-in)

Whether weaker coding agents succeed more often with this surface is not measured yet and is not claimed. The planned
measure is Time to First Correct Agent, including follow-up changes; see [Roadmap](#roadmap).

### Overhead

Framework overhead is measured with fake models (no API calls) in `benchmarks/`, where the methodology is documented.
The numbers will be published after they are reproduced on a quiet machine. With a real model call, provider latency
dominates end-to-end time regardless of framework.

## Status

> **Note:** Kait is in alpha. `0.4.0-alpha.2` is on Maven Central. Kait is under active development, and the API might
> change before 1.0.

Feedback is welcome. Kait is an independent project.

### `0.1.0-alpha.1`

`0.1.0-alpha.1` shipped typed read and write tools, the tool-call gate, structured output, streaming, middleware hooks,
dynamic system prompts, tool retry in the tool contract, typed model refusals, error codes, and the agent manifest.

### `0.2.0-alpha.2`

New in `0.2.0-alpha.2`, all experimental:

- approval by a person in the main agent loop (`start`, `decide`, `resume`): the turn pauses, is saved in an execution
  store and resumes after a restart
- Ktor routes for that approval
- a [child agent](https://ryvn-dev.github.io/kait/guide/delegation/index.md) that a turn can hand a task to
- the JDBC store as a published module

`0.2.0-alpha.2` also changes some stable calls of `0.1.0-alpha.1`. The [changelog](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.2/CHANGELOG.md) lists each change
with the call before and after.

### `0.3.0-alpha.1`

New in `0.3.0-alpha.1`, all experimental but the last two:

- nine optional modules on Maven Central for the first time ([Modules](https://ryvn-dev.github.io/kait/modules/index.md)): MCP tools, OpenTelemetry spans,
  retrieval with a LangChain4j store and a PDF reader, several read-only branches at once, Python in a Docker container,
  workbooks, and SQL
- a turn as a step of a run scope, so that a [plan](https://ryvn-dev.github.io/kait/guide/run-a-plan/index.md) is a loop you write
- [stopping a run](https://ryvn-dev.github.io/kait/durable-steps/index.md#stopping-a-run) from any process
- [limits over every run](https://ryvn-dev.github.io/kait/production/index.md#a-limit-over-every-run) on one store
- [files](https://ryvn-dev.github.io/kait/guide/files/index.md) that a tool hands over
- [tool search](https://ryvn-dev.github.io/kait/guide/tool-search/index.md), for an agent with many tools
- two searches in `kait-test`: for [a history that writes twice](https://ryvn-dev.github.io/kait/guide/verify/index.md), and for
  [a model's moves](https://ryvn-dev.github.io/kait/guide/search-moves/index.md) that break a rule of yours
- `kait-bom`, one version for all modules
- a [documentation server](https://ryvn-dev.github.io/kait/mcp/index.md) for coding agents

The [changelog](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.2/CHANGELOG.md) begins with what to change when you upgrade.

### `0.4.0-alpha.1`

New in `0.4.0-alpha.1`, all experimental:

- [a test for the service you already have](https://ryvn-dev.github.io/kait/guide/verify/index.md#stop-a-service-at-each-commit), with or without an agent:
  `verifyEffects` in `kait-test` stops the service at each commit of its database, starts it again, and fails when a caller is
  then told something else than without a stop. It also works in [Java](https://ryvn-dev.github.io/kait/guide/verify/index.md#from-java) and where
  [a framework opens the connections](https://ryvn-dev.github.io/kait/guide/quarkus-spring-boot/index.md)
- [files that a message carries](https://ryvn-dev.github.io/kait/guide/files/index.md#sending-files-with-a-message): `openAi(...)` sends pictures, PDFs and recordings to
  the model
- [tools over the text files of one folder](https://ryvn-dev.github.io/kait/guide/file-tools/index.md), in the new module `kait-tools-files`. They list, read and search;
  they write only behind a check of yours
- [a write of your own code kept on record](https://ryvn-dev.github.io/kait/guide/record-a-write/index.md), without an agent. A change in your own database can be stored
  in one transaction with its record
- [a list of the writes whose outcome is unknown](https://ryvn-dev.github.io/kait/production/index.md#when-a-write-can-run-twice). A turn of `start`, `resume` or
  `streamTurn` does not send a write again while an earlier request for it is open, unless a person approved the call
- [`recoverTurns`](https://ryvn-dev.github.io/kait/recipes/finish-stopped-runs/index.md), which goes on with the turns of a process that stopped
- [metrics](https://ryvn-dev.github.io/kait/guide/tracing/index.md#metrics) for OpenTelemetry in `kait-otel`, beside the spans
- [a codec for what the JDBC stores keep](https://ryvn-dev.github.io/kait/guide/encrypt-stored-text/index.md), so that you can encrypt it with a cipher of yours
- [an `Idempotency-Key` on the turn routes](https://ryvn-dev.github.io/kait/guide/ktor/index.md#when-a-client-asks-twice): a client that sends its request again starts no
  second turn
- [found histories as files](https://ryvn-dev.github.io/kait/guide/verify/index.md#keep-a-found-history-as-a-test), which every later run of a search plays first
- [one line in place of old tool results](https://ryvn-dev.github.io/kait/guide/old-tool-results/index.md) in the requests to the model

Every new turn on a store with run leases now runs under a lease, which changes what a second `start` or `resume` of a turn
at work gets. The [changelog](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.2/CHANGELOG.md) says what else to change.

### Models of the design

Three TLA+ models of the design are checked in to the [verification folder](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.2/verification/README.md): one tool call
with approval by a person, the durable steps of one run, and a run that hands a task to a child run. They are not yet
tied to the code. See [Approval by a person](https://ryvn-dev.github.io/kait/guide/approval/index.md), [Guarantees](https://ryvn-dev.github.io/kait/guarantees/index.md) and [Roadmap](#roadmap).

## Roadmap

### Shipped

- `createAgent` and six middleware hooks
- typed read and write tools, the tool-call gate, and tool retry in the tool contract
- structured output, streaming, and dynamic system prompts
- typed model refusals and standardized error codes
- an experimental agent manifest
- an in-memory checkpointer
- the OpenAI provider (Chat Completions and Responses)
- the Ktor integration
- production middleware
- a fake model for tests

Kait is in alpha, and has been on Maven Central since `0.1.0-alpha.1`.

### Added in `0.2.0-alpha.2`, all experimental

- Approval by a person in the main agent loop, with `start`, `decide`, `resume` and their streaming forms. The turn
  pauses, is saved in the execution store and resumes after a restart. Each approval is bound to one call, one principal
  the application names, and an expiry.
- `kaitTurns` routes for that approval in `kait-ktor`.
- One transition table for every tool call ([tool call states](https://ryvn-dev.github.io/kait/tool-operation-states/index.md)).
- A [child agent](https://ryvn-dev.github.io/kait/guide/delegation/index.md) as one tool call of a turn.
- `kait-store-jdbc` as a published module.

[Guarantees](https://ryvn-dev.github.io/kait/guarantees/index.md) says what each of these guarantees, and names the tests behind it.

### Added in `0.3.0-alpha.1`

The list is under [Status](#status).

### Added in `0.4.0-alpha.1`

The list is under [Status](#status).

### The TLA+ models

Three TLA+ models of the design are checked in to `verification/tla`:

- `ToolOperation`: one tool call with approval by a person
- `DurableStep`: the durable steps of one run under a run lease
- `ChildRun`: one run that hands a task to a child run, under two leases

The model of the tool call has these properties:

- An unauthorised write never reaches its handler.
- An approval never authorises a different call, arguments other than the ones its approver approved, or the same call
  twice.
- The expiry sweep finishes only runs whose approvals expired.
- A confirmed write is not run again on resume.
- An unknown outcome is never retried automatically.

For the properties of the other two, and the bounds and assumptions of all three, see
[Verification](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.2/verification/README.md). The next step, not shipped, is to tie those results to the Kotlin code by
conformance tests that replay traces of the runtime into the models.

### The planned benchmark

No benchmark in this repository measures Time to First Correct Agent yet. The planned one, not shipped, has coding
agents build a booking agent with Kait in five stages:

1. a mock search agent
2. parallel multi-source search with bounded concurrency
3. multi-turn date changes
4. confirmed, idempotent booking creation
5. Ktor SSE with error recovery and redaction

The plan scores each stage on compile and first-test success, repair rounds, framework boilerplate, and tool-contract
violations. What `benchmarks/` holds today measures something else: the overhead of the framework, with a fake model and
no coding agent.

### What comes next

New public concepts wait for the answers to two questions: whether plain Kotlin coroutines already express multi-agent
orchestration (there is an experiment in `experiments/no-dsl-orchestration`), and how many decisions the common Ktor
scenario requires. Runtime correctness fixes and labelled recipes and labs work proceed in parallel. Anything that
touches real writes must pass the core safety contracts first.

On the roadmap, not shipped (do not generate code using them yet):

- ready-made strategies (plan-and-execute, reflection, supervisor) beyond the built-in loop and `readChildren`, which is
  experimental ([Ask several, keep n](https://ryvn-dev.github.io/kait/guide/ask-several/index.md)); a plan is a loop of your own over the experimental `turnStep`
  ([Run a plan](https://ryvn-dev.github.io/kait/guide/run-a-plan/index.md))
- memory components
- retrieval beyond the experimental `kait-rag`
- a recipe registry
- task-oriented skills for coding agents
- a capability manifest of absent features
- labs research implementations

### Non-goals

Explicit non-goals for the core are RAG catalogs, dozens of providers or integrations, vector stores, graph designers,
and a hosted UI.
