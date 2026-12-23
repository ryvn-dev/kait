# `completedToolCalls`: which tool calls ran before the step limit

`MaxStepsExceededException` (KAIT-E101) carries `completedToolCalls`, a `List<String>` of tool names. No other
exception has it.

- **What it is:** one name for each tool call of the run that is over when `maxSteps` stops it, in the order the model
  asked for them. A tool called twice is named twice.
- **What it guarantees:** a write of this run that took effect, or may have, is named. The one exception is a handler
  that writes and then throws `ToolDeniedException`, which says that it refused the call.
- **What it does not say:** that a call succeeded. "Completed" means over. A call that failed is named, and so is a
  write whose outcome is unknown (KAIT-E123).
- **Before you send the request again:** if a write tool is named, ask the system it writes to first, by the call's
  idempotency key. Nothing that ran is undone.
- **Never use it** as proof that a write took effect, or as a list of what to run again: it has no arguments, no
  results, no outcomes and no idempotency keys.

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

A turn that paused and was resumed keeps its list, so the calls before the pause are named too. One case is wrong after
a pause: a read that a middleware answered in the step that paused [is named](limitations.md).

The count in the message of KAIT-E101 ("2 tool call(s) ran") is the size of this list.
`CompletedToolCallsTest`, `TruncatedToolCallTest` and `SettlementProductTest` check these rules.

## Use it to decide whether to look first

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/errors/CompletedToolCalls.kt#step-limit -->
```kotlin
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

## Where the rest is

- Arguments and what the model read for each call: `exception.messages`, in its `Assistant` and `ToolOutput` messages.
- The outcome of each call: `ToolFinished.outcome` on a [stream](guide/streaming.md), or an `AgentListener`
  ([production](production.md)).
- What a turn of `start` did, with its writes and what to do next:
  [`runRecord(runId)`](durable-steps.md#what-happened-to-this-run).
- Why the run reached the limit, and what to do: [KAIT-E101](errors.md#kait-e101).
