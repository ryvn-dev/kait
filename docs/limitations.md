# Limitations

What Kait does not do in this release. Each item comes from a disabled
acceptance test (see [acceptance-scenarios.md](acceptance-scenarios.md)
and the "Known gaps" part of `./gradlew reliabilityTable`), from the
known limitations in `CHANGELOG.md`, or from [stores.md](stores.md).

## Scope

- There is no retrieval (RAG) and no multi-agent coordination.
- Tool approval is a synchronous decision inside the run. A run cannot
  pause for a human, be persisted, and resume later.
- `kait-ktor` has no structured-output HTTP endpoint. Write your own
  route with `agent.invoke<T>()` (the README shows one).
- The published artifacts ship one checkpointer, the in-memory one.
  The JDBC conversation store in `kait-store-jdbc` is experimental and
  unpublished.

## Runs and durability

- Durable runs are experimental and limited to a run scope you write:
  `durableStep` and `callAfterApproval` on `runScope(context,
  executionStore, runId)`. The built-in loop (`invoke`, `stream`) does
  not pause for approval or resume after a restart.
- A tool that ran but whose result was not saved before a crash is an
  unknown outcome on resume; Kait throws instead of guessing, and the
  application asks the other system with the idempotency key.
- A run cannot be started once and then watched by id. Every stream
  request starts a new execution, so two frontends watching the same
  conversation run the turn twice; only the caller's idempotency key
  prevents a second write (`RunObservationTest`).
- Run-end hooks are told the run `Completed` before the history commit
  that follows them, and that commit can still fail. The SSE and JSON
  routes do not report completion before the commit
  (`CompletionAfterCommitTest`).

## Tools and concurrency

- Write tools requested in the same model step run in parallel. There
  is no policy that runs writes one at a time (`ParallelToolEffectsTest`).
- A started write that is cancelled because a sibling tool failed is
  reported as `Cancelled`, not as an unknown outcome
  (`ParallelToolEffectsTest`).
- There are no runtime-owned child runs and no ownership policy for
  them; only child work the caller starts and owns is cancelled with
  its parent (`ChildRunCancellationTest`).
- `timeout` bounds each `invoke`. No shared deadline spans a strategy
  that calls `invoke` several times (`StrategyConformanceCases`).

## Storage

`kait-store-jdbc` stores conversation history only. It does not manage
your domain state, run schema migrations, manage connection pools,
retention or deletion, or store execution state ([stores.md](stores.md)).
