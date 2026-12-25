# Many tools

An agent sends the description and the schema of every tool with every model call. With many tools, your own or imported
over MCP, that is a long list to pay for and to choose from. Tool search (experimental, in `kait-middleware`) keeps a
group of tools out of the list until the model finds them with one search tool:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/toolsearch/ToolSearchGuideTest.kt#order-desk -->
```kotlin
@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.Tool
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.middleware.toolSearchMiddleware

fun orderDesk(model: ChatModel, imported: List<Tool>): SimpleAgent = createAgent {
    this.model = model
    tools { readTool<OrderId>("get_order", "Reads one order") { order -> orders.read(order.id) } } // always in the list
    middleware { use(toolSearchMiddleware { addAll(imported) }) } // found by search
}
```

These rules hold for every search:

- **You decide one thing**: which tools stand in which block. The block of `toolSearchMiddleware` takes what `tools { }`
  takes, so moving a tool is moving its line.
- **A found tool is the same tool.** Its `allow` check, approval, limits, your `restrictTools` rules and every middleware
  apply to a call as they do without a search.
- **Only the tools of the block can be found**, and one that was not found does not run.

## At a glance

| To | Remember |
|---|---|
| [Choose what stays in the list](#what-to-keep-in-the-list) | Keep the few tools most runs need; the rest goes behind the search. |
| [Know what the model reads](#what-the-model-reads) | "Nothing matched" is a result, a failed search is an error. |
| [Know how long a tool stays found](#how-long-a-tool-stays-found) | As long as the search result is among the messages the model reads. |
| [Match by meaning](#match-by-meaning) | The default matches words; a `ToolMatcher` of yours can ask an embedding model. |
| [Know what it costs](#what-it-costs) | Each search is one more model call. |
| [See what is tested](#what-is-tested) | `ToolSearchMiddlewareTest` holds the cases. |

## What to keep in the list

Tools in `tools { }` are in every request. Keep there what most runs need, and what the model has to know of without a
search. With a handful of tools you need no search at all.

All tools of the agent are in its [manifest](tools.md#error-codes-and-the-agent-manifest), the searchable ones too. What
each step really offered is in the [run record](../durable-steps.md#what-happened-to-this-run) of a stored run: `offered`
of a `model.started` event names those tools.

## What the model reads

The search tool is `search_tools` with one argument, `query`. Its answers, and the one for a call that comes too early:

| When | The model reads |
|---|---|
| Tools matched | The name and the start of the description of up to `maxResults` tools, 5 by default, the best first. They are in its list from the next model call on. |
| More matched | The same, and that more exact words find others. |
| Nothing matched | A normal result: no tool matched these words, and to search once more with other words for the same thing before it tells the user that it cannot do it. |
| The search failed | An error result: it is not known whether a tool fits. The exception goes to `onToolError` or the log, not to the model. |
| It calls a tool that it did not find yet | An error result: the tool was not offered, and which tools it can call, `search_tools` among them. The tool does not run. |

If one of your tools is named `search_tools`, the agent is not built (KAIT-E216). Pass another `name` for the search tool.

## How long a tool stays found

Kait keeps no list of found tools. Before each model call it reads the search results among the messages of that call, so
a tool stays found over a pause for an approval, a `resume` in another process and the later turns of a conversation.

> **Warning:** When `summarizationMiddleware` or a middleware of yours takes a search result out of the messages, its
> tools leave the list too, and the model has to search again.

A search takes nothing away from other middleware: a tool that one of yours removes from the request stays out of it,
found or not.

## Match by meaning

The default, `ToolMatcher.Keywords`, compares the words of the query with those of each name and description and ranks them
with BM25. It needs no model and no index. It reads `refundOrder` and `refund_order` as two words, and a word of the name
counts twice. It knows no synonyms: `repay` does not find `refund_order`. A better description helps more than a longer
query.

To match by meaning, implement `ToolMatcher`. It gets the query and the tools of the block, and returns the ones that fit,
best first:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/toolsearch/ToolSearchGuideTest.kt#by-meaning+use-by-meaning -->
```kotlin
@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Tool
import dev.ryvn.kait.middleware.ToolMatcher
import dev.ryvn.kait.middleware.toolSearchMiddleware

/** [likeness] asks your embedding model how close two texts are, from 0 to 1. */
class ByMeaning(private val likeness: suspend (String, String) -> Double) : ToolMatcher {
    override suspend fun match(query: String, tools: List<Tool>): List<Tool> =
        tools.map { tool -> tool to likeness(query, tool.description) }
            .filter { (_, score) -> score > 0.5 }
            .sortedByDescending { (_, score) -> score }
            .map { (tool, _) -> tool }
}

middleware { use(toolSearchMiddleware(matcher = ByMeaning(likeness)) { addAll(imported) }) }
```

Throw when the search could not be made, and return an empty list only when nothing fits: the model takes an empty list
for "there is no such tool". A tool that is not in the list you were given fails the search with
[KAIT-E262](../errors.md#kait-e262).

## What it costs

- A search is a model call and a step: it counts toward `maxSteps`, 8 by default, and `toolCallLimitMiddleware`.
- The list of tools changes when a tool is found. A provider that caches the start of a request may have to read it anew.
- Kait has no measurement of how many tools a model can choose from well. Try your own questions with and without a search.

## What is tested

`ToolSearchMiddlewareTest` in `kait-middleware` runs these cases with a scripted model:

- a found tool is offered from the next model call on, and one that was not found does not run;
- a found write keeps its `allow` check, a `restrictTools` rule, a call limit and an approval;
- a second agent over the same store goes on with what the first one found, stopped in the search or after it;
- the run record lists what each step offered, 6 of 201 tools in one case;
- nothing matched, a blank query, a matcher that throws and one that returns a tool of its own.

No test asks a real model whether it searches when it should.
