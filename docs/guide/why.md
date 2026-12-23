# Why Kait, and when not to use it

*Kait is the Kotlin AI Toolkit. Pronounced "kite".*

This page explains the design behind Kait, when to use it and when not to, and what is shipped and what is
planned. To build something first, start with the [quickstart](../quickstart.md).

**Build agents that humans and coding agents can reason about.**

This is the design in one tool. The model proposes an order; `allow` is your code and compares the proposal with what
the user confirmed; only then does the last block run, with a key your own system can recognise a repeat by:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/writetool/WriteTool.kt#agent -->
```kotlin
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

The whole program is in [Tools](tools.md#a-write-tool).

Kait is a Kotlin-native toolkit built on coroutines, `Flow`, and DSLs: a pragmatic, verification-native agent
runtime for Kotlin.
You write ordinary Kotlin — coroutines, `Flow`, DSLs, data classes —
and the runtime underneath keeps execution predictable, guarantees
explicit, and correctness checkable. The programming model is
Kotlin, and Kait runs the loop under it; what that loop relies on
from you is in the [threat model](../threat-model.md).

**Build freely. Verify by design.**

> Use intelligence where uncertainty exists. Use software
> everywhere else.

## What verification-native means

It does not mean Kait is formally verified. There is no proof of any
of it, and the Kotlin code is not checked against a model. What exists
is narrower: three TLA+ models of the design, of one tool operation,
of durable steps under a run lease and of a child run under two leases,
checked with TLC within stated
bounds. [Verification](../../verification/README.md)
names the properties, the bounds, the assumptions and how to rerun
them. No trace of the implementation has been replayed into any
model yet, so for the code the verification boundary is still tests.

It means verifiability is a design condition, not an add-on:

- **Execution state is precise.** A tool call the model proposes,
  the check that allows it, the moment it starts, and whether its
  outcome is confirmed or unknown are distinct states with defined
  meaning, not booleans scattered through middleware.
- **State transitions can be analysed.** Retry, cancellation,
  budgets, approval and recovery follow stated rules, without
  turning your agent into a graph. The three models above cover
  part of those rules, as a design; no check compares the code
  with a model yet.
- **Verification constrains real execution.** A guarantee counts
  only where neither the model nor a request can get past the
  runtime boundary that enforces it. Code in the same process can:
  if a host bypasses the tool gate, Kait stops claiming the
  guarantee for that path.

One rule decides what Kait may claim:

> Each guarantee must have an enforcement boundary and a
> verification boundary.

The enforcement boundary is the code that makes the guarantee hold; the verification boundary is what checks it.
[Guarantees](../guarantees.md) lists the guarantees with both: the
module, file and functions that enforce each one, and the
test classes that exercise it, with an evidence level (`Tested`,
`Trusted` or `Unverified`), the premises it rests on and what it
leaves out. A sentence elsewhere that promises more than its entry
there is a mistake. Today every
verification boundary is tests, and a guarantee no test backs yet is
marked `Unverified` (see also the
[coverage ledger](../coverage-ledger.md)). Strategies stay ordinary
Kotlin: ReAct, search and multi-agent code are yours to write;
what Kait manages is that, whatever strategy you choose, its
execution can be constrained, observed and checked.

## Three ideas shape it

Kait is designed for developers and the coding agents who
increasingly write their code:

- **Calm Technology — quiet by default, explicit at risk.** A read
  tool is one lambda. Nothing asks for your attention until a call
  can move money, delete data, or retry a side effect — then the
  tool is a `writeTool` whose `allow` check is a required
  parameter and whose `idempotencyKey` is a required choice, so a
  `writeTool` without a check, or without a decision about repeats,
  does not compile. A tool that writes but is declared with
  `readTool` is not caught. Decisions, not knowledge-base articles.
- **Agent Experience (AX) — correctness by construction.** The
  design target is that even the weakest coding agent can build a
  highly customised agent: one obvious way per
  task, constrained and validated building blocks, standardized
  `KAIT-E*` error codes, a machine-readable agent manifest,
  and examples that compile verbatim. Whether they do is being
  measured, not claimed ([Roadmap](#roadmap)). Don't make the agent
  remember what the system can enforce.
- **Thinking-order writing.** You express intent in the order you
  think it — model, tools, prompt, middleware — not in the order a
  graph runtime demands. Execution Model is not Programming Model:
  no nodes, no edges, no state reducers to wire before the first
  answer. Orchestration stays in your Kotlin: `coroutineScope`,
  `async`, `Flow`, and ordinary functions.

No annotation-driven wiring, no reflection, no code generation, no
graph runtime. The only annotation you need
is `@Serializable` on your own data classes (the experimental
`@Description` on a property is optional). Running a Kait
capability inside another framework is experimental, shown once
so far (see [Why Kait?](#why-kait)).

## Why Kait?

Kait is for Kotlin developers who want AI ability inside their
backend without adopting a whole new programming model:

- **Kotlin-native.** `suspend` hooks (one async form, not sync/async
  twins), `Flow` streaming, immutable state, `@Serializable` data
  classes for tool inputs and structured outputs.
- **Lightweight.** The core depends only on coroutines,
  kotlinx.serialization and the SLF4J API. Providers and integrations are separate
  modules — you only pull in what you use.
- **Ktor-first integration; framework independence is experimental.**
  Install the `kait-ktor` plugin for ready-made JSON and SSE agent
  endpoints with auth-namespaced conversation history, or call Kait
  from any JVM backend through its own runtime. Hosting a Kait
  capability inside another agent framework is not a shipped
  feature: it was shown once, by an unpublished proof of concept, where an agent
  of another framework runs a capability written against `kait-api`
  only, with no Kait runtime on the classpath. What survives there:
  the allow check, declared idempotency keys, typed context,
  cancellation, and unknown-outcome reporting. What the host
  replaces: model retries, the attempt cap, and events for model
  calls. What is lost: restrictions, middleware hooks, Kait events
  and streaming, the run deadline, operation-id reuse detection,
  tool retries, and refusal mapping; budget survives only in part.
  Adding `kait-api` also forces dependency upgrades on the host
  application. The proof's
  [README](../../proofs/koog-host/README.md) names the host and its
  version, the test behind each row, and each forced upgrade.
  No compatibility promise; bring your own host, keep your
  expectations experimental.
- **Testable.** A fake model ships with the toolkit, so your tests
  never need a network connection or an API key. Your CI stays
  blissfully offline.

## Three levels, one capability set

Simple things in one line. Complex things composed freely. New
agent architectures without reinventing the bottom layer. The same
capabilities at three depths — not three runtimes:

1. **Ready-to-use strategies and components.** `createAgent { }` with typed tools, structured
   output, streaming, middleware, and production-shaped defaults.
   A booking agent is read tools for search and availability plus a
   `writeTool` for the booking itself; the code is in [Tools](tools.md#a-booking-agent).
2. **Composable recipes and building blocks.** Replace one part, keep the rest: parallel
   searches across sources are ordinary `coroutineScope` + `async`,
   a planner is a structured-output invoke, an evaluator is a
   function. No parallel-agent node to learn; the framework runs and
   observes the calls, and asks them to stop when the run is
   cancelled.
3. **Kotlin execution primitives.** Research-grade architectures are plain
   `suspend` functions over the same model, tool, budget, and
   streaming contracts: no new graph node, no core change. The
   experimental run scope is this level's home: it runs the agent's
   middleware hooks (`beforeAgent`/`afterAgent` once around the
   block, `beforeModel`/`afterModel` around each model port call),
   the budget checks, streaming model calls, and an optional event
   collector for tool and token events. What it still lacks:
   conversation history and a checkpointer, so `beforeAgent` and
   `afterAgent` see no messages there and their returned state is
   unused. A tested composition can be packaged back up as a
   ready-to-use strategy for the next developer.

Features exist at different maturity levels, and the level is
always labelled: **stable** (the shipped surface above) or
**experimental**, marked `@ExperimentalKaitApi` in code and listed
under [API stability](../compatibility.md#stable-and-experimental-api). Complete copy-and-modify
examples such as `examples/booking` and `examples/react-chat` ship
today; a recipe registry with versioned, compiling entries and
research labs are roadmap, not shipped labels. Rich features and
low abstraction burden are separate axes: a missing capability forces a coding agent to
reinvent it inconsistently, so breadth itself is an AX feature —
as long as each feature states its maturity.

Discovery is part of the product, because an API a coding agent
cannot find might as well not exist. Shipped today: the README and guides
with compiling examples, `AGENTS.md`, `llms.txt` / `llms-full.txt`,
the experimental agent manifest (`agent.manifestJson()`), typed
contracts that fail at compile or registration time, and
diagnostics that name the fix. Roadmap, not shipped: task-oriented
skills for coding agents, a recipe registry, and a capability
manifest covering what Kait does *not* have yet, so agents stop
inventing APIs. Correct usage should come from discoverable APIs,
strong types, executable examples, and contract tests — not from
remembering a long best-practices document.

## When to use Kait — and when not to

Use Kait when you are building a Kotlin backend (Ktor or any JVM
service) and want an agent loop with tools, middleware, streaming,
and structured output, with minimal dependencies. It fits chatbots,
internal copilots, and structured extraction from LLM replies.
Hosting Kait inside another framework is experimental (one
unpublished proof, above), so do not pick it today for that.

Do not use Kait (yet) when you need: a large catalog of prebuilt
integrations (vector stores, document loaders, chains); deep Spring
integration; graph-based multi-agent orchestration, which this release does not have; a stable
human-in-the-loop pause and resume inside the agent loop — it exists
but is experimental (`start` and `resume`; a plain Kotlin run scope
can wait for approval with the experimental `callAfterApproval`); or a
stable 1.0 API — Kait is pre-release and the API may still change.

**Is it production-ready?** Not yet: pre-release, API may change
before 1.0. The defaults are production-shaped (bounded steps,
timeout, retries with jittered backoff, parallel tool calls,
`afterAgent` hooks that still run after a cancellation, for at most
`cleanupTimeout`), and the core is reflection-free, but treat
this alpha as software for early adopters.

**Is Kait designed for coding agents?** Yes — agent experience (AX)
is a design target alongside developer experience: typed context,
typed tools/outputs, middleware contracts with documented authority
tiers, bounded retries and budgets, idempotency keys on tool calls,
offline `FakeModel` tests, diagnostics that name the fix, write
tools that do not compile without an `allow` check, standardized
`KAIT-E*` error codes, and an
experimental agent manifest (`agent.manifestJson()`, opt-in).
Whether weaker coding agents succeed more often with this surface
— Time to First Correct Agent, including follow-up changes — is
being measured, not claimed; see [Roadmap](#roadmap).

**How fast is it?** Framework overhead is measured with fake models (no API calls) in
`benchmarks/`; the methodology is documented there. Numbers will be
published once they are reproduced on a quiet machine — with a real
model call, provider latency dominates end-to-end time regardless of
framework.

## Status

Status: alpha. `0.2.0-alpha.2` is on Maven Central; Kait is
under active development and the API may change before 1.0.
Feedback is very
welcome. Shipped in `0.1.0-alpha.1`: typed read and write tools, the
tool-call gate, structured output, streaming, middleware hooks,
dynamic system prompts, tool retry in the tool contract, typed
model refusals, error codes, and the agent manifest.
New in `0.2.0-alpha.2`, all experimental: approval by a person
in the main agent loop (`start`, `decide`, `resume`: the turn
pauses, is saved in an execution store and resumes after a
restart), Ktor routes for it, a [child agent](delegation.md) a turn
can hand a task to, and the JDBC store as a published
module. A model of the tool operation design is checked in
the [verification folder](../../verification/README.md); it is not yet tied to the
code. See [Approval by a person](tools.md#approval-by-a-person-experimental),
[Guarantees](../guarantees.md) and [Roadmap](#roadmap).
`0.2.0-alpha.2` also changes some stable calls of `0.1.0-alpha.1`; the [changelog](../../CHANGELOG.md) lists each
change with the call before and after.

Kait is an independent project.

## Roadmap

Shipped: `createAgent`, six middleware hooks, typed read and
write tools, the tool-call gate, structured output, streaming,
dynamic system prompts, tool retry in the tool contract, typed
model refusals, standardized error codes, an experimental
agent manifest, in-memory checkpointer, OpenAI provider
(Chat Completions and Responses), Ktor integration, production
middleware, and a fake model for tests. Alpha, on Maven Central since
`0.1.0-alpha.1`.

Added in `0.2.0-alpha.2`, all experimental: approval by a person in
the main agent loop (`start`, `decide`, `resume` and their streaming
forms; the turn pauses, is saved in the execution store and resumes
after a restart), with each approval bound to one call, one principal
the application names, and an expiry; `kaitTurns` routes for it in `kait-ktor`; one
transition table for every tool call
([tool call states](../tool-operation-states.md)); a
[child agent](delegation.md) as one tool call of a turn; and
`kait-store-jdbc` as a published module. What each of these
guarantees, and the tests behind it, is in
[Guarantees](../guarantees.md).

Checked in, as a model of the design: the tool call state machine,
with the properties that an unauthorised write never reaches its
handler, an approval never authorises a different call, arguments
other than the ones its approver approved, or the same call twice,
the expiry sweep finishes only runs whose approvals expired, a confirmed write is not run again on resume, and an
unknown outcome is never retried automatically. See
[Verification](../../verification/README.md) for bounds and assumptions.
Next, not shipped: tying those results to the Kotlin code by
conformance tests that replay traces of the runtime into the model.

Also being measured: Time to First
Correct Agent — a booking-agent benchmark in five stages (mock
search agent; parallel multi-source search with bounded
concurrency; multi-turn date changes; confirmed, idempotent
booking creation; Ktor SSE with error recovery and redaction),
run with coding agents on Kait and on other frameworks with their
full official docs, skills, and templates, scoring compile and
first-test success, repair rounds, framework boilerplate, and
tool-contract violations at each stage. Also measured: whether
plain Kotlin coroutines already express multi-agent orchestration
(`experiments/no-dsl-orchestration`) and how many decisions the
common Ktor scenario requires. New public concepts wait for those
results; runtime correctness fixes and labelled recipes/labs work
proceed in parallel, and anything touching real writes must pass
the core safety contracts first.

Roadmap, not shipped: ready-made strategies beyond the built-in
loop (plan-and-execute, reflection, supervisor), memory components,
retrieval beyond the experimental, unpublished `kait-rag`, a recipe
registry, task-oriented coding-agent skills,
a capability manifest of absent features, and labs research
implementations. Do not generate code using them yet.

Explicit non-goals for core: RAG catalogs, dozens of providers or
integrations, vector stores, graph designers, hosted UI.
