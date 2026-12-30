# Old tool results

> Kait 0.4.0-alpha.1. All pages: https://ryvn-dev.github.io/kait/llms.txt

A conversation keeps every tool result, and each model call carries the conversation again. After twenty searches the
model is sent twenty results to answer a question about the last one. `oldToolResultsMiddleware` (experimental, in
`kait-middleware`) sends the results of the last exchanges whole and one line in place of each older one:

```kotlin
@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.middleware.oldToolResultsMiddleware

fun helpDesk(model: ChatModel): SimpleAgent = createAgent {
    this.model = model
    checkpointer = InMemoryCheckpointer()
    tools { // results stay in every request
        writeTool<Refund>(
            "refund_order", "Pays an order back",
            allow = { _, _ -> ToolDecision.Allow },
            idempotencyKey = { refund, _ -> "refund:${refund.orderId}" },
        ) { refund, _, key -> payments.refund(refund.orderId, key) }
    }
    middleware {
        use(oldToolResultsMiddleware(keepExchanges = 3) { // results older than the last 3 questions leave the request
            readTool<Topic>("search_handbook", "Searches the staff handbook") { topic -> handbook.search(topic.words) }
        })
    }
}
```

These rules hold for every request:

- **Only the request changes.** The stored conversation, the messages of the result and `sources()` keep every tool result.
- **A call keeps its result.** The call stays with its arguments, and the line stands where its result was.
- **Only the tools of the block lose old results.** A write tool in it is refused.

## At a glance

| To | Remember |
|---|---|
| [Choose the tools](#which-tools) | Reads that the model can make again. Never a write. |
| [Choose how many exchanges stay](#what-an-exchange-is) | The question being answered counts, so the smallest number is 1. |
| [Know what the model reads](#what-the-model-reads) | That the call worked, and that it can call the tool again. |
| [Know what it costs](#what-it-costs) | The model may repeat a call, and a cached prompt is read anew from the changed line on. |
| [Choose between this and a summary](#this-a-summary-or-a-shorter-history) | This makes no model call and keeps every question and answer. |
| [See what is tested](#what-is-tested) | `OldToolResultsMiddlewareTest` holds the cases. |

## Which tools

The block takes what `tools { }` takes, so moving a tool is moving its line. A tool in it is a tool of the agent like any
other: its `allow` check, its limits and every middleware apply. Put in it the reads with long results that the model can
make again, such as a search or a page of a file.

A write tool in the block fails with [KAIT-E216](https://ryvn-dev.github.io/kait/errors/index.md#kait-e216) when the middleware is built. The result of a
write is how the model knows that it was made; without it, the model could make it again. An imported tool counts as a
write until you declare it as a read.

A tool stands in one place: in `tools { }`, in this block, or in the block of
[`toolSearchMiddleware`](https://ryvn-dev.github.io/kait/guide/tool-search/index.md). In two of them it is registered twice, and the agent is not built.

## What an exchange is

An exchange is a user message and everything up to the next user message: the calls, their results and the answer. The one
the model is answering counts:

| `keepExchanges` | Results sent whole |
|---|---|
| 1 | those of the current question |
| 3 | those of the current question and the two before it |
| 0 or less | refused with [KAIT-E216](https://ryvn-dev.github.io/kait/errors/index.md#kait-e216) |

All rounds of the current question stay whole, however many there are, so one question with fifty searches still sends
fifty results. Bound those with `maxSteps` or `toolCallLimitMiddleware`.

The feedback of a `reask` and the first request to repair a structured answer belong to the question they are about. With
`structuredRepairAttempts` over 1, a later repair can count as an exchange of its own, so its request can carry fewer older
results.

In a [run scope](https://ryvn-dev.github.io/kait/durable-steps/index.md) the model calls of the whole scope are counted together, so a request can keep more
results whole than you asked for.

## What the model reads

In place of an old result of `search_handbook`:

```text
[This call to 'search_handbook' worked. Its result is from earlier in the conversation and is no longer shown. You can call 'search_handbook' again with the same arguments to get the result as it is now.]
```

Two results stay as they are: an error, and one that is no longer than this line. The parts of a replaced result, such as
the note of a file, leave the request with its text.

## What it costs

- The model may call the tool again for something it read before. That is one more model call and a step.
- What the model said about an old result stays, and the result it could check that against does not. When your code checks
  sources, as in [Answers from your documents](https://ryvn-dev.github.io/kait/guide/retrieval/index.md), a citation needs a result of the current run in any case.
- With each new question one more exchange turns into lines. A provider that caches the start of a request has to read it
  anew from the first changed line on.
- Kait has no measurement of which number suits a task, or of how often a model calls again when it should.

## This, a summary or a shorter history

| Use | When | What the model loses |
|---|---|---|
| `oldToolResultsMiddleware` | Tool results are most of the conversation | Old results; it can call again |
| [`summarizationMiddleware`](https://ryvn-dev.github.io/kait/production/index.md#long-conversations) | The questions and answers alone are too long | What the summary leaves out; costs a model call |
| `maxMessages` of a [checkpointer](https://ryvn-dev.github.io/kait/guide/memory/index.md) | Old turns do not matter | Old turns whole, from the stored conversation too |

They work together. `summarizationMiddleware` counts tokens before this middleware shortens the request, so it can
summarize earlier than the request sent would need.

## What is tested

`OldToolResultsMiddlewareTest` in `kait-middleware` runs these cases with a scripted model:

- the last exchanges stay whole, each older result is one line, and the stored conversation keeps every result;
- each call and its result stay a pair, and nothing but the text of an old result differs from the stored messages;
- a tool outside the block, a write, an error and a short result stay as they are;
- every round of the current question stays whole, after a rejected answer and in a repair too;
- a run that stopped in a tool or in a model call and was resumed by another agent sends the same requests as one that did
  not stop;
- a write tool, 0 and a negative number are refused.

`LongPdfChatTest` in [`examples/pdf-chat`](https://github.com/ryvn-dev/kait/tree/v0.4.0-alpha.1/examples/pdf-chat) asks 30 questions about a file of 400 pages with it. No
test asks a real model whether it calls again when it should.
