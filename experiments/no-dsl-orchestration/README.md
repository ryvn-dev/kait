# Experiment A: orchestration without a DSL

Question: can ordinary Kotlin orchestrate several agents, tool
calling, streaming, conditional work, parallelism, and timeout
without a graph or orchestration DSL?

The app in `src/main/kotlin` analyzes a restaurant in thinking
order: sales and staffing run in parallel with `async`; stock
analysis starts only when the sales finding names an anomaly;
streaming is collected as a `Flow`; the whole report is bounded
by `withTimeout`. Agents exchange plain data classes. No new
public concept was added for this experiment.

## What plain Kotlin expressed well

- Parallel fan-out and fan-in: `coroutineScope` + `async`/`await`.
- Conditional dependency: a normal `if`/`let` on a typed finding.
- Cancellation and timeout: structured concurrency propagates to
  every child agent and tool.
- Typed exchange: data classes, checked by the compiler.
- Streaming one agent: `Flow<AgentEvent>` collected in place.

## Needs plain Kotlin could not express

1. A shared budget across child agents. Each `invoke` starts a
   fresh run with fresh counters, so budget and call limits do
   not compose across invokes: three children can each spend a
   full budget. Nothing meters total model calls, tokens, or
   cost across the group. A shared, atomically metered budget is
   the clearest gap.
2. Correlated tracing. Each invoke also starts a fresh run id
   with no parent/child link, so tracing does not compose across
   invokes either; reconstructing one report from three runs'
   events is manual bookkeeping.
3. Mid-run steering. Once `analyzeSales` starts, new information
   cannot redirect it; the only options are cancel and restart,
   losing completed work.
4. Durable resume. If the process dies between sales and stock,
   the coroutine stack is gone; recovery means re-running from a
   checkpoint the application designs itself.
5. Cross-agent approval state. A write tool in one child can ask
   for approval, but siblings cannot observe or wait on that
   decision without application-level channels.

Items 3-5 need genuinely new semantics. Items 1-2 could be
served by propagating a small amount of run context to child
agents. Nothing here required nodes, edges, or a state reducer.
