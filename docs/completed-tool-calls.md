# `completedToolCalls`: which tool calls ran before the step limit

`MaxStepsExceededException` (KAIT-E101) carries `completedToolCalls`, a `List<String>` of tool names. No other
exception has it.

## Use it to decide whether to look first

Each snippet on this page shows the imports that the ones above it do not.

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/errors/CompletedToolCalls.kt#step-limit -->
```kotlin
import dev.ryvn.kait.MaxStepsExceededException

val writeTools = setOf("refund")
val answer = try {
    agent.invoke("Refund order 7").text
} catch (e: MaxStepsExceededException) {
    val writes = e.completedToolCalls.filter { it in writeTools }
    if (writes.isEmpty()) {
        "Stopped at the step limit. No write tool is named, so ask again once the cause is fixed."
    } else {
        "Stopped at the step limit after $writes. Ask the payment system what it did before you ask again."
    }
}
```

Before you send the request again, look for a write tool in the list. If one is named, first ask the system it writes
to, by the call's idempotency key. Nothing that ran is undone.

> **Warning:** Never use the list as proof that a write took effect, or as a list of what to run again. It has no
> arguments, no results, no outcomes and no idempotency keys.

## At a glance

| Part | What it covers |
|---|---|
| [What the list holds](#what-the-list-holds) | Its order, its guarantee, and what it does not say |
| [What is named and what is not](#what-is-named-and-what-is-not) | One row for each way a call can end |
| [`toolCalls`](#which-calls-a-run-made-and-whether-every-write-went-through) | Each call of the run that is over, with its outcome and key |
| [`allWritesCompleted`](#when-allwritescompleted-is-true) | One answer for all writes of a run |
| [`toolWrites()`](#when-the-process-is-gone) | The same question, asked of the store |
| [Where the rest is](#where-the-rest-is) | Arguments, results, outcomes and the next step |

## What the list holds

- It holds one name for each tool call of the run that is over when `maxSteps` stops it, in the order the model asked
  for them. A tool called twice is named twice.
- It guarantees that a write of this run that took effect, or may have, is named. The one exception is a handler that
  writes and then throws `ToolDeniedException`, which says that it refused the call.
- It does not say that a call succeeded. "Completed" means over. A call that failed is named, and so is a write whose
  outcome is unknown (KAIT-E123).

## What is named and what is not

| Call | Named |
|---|---|
| Returned a result | yes |
| Failed, or ran over its time limit | yes |
| Write whose outcome is unknown | yes |
| Retried by the tool's retry policy | once |
| Handed to a child agent that ran | yes, by the name the parent gives it; the child's own calls are not |
| Denied by `allow`, a restriction or a person | no |
| Unknown tool, arguments that are not valid, no idempotency key, or a reply that was cut off | no |
| Refused by its own handler with `ToolDeniedException`, or denied when a retry was checked again | no, though the handler started |
| Answered by a `wrapToolCall` middleware that did not call the tool | no |
| Asked for in the last round, which the limit stopped before it ran | no |
| Made in an earlier turn of the same conversation | no |

A turn that paused and was resumed keeps its list, so the calls before the pause are named too. After a pause one case
is wrong: a read that a middleware answered in the step in which 0.2.0-alpha.2 paused the turn
[is named](limitations.md).

The count in the message of KAIT-E101 ("2 tool call(s) ran") is the size of this list.
`CompletedToolCallsTest`, `TruncatedToolCallTest` and `SettlementProductTest` check these rules.

## Which calls a run made, and whether every write went through

> **Note:** Experimental.

`AgentResult.toolCalls` has one `RunToolCall` for each tool call of the run that is over, in the order the model made
them: the tool, whether it writes, its outcome, whether its handler was called, and the idempotency key of a write.

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/errors/RunToolCalls.kt#every-write -->
```kotlin
@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.ExperimentalKaitApi

val result = agent.invoke("Refund order 7")
val answer = if (result.allWritesCompleted) {
    "Refunded."
} else {
    "Not sure: " + result.toolCalls.filter { it.writes }.joinToString { "${it.toolName} ${it.outcome}" }
}
```

`KaitException.toolCalls` has the same list for a run that failed.

### When `allWritesCompleted` is true

`allWritesCompleted` is true when the run made a write and, for each tool and idempotency key, the last write completed
in its handler. So it is false, and `toolCalls` says why, when

- the run made no write;
- a write failed, was refused or has an unknown outcome, and no later write with its key completed;
- a write was refused before it had a key, also when the model corrected it and the next one completed;
- a `wrapToolCall` middleware answered a write without calling its tool;
- a call went to a child agent, even when every write of the child completed: they are in the child's own run
  (`childRunId`);
- the calls are not all known: 0.2.0-alpha.2 stored the turn after it had made calls. `allToolCallsRecorded` is then
  false, and `toolCalls` begins where this version went on.

It speaks of the calls the model made. A write of your own code, in a handler, a middleware or a `durableStep`, is not in
it. Without an execution store it holds as well, but nothing is left to ask once the process stops.

### When the process is gone

When the process is gone, ask the store. `toolWrites()` reads the writes of a run from its steps, and `listRuns` finds the
run by the idempotency key of a write:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/errors/RunToolCalls.kt#by-key -->
```kotlin
import dev.ryvn.kait.core.toolWrites

val outcomes = store.listRuns(limit = 10, idempotencyKey = key).flatMap { run ->
    store.loadRun(run.runId)?.toolWrites().orEmpty().filter { it.idempotencyKey == key }.map { it.outcome }
}
```

An empty list does not say that the write was never made: `invoke` and `stream` store no steps, and a deleted run is
gone. A key of more than 512 characters is found by reading every step of the JDBC store, so keep keys short.
`RunToolCallsTest`, `StoredToolWritesTest` and `StepColumnsContract` check these rules.

## Where the rest is

- Arguments and what the model read for each call: `exception.messages`, in its `Assistant` and `ToolOutput` messages.
- What a tool returned for your code: [`RunToolCall.content`](guide/tools.md#return-more-than-text).
- The outcome of each call: `ToolFinished.outcome` on a [stream](guide/streaming.md), or an `AgentListener`
  ([production](production.md)).
- What a turn of `start` did, with its writes and what to do next:
  [`runRecord(runId)`](durable-steps.md#what-happened-to-this-run).
- Why the run reached the limit, and what to do: [KAIT-E101](errors.md#kait-e101).
