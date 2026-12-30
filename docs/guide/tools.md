# Tools

A tool is a function the model can ask Kait to call. After this page you can declare one, decide which calls may run,
and handle a call that fails or is repeated.

The arguments of a tool are a `@Serializable` data class, and Kait generates the JSON schema the model sees from that
class. There are two kinds of tool:

- A read tool ([`readTool`](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-tools-builder/read-tool.html)) only looks something up, so it needs nothing else.
- A write tool ([`writeTool`](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-tools-builder/write-tool.html)) changes something outside the agent, such as an order or a booking. It needs a check that
  decides whether each call may run, and a decision about what happens when a call is repeated.

Every snippet on this page compiles in the repository's build, and shows the imports that the ones above it do not. Error
codes are explained in the [error reference](../errors.md).

## A read tool

This agent has one read tool. Kait generates the JSON schema from `WeatherInput`, so you never write it by hand:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/tools/Tools.kt#weather-tool+weather-invoke -->
```kotlin
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi
import kotlinx.serialization.Serializable

@Serializable
data class WeatherInput(val city: String)

val agent = createAgent {
    model = openAi("gpt-6-luna", reasoningEffort = "none")
    systemPrompt = "You are a helpful assistant."

    tools {
        readTool<WeatherInput>("get_weather", "Get the current weather for a city") { input ->
            weatherService.current(input.city)
        }
    }
}

val result = agent.invoke("What's the weather in Taipei?")
// Kait calls get_weather, feeds the result back to the model,
// and returns the final answer.
```

`weatherService` stands for your own code. The example sets `reasoningEffort = "none"` because `gpt-6-luna` calls tools
on Chat Completions only with that value. See [Models](models.md) for the setting and its values.

A tool you register with `readTool<...>` is a read tool, and needs nothing more than this.

## No arguments, one argument, or a typed result

Tool arguments are always a JSON object, so a tool that takes one value still takes a data class with one field, such as
`City(val name: String)`. If the input type is not an object, such as `String` or `List<String>`, registering the tool
fails with `KAIT-E207`.

Two more shapes are experimental:

- `readTool<City, Forecast>(...) { city -> Forecast(...) }` sends a `@Serializable` result as its JSON, and a `String`
  as it is.
- `readTool("clock", "Current time") { -> now() }` takes no arguments.

Both need an opt-in. Add `@OptIn(ExperimentalKaitApi::class)`, or, for the whole module, the compiler option
`-opt-in=dev.ryvn.kait.ExperimentalKaitApi`. In `build.gradle.kts`, that option is
`kotlin { compilerOptions { optIn.add("dev.ryvn.kait.ExperimentalKaitApi") } }`. This example uses the annotation:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/tools/ToolShapes.kt#shapes -->
```kotlin
@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi
import kotlinx.serialization.Serializable
import java.time.Instant

@Serializable
data class City(val name: String)

@Serializable
data class Forecast(val city: String, val summary: String, val highCelsius: Int)

val agent = createAgent {
    model = openAi("gpt-6-luna", reasoningEffort = "none")
    tools {
        readTool("clock", "Current time in UTC") { -> Instant.now().toString() }
        readTool<City>("weather", "Current weather in a city") { city -> weatherService.current(city.name) }
        readTool<City, Forecast>("forecast", "Tomorrow's forecast for a city") { city ->
            Forecast(city.name, "light rain", highCelsius = 14)
        }
    }
}
```

If you name only the input type, as in `readTool<City>`, the function returns `String`. To return a value, name both
types: `readTool<City, Forecast>`.

## Say what an argument means

The model sees each argument's name and type. If those do not say enough, for example about a date format or a unit, add
the experimental `@Description` to the property:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/tools/DescribedArguments.kt#described-arguments -->
```kotlin
@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.Description
import dev.ryvn.kait.ExperimentalKaitApi
import kotlinx.serialization.Serializable

@Serializable
data class SearchFlights(
    @Description("Three-letter IATA code of the departure airport, such as OSL.") val from: String,
    @Description("Local departure date, YYYY-MM-DD.") val day: String,
    val passengers: Int = 1,
)
```

The text becomes the property's `description` in the tool's JSON schema, in nested classes too. It is advice to the
model, not a check. Validate the value in the tool, or in `allow` for a write.

## Return more than text

The text a tool returns goes to the model. To give your own code something beside it, or to return one page of a longer
list, return a `ToolContent` (experimental):

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/tools/ReturnedSources.kt#tool-content+note-tool+returned-sources -->
```kotlin
import dev.ryvn.kait.ToolContent

@Serializable
data class NoteSearch(val words: String, val skip: Int = 0)

@Serializable
data class NoteSource(val title: String, val page: Int)

tools {
    readTool<NoteSearch, ToolContent>("search_notes", "Search the notes") { search ->
        val found = notes.search(search.words, search.skip)
        val content = ToolContent(found.text).withArtifact("sources", found.sources)
        if (found.hasMore) content.withNext("search_notes", search.copy(skip = search.skip + 20)) else content
    }
}

val sources = result.toolCalls.flatMap { it.content?.artifact<List<NoteSource>>("sources").orEmpty() }
```

| Part of a `ToolContent` | Who gets it |
|---|---|
| `text` | the model |
| `next` | the model, as one sentence after the text that names the call to make |
| `artifacts` | your code only, in `result.toolCalls`; the model never sees them |
| `parts` | the message to the model, as content parts; the `openAi(...)` provider sends the text only |

## A long output

An agent sends its model at most 80,000 characters of one tool's output. The number is not measured. Of a longer output
the model gets the head and a note that says how long it was, that its end is missing, and to read on before it answers:
with `read_tool_output`, a read tool the agent offers from then on. It reads the outputs of the same run and no others.
A `wrapModelCall` middleware that narrows the tools of a request does not remove it, unless it leaves no tool at all: to
go without it, set `maxToolOutputChars = null` or declare a tool of your own with that name. `wrapToolCall` middleware
sees the output uncut, and your code gets it in `RunToolCall.fullText`. Of an output of more than 1,048,576 characters,
only the first 1,048,576 are kept.

In a [turn with an execution store](../approval-in-the-loop.md), the store keeps that text and the artifacts with the
run, in clear text, until the run is deleted. A `resume` reads them back and does not call the tool again. After it,
`fullText` is null for a call that ran before: `store.stepOutput(call.runId, call.step)` reads the text.

Set `maxToolOutputChars` (experimental) to what your model's context leaves for one output, or to `null` for no limit.

## When a tool fails

By default, the model receives a tool's error and the request does not fail. To fail the request instead, set
`throwOnToolError = true`.

The same holds for malformed tool-argument JSON from the provider. The tool is never executed with invented input: the
model receives an error result and can call again with valid arguments. Arguments over 1048576 characters, or nested
deeper than 64 levels, are treated the same way, whichever model sent them (`KAIT-E142`).

If the model calls a tool that does not exist, Kait answers with the names it can use, for example "Unknown tool
'wether'. Tools you can call: weather, forecast." The names are those offered in that model request, at most 50, and
never one you hid from the model.

The model reads a `ToolException`'s own message, and an argument decoding error, as written. For any other exception it
reads only that the tool failed, with `KAIT-E104`. It never reads that exception's message, which can carry hosts, SQL
or keys. To write the text yourself, set the experimental `toolErrorText = { toolName, error -> ... }`.

In the handler of a write, the exception you throw also decides the recorded outcome:

- Throw `ToolException` only when nothing took effect. It records the call as failed, so the model may try again.
- Any other exception leaves the write's outcome unknown (`KAIT-E123`). That is right whenever the other system may have
  done the work.

When a write's handler runs another agent or a durable step, the writes in there count too. The outer write is
then also unknown in these cases:

- One of those writes is unknown, even when the handler returns normally.
- One of those writes took effect before the handler failed, even when it failed with `ToolException`.

Both cases include a write in a stream that the handler cut off with a time limit of its own.

Kait logs each failed tool call once, at WARN, on `dev.ryvn.kait.core.ToolCalls`, with the exception attached unless it
is a `ToolException`. To report the failure yourself instead, set the experimental
`onToolError = { toolName, error -> ... }`. The call's outcome is settled before `onToolError` runs, so an exception it
throws fails the run and never changes the outcome. If it throws after a write whose outcome is unknown, the run fails
with `KAIT-E123`.

A failing tool shows up in four places:

- in your logs, as that WARN line, if your application has an SLF4J binding (Kait ships the SLF4J API only);
- in `onToolError`, which replaces the log line:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/tools/ToolShapes.kt#on-tool-error -->
```kotlin
val watchedAgent = createAgent {
    model = openAi("gpt-6-luna", reasoningEffort = "none")
    tools {
        readTool<City>("weather", "Current weather in a city") { city -> weatherService.current(city.name) }
    }
    onToolError = { toolName, error -> System.err.println("Tool $toolName failed: $error") }
}
```

- in a stream, as an `AgentEvent.ToolFinished` event with `isError = true`. Print its `outcome` too: it is `Unknown` for
  a write that may have taken effect:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/tools/ToolShapes.kt#failed-tool-events -->
```kotlin
import dev.ryvn.kait.AgentEvent

agent.stream("What is the weather in Oslo?").collect { event ->
    if (event is AgentEvent.ToolFinished && event.isError) println("${event.name} ended ${event.outcome}: ${event.result}")
}
```

- in `listenerMiddleware`, whose `AgentListener` is told about every tool call
  ([run observability](../production.md#run-observability)).

## Check a result before the model reads it

A tool can succeed and still return something the model should not use. A `wrapToolCall` middleware runs around the
tool, so it sees the result first and can return another one:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/tools/CheckedResult.kt#checked-result -->
```kotlin
import dev.ryvn.kait.ToolResult
import kotlinx.serialization.json.Json

tools {
    readTool<City, Forecast>("forecast", "Tomorrow's forecast for a city") { city -> forecastFor(city.name) }
}
middleware {
    wrapToolCall { request, handler ->
        val result = handler(request)
        if (request.name != "forecast" || result.isError) return@wrapToolCall result
        val forecast = Json.decodeFromString<Forecast>(result.text)
        if (forecast.highCelsius in -60..60) {
            result
        } else {
            ToolResult(result.toolCallId, "Error: the forecast is not plausible. Say that there is none.", isError = true)
        }
    }
}
```

`result.text` is what the model would read. For a tool with a typed result, it is that result as JSON. An error returned
for a read takes the place of the answer, and the run continues.

A write has already run when its result gets here. The middleware can change the text the model reads, but never the
write's outcome or its error flag. To check a write's input before it runs, use
[`allow`](#the-check-that-runs-first) instead.

Return only after `handler` returned. If a write is still running when the middleware returns or throws, its outcome is
unknown (`KAIT-E123`), whatever it does later.

## A write tool

A tool that modifies external state is a `writeTool`. Its `allow` check is a required parameter with no default, so a
`writeTool` without a check does not compile. You declare which tools write: Kait does not catch a write declared with
`readTool`, where the check is optional.

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/writetool/WriteTool.kt -->
```kotlin
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi
import kotlinx.serialization.Serializable

@Serializable
data class CreateOrder(val storeId: String, val totalUsd: Int)

data class ConfirmedOrder(val intentId: String, val storeId: String, val totalUsd: Int)

data class Caller(val confirmed: ConfirmedOrder?)

class Orders {
    fun createOnce(order: CreateOrder, key: String): String =
        "created ${order.storeId} ($key)"
}

val orders = Orders()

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

`createAgent<Caller>` gives the agent a typed context: each call passes a `Caller`, and the tools receive it
([per-request context](memory.md#typed-per-request-context)).

[`verifyWrites`](verify.md) in `kait-test` searches this write under stops, lost replies and repeats.

### The check that runs first

The checks run in the core gate, before any `wrapToolCall` middleware, in this order:

1. The tool's own `allow`.
2. Each agent-wide `restrictTools(name) { request, context -> ToolDecision }` rule, in registration order.

The first `Deny` stops the call, and a check that throws denies it. A denial never executes the write. The model sees
`Error: tool call denied: <reason>`. If `throwOnToolError = true`, `ToolDeniedException` is thrown instead
(`KAIT-E114`, outcome `RunOutcome.Rejected`).

`allow` can suspend, for example to ask a person. The run timeout bounds that wait, and the run does not pause and
resume.

To test a rule, script the call with the fake model and look at how it ended. A denied call finishes with the outcome
`Rejected`:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/tools/DeniedCallTest.kt -->
```kotlin
import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals

@Serializable
data class CancelOrder(val orderId: String)

data class Shopper(val id: String)

class DeniedCallTest {
    @Test
    fun `an order of another customer is not cancelled`() = runBlocking {
        val owners = mapOf("o-1" to "ann")
        val cancelled = mutableListOf<String>()
        val agent = createAgent<Shopper> {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("cancel_order", buildJsonObject { put("orderId", "o-1") }),
                FakeStep.reply("I may not cancel that order."),
            )
            tools {
                writeTool<CancelOrder>(
                    "cancel_order", "Cancel an order",
                    allow = { input, shopper ->
                        if (owners[input.orderId] == shopper.id) ToolDecision.Allow else ToolDecision.Deny("not your order")
                    },
                    idempotencyKey = { input, _ -> "cancel:${input.orderId}" },
                ) { input, _, _ ->
                    cancelled += input.orderId
                    "cancelled"
                }
            }
        }

        val finished = agent.stream("Cancel o-1", Shopper("bob")).toList()
            .filterIsInstance<AgentEvent.ToolFinished>().single()

        assertEquals(ToolCallOutcome.Rejected, finished.outcome)
        assertEquals("Error: tool call denied: not your order", finished.result)
        assertEquals(emptyList(), cancelled)
    }
}
```

### Repeated calls and the idempotency key

A call can reach your write function twice or more: after a retry, a timeout or a restart, in a repeated turn, or when
the model asks again. Without a key the other system recognises, that is a duplicate write. The idempotency key is how
the system you write to recognises a repeat. Kait's core does not deduplicate execution itself.

The key you declare is computed at the gate and replaces the default key on `ToolCallRequest.idempotencyKey`. The
handler always receives it as its third parameter, so your repository can deduplicate retries of the same logical write.
The key is stable only as far as your function is deterministic for the same logical call. Never put a request, message
or run id in the key: the same write asked again in a new request then runs twice.

A turn of `start`, `resume` or `streamTurn` (experimental) also uses this key to see that an earlier request is still
unsettled. It then does not send the write, whatever the other arguments are, unless a person approved this call. The model
reads that the earlier request is being checked
([after an unknown outcome](../durable-steps.md#reconciling-a-started-step)). So put the tenant in the key: equal keys of two
tenants hold each other up.

Under `repeat = WriteRepeat.NewWrite`, the key is the operation id `runId:step:index`: the run id, the model step (from
0) and the call's position in that step (from 0). In the run id, `%`, `:` and `@` are written `%25`, `%3A` and `%40`, so
two runs never share a key. Each `invoke` and `stream` mints a new run id, so a retried turn gets a new key and the write
happens again. If you reuse one run id, those keys collide across different writes.

One write is refused outright. In a store-backed run scope (experimental), a `WriteRepeat.NewWrite` write called outside
the experimental `durableStep` is refused before it runs (`KAIT-E218`), because a resumed scope could hand a different
write an earlier write's key. Declare a key on the write tool, or call it inside `durableStep` (see
[When a write can run twice](../production.md#when-a-write-can-run-twice)).

### Before you repeat a failed run

The result of `invoke` does not say whether a write ran, and neither does the exception it throws. Before you call
`invoke` again, ask a `WriteCallRecorder` (experimental) in the coroutine context whether a write was called. If one
was, do not repeat the run. Ask the system it wrote to, by the idempotency key:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/tools/RepeatedRun.kt#write-called -->
```kotlin
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.WriteCallRecorder
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentLinkedQueue

val writes = ConcurrentLinkedQueue<String>()
val recorder = WriteCallRecorder { toolName, idempotencyKey -> writes += "$toolName ($idempotencyKey)" }
return try {
    withContext(recorder) { agent.invoke(message).text }
} catch (e: KaitException) {
    if (writes.isNotEmpty()) throw IllegalStateException("Not repeated, it called $writes: ask that system first.", e)
    agent.invoke(message).text // no write was called, so the repeat repeats none
}
```

The recorder is told that a write's handler is about to run, not how it ended. The outcome is in `ToolFinished.outcome`
of a stream and in the `ToolCallRecord` of a listener. The recorder hears the writes that run in coroutines under that
context. It does not hear one your tool starts in another scope.

## A booking agent

A booking agent has read tools for search and availability, and a `writeTool` for the booking itself. The required
`allow` check carries the user's confirmation. The declared idempotency key lets your system drop a repeat. Trusted
application code mints that key in the caller context, and the model never invents it. Kait still calls the tool again
on a retry, so the booking system deduplicates on that key:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/booking/Booking.kt#booking -->
```kotlin
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi
import kotlinx.serialization.Serializable

@Serializable
data class SearchHotels(val city: String, val checkIn: String, val checkOut: String)

@Serializable
data class CreateBooking(val hotelId: String, val totalUsd: Int)

data class ConfirmedOffer(val intentId: String, val hotelId: String, val totalUsd: Int)

data class BookingCaller(val confirmed: ConfirmedOffer?)

val bookingAgent = createAgent<BookingCaller> {
    model = openAi("gpt-6-luna", reasoningEffort = "none")
    tools {
        readTool<SearchHotels>("search_hotels", "Search hotels by city and dates") { input ->
            hotels.search(input)
        }
        writeTool<CreateBooking>(
            "create_booking", "Create a booking after the user confirms",
            allow = { input, caller ->
                val offer = caller.confirmed
                when {
                    offer == null -> ToolDecision.Deny("booking needs user confirmation")
                    input.hotelId != offer.hotelId || input.totalUsd != offer.totalUsd ->
                        ToolDecision.Deny("booking differs from the offer the user confirmed")
                    else -> ToolDecision.Allow
                }
            },
            idempotencyKey = { _, caller -> caller.confirmed?.intentId ?: "unconfirmed" },
        ) { input, _, key -> bookings.createOnce(input, key) }
    }
}
```

`hotels` and `bookings` stand for your own services. Multi-turn history comes from the checkpointer, and Ktor JSON and
SSE routes come from `kait-ktor`; see [memory](memory.md) and [Ktor](ktor.md). With mock providers and `FakeModel`, you
can run a proof of concept before any real booking API exists. [`examples/booking`](../../examples/booking) is the
complete app.

## Approval by a person (experimental)

A write tool can wait for a person. Declare it with `approval = requireApproval(...)`, give the agent an
`executionStore`, and run the turn with `start` instead of `invoke`. The turn pauses before the write. After someone has
decided, `resume` continues it, in this process or another one. `invoke` and `stream` refuse a step that calls such a
tool (`KAIT-E135`) before any of its tools runs.

To build it, see [Approval by a person](approval.md) or
[the shortest whole program](../recipes/approve-a-tool-call.md).

## Tools in a library (experimental)

[A tools module of your own](tools-module.md) goes through a whole one, with a template to copy. In short: a library of
tools depends on `kait-api` alone and offers one function that registers them. Publish a `ToolContract`
with it, which says which tools read and which write, what the library guarantees, and what it does not. `OrderBook`
stands for your own service:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/tools/OrderTools.kt#order-tools -->
```kotlin
@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolApproval
import dev.ryvn.kait.ToolContract
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolsBuilder
import kotlinx.serialization.Serializable

@Serializable
class OrderId(val id: String)

class Customer(val id: String)

fun ToolsBuilder<Customer>.orderTools(orders: OrderBook, approval: ToolApproval<OrderId, Customer>? = null) {
    readTool<OrderId>("find_order", "Find an order of the customer by its id") { order, customer ->
        orders.find(order.id, customer.id) ?: "This customer has no such order."
    }
    writeTool<OrderId>(
        "cancel_order", "Cancel an order of the customer",
        allow = { order, customer ->
            if (orders.find(order.id, customer.id) != null) ToolDecision.Allow else ToolDecision.Deny("not your order")
        },
        idempotencyKey = { order, _ -> "cancel:${order.id}" },
        approval = approval,
    ) { order, customer, key -> orders.cancel(order.id, customer.id, key) }
}

fun orderToolsContract(): ToolContract = ToolContract(
    module = "order-tools",
    reads = listOf("find_order"),
    writes = listOf("cancel_order"),
    guarantees = listOf("An order of another customer is never shown or cancelled."),
    notGuaranteed = listOf("That a cancelled order is refunded."),
)
```

`card(tools)` prints the contract as plain text. For each tool it adds what follows from how the tool is registered:

- whether a call is a stored step
- what a resume does with it
- what happens in the block of a [read step](../durable-steps.md#read-steps)
- what the run record shows

For a write whose approval has an `onlyWhen`, the card says that a rule decides which calls need a person, whether the
rule counts the turn's earlier calls, and where the approver reads its reason. If a contract disagrees with the tools,
for example because it lists a write under `reads`, `card` throws and names the fix. One test therefore keeps the
contract true:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/tools/OrderToolsTest.kt#order-tools-card -->
```kotlin
import kotlin.test.assertContains

@Test
fun `the order tools keep their contract`() {
    val tools = ToolsBuilder<Customer>().apply { orderTools(orders) }.build()
    val card = orderToolsContract().card(tools)
    assertContains(card, "cancel_order: write")
}
```

A limit on calls belongs to the agent, not to the library. To show the limits, give `card` the agent's manifest too.
Each tool then shows every `toolCallLimitMiddleware` that counts its calls, and a tool with an approval says whether an
approver may change its arguments:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/tools/OrderToolsTest.kt#order-tools-limit -->
```kotlin
import dev.ryvn.kait.core.toolCallLimitMiddleware
import dev.ryvn.kait.manifest

@Test
fun `the card of an agent's order tools names their limit`() {
    val agent = createAgent<Customer> {
        model = FakeModel.scripted("unused")
        middleware { use(toolCallLimitMiddleware("cancel_order", 3)) }
        tools { orderTools(orders) }
    }
    val tools = ToolsBuilder<Customer>().apply { orderTools(orders) }.build()
    val card = orderToolsContract().card(tools, agent.manifest())
    assertContains(card, "Call limit: 3 of this tool in one turn (toolCalls:cancel_order#1)")
}
```

The library states the guarantees: Kait prints them and does not check them. `sqlToolsContract()` and
`searchToolsContract(index)` are the contracts of the [SQL](sql-tools.md) and [retrieval](retrieval.md) tools.

## Error codes and the agent manifest

Every `KaitException` carries a stable diagnostic `code`: `KAIT-E1xx` for the runtime, `KAIT-E2xx` for configuration and
registration, and `KAIT-E3xx` for the provider. The [error reference](../errors.md) has every one. `KaitException` is
sealed but gains subclasses in minor releases, so a `when` over it needs an `else` branch.

`agent.manifestJson()` returns a versioned, machine-readable agent manifest (experimental, opt-in). Coding agents and
tooling can use it to inspect what an agent may do without reading its code. The manifest is schema version 2. It has the
middleware, the provider kind, the limits with what each counts over, and the tools. For each tool it has the presence of
`writes` and `allow`, whether a person approves it, and the restriction names.

## Many tools (experimental)

Every model call carries the description and the schema of every tool. When an agent has dozens of them, put the ones most
runs do not need behind a search: `middleware { use(toolSearchMiddleware { addAll(imported) }) }`. The model finds them
when it needs them, and their checks stay as they are. See [Many tools](tool-search.md).

## MCP tools (experimental)

`kait-mcp` builds on the official MCP Kotlin SDK; Kait does not reimplement the protocol. Add
`implementation("io.github.ryvn-dev:kait-mcp:$kaitVersion")`, at the version of your other Kait modules. It is not part of
`kait`, it is on Maven Central from 0.3.0-alpha.1, and it needs a
[Kotlin 2.3 compiler or newer](../compatibility.md#kait-mcp-needs-kotlin-23).

You import tools from a connected MCP client. External metadata is not authorization, so a tool counts as read-only only when your code lists it
in `readOnly`. Every other imported tool is a write tool gated by your `allow` check, denying by default:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/mcp/McpImport.kt#mcp-import -->
```kotlin
import dev.ryvn.kait.Agent
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.mcp.mcpTools
import io.modelcontextprotocol.kotlin.sdk.client.Client

@OptIn(ExperimentalKaitApi::class)
suspend fun bookingAgent(client: Client, model: ChatModel): Agent<Unit> {
    val imported = mcpTools<Unit>(
        client,
        expose = setOf("search_hotels", "create_booking"),
        readOnly = setOf("search_hotels"),
    ) { name, arguments, _ -> ToolDecision.Deny("confirm first: $name") }
    return createAgent {
        this.model = model
        tools { addAll(imported) }
    }
}
```

An imported write sends its Kait idempotency key in the `_meta` of the `tools/call` request, under
`dev.ryvn.kait/idempotencyKey`. The key is `sha256:` and the hex SHA-256 of the tool's operation id, so the run id never
reaches the server. The field is a Kait convention and not part of MCP, so the server deduplicates a repeated write only
if it reads that key. A tool exported with `kaitTools` does. Read calls send no key.

By default the key is new for every call the model makes, and so in every turn. A server that reads it recognises only a
replay of the same run. When a write ends with an unknown outcome and the user asks for it again in the next turn, the server
gets a new key and can make the write a second time. To send the same key when the same thing is asked for again, give the
write a key function by its name: `idempotencyKeys = mapOf("create_booking" to { arguments, guest -> ... })` of `mcpTools` or
`pinnedMcpTools`. The server then gets the hash of that key, and a turn of `start` does not send the write while an earlier
request under that key is unsettled (`McpRepeatAfterUnknownTest`). A name that is no imported write is refused at setup
(KAIT-E211). `invoke` and `stream` send it again, under the same key.
[When a write can run twice](../production.md#when-a-write-can-run-twice) names two more guards. An imported tool takes
neither: for those, write a tool of your own that calls the server inside a `recordedWrite`.

If the server is a Kait server too and the write may have taken effect there, its error result says so in `_meta`
(`dev.ryvn.kait/outcome` = `unknown`). The write then ends as an unknown outcome (KAIT-E123) here as well, with the key
that was sent as `intentId`. Any other error result of a write counts as failed. For that, Kait relies on what the
server says (see [Limitations](../limitations.md#tools-and-concurrency)). MCP itself does not say that an error means that
nothing happened. When a server can answer with an error after the write took effect, such as on a timeout of its own, pass
the names of those writes: `mcpTools(client, unknownOnError = setOf("create_booking"))`. An error result of such a write
leaves its outcome unknown, with the server's words in the exception and the log. A name that is no imported write is
refused at setup (KAIT-E211).

To [settle such a write](../durable-steps.md#reconciling-a-started-step), ask the server by the key it got. A stored turn
and `openWrites` name the operation id, such as `run-7:0:0`: the server got `sha256:` and the hex SHA-256 of it. With
`idempotencyKeys` they name your key instead, and the server got the hash of that.

The model reads a result's text blocks, or its structured content when there is no text. Kait does not forward images,
audio or resources. For each kind it leaves out, the text ends with a line such as `[image/png content not shown]` or
`[resource content not shown]`, so the model never takes a result it cannot see for an empty one. Structured content
stands in for text only when no block was left out: beside a left-out block and no text it is left out too, with the
line `[structured content not shown]`, because a server may repeat the block in it, base64 included. A server whose
structured content should reach the model beside an image sends it as a text block as well.

One case of a write ends as failed (KAIT-E104) and not as an unknown outcome: the MCP client has no transport at the
moment Kait is about to call the server, as after the stdio connection closed. Kait then makes no call, and the model
reads that the tool was not called and nothing was sent. Calling the tool again is a new call with a new key, and nothing
was sent under the first one, so there is nothing to reconcile. A read in that state fails with
`MCP error -32000: "Not connected"`, words Kait sets with the SDK's code for a closed connection. Every other lost write
stays unknown, also one the transport refused: over streamable HTTP the client keeps its transport after the server is
gone, so a write that meets `-32603` with "Connection refused" ends as an unknown outcome (KAIT-E123).

Kait does not reconnect an MCP client and does not renew a session the server has ended: the client and its connection
are yours. A write whose call fails because the session is gone ends as an unknown outcome (KAIT-E123), like any other
lost write.

`mcpTools` and `pinnedMcpTools` list the server's tools when you call them. If the client has no transport then, or a
`tools/list` request ends with an MCP error (a server that is gone, over HTTP), the import throws a `ToolException`
(KAIT-E104) that says the tools could not be listed and why, with the MCP error quoted and the SDK's exception as its
cause, and nothing is imported. Connect the client first, and import again after a reconnect: tools imported before
keep the client they were given.

To export tools, call `server.kaitTools(context) { readTool(...); writeTool(...) }`. It registers the same gated tools on
an MCP `Server`, and a denied write returns an MCP error result without executing. What the client reads when a tool
fails depends on the failure:

- If the tool throws a `ToolException`, the answer is its message.
- For any other failure, the answer says only that the tool failed, with the code if the failure is a Kait exception.
  For a write, unless the failure is a configuration error, it says that no result was recorded and that the write may
  have taken effect.

An exported write declared with `WriteRepeat.NewWrite` gets the key the request carries under
`dev.ryvn.kait/idempotencyKey`, as `<tool name>:<key>`, when that key has the form an imported write sends: `sha256:` and
64 lowercase hex digits. With no such key it gets a new one on every MCP call.

The caller chooses the key it sends. Kait does not check it, and all clients of a server share one key space, so a client
that sends another's key names the other's write. Where that matters, or when clients that send no key may retry, declare
an `idempotencyKey` function. It always wins over a received key.

Clients see `readOnlyHint` true for a read tool and false for a write. An MCP server cannot wait for a person, so a tool
declared with `requireApproval` is refused when the server is set up (KAIT-E135), and none of the block's tools is
exported. So is a tool with [a limit over every run](../production.md#a-limit-over-every-run) (KAIT-E248): a call that
arrives here has no step to count it in.

Of a tool that [returns a `ToolContent`](#return-more-than-text), a client is sent this:

| Part of a `ToolContent` | What an MCP client gets |
|---|---|
| `text` | the first text block, whole: the agent's limit of 80,000 characters on a tool output is not applied to an export |
| `next` | the sentence an agent ends the text with, `[There is more. To read on, call ...]`, and the call as data in the result's `_meta` under `dev.ryvn.kait/next` |
| `parts` | each text part as a text block of its own, in order; any other part is not sent and is named in one line of the text |
| `artifacts` | nothing: they are for your own code, and no field of an MCP result is kept from the client's model |

Files do not cross an export in 0.3. A file part is named in that line, as in
`[Not sent over MCP: file chart.png, image/png, 3008 bytes]`, and its bytes stay in your file store.

A tool imported with `mcpTools` from a server that exports this way gets the next call back as `ToolContent.next` when
it names the same tool, so the tool pages as it does where it is defined. A next call that names another tool is not
taken, and the server's text stays as it came.

Transport setup, OAuth, and tenant scoping stay with your application and the SDK.

### How long an imported call may take

A call waits 60 seconds for the server's answer. To set another limit, pass `callTimeout`, from 1 millisecond to 24
hours, to `mcpTools` or `pinnedMcpTools`. A read that runs over fails, and a write that runs over ends as an unknown
outcome (KAIT-E123), because the server may still carry it out. The agent's `toolCallTimeout` applies too, and its
`timeout` bounds the whole run: it is 120 seconds unless you raise it.

Over HTTP the client has a limit of its own. Ktor's CIO engine ends a request after 15 seconds, and a longer call with
it, whatever `callTimeout` says. Build the client with `kaitMcpTimeouts` and the longest `callTimeout` you use:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/tools/SlowMcpTools.kt#slow-mcp-tools -->
```kotlin
import dev.ryvn.kait.Tool
import dev.ryvn.kait.mcp.kaitMcpTimeouts
import io.ktor.client.HttpClient
import io.ktor.client.plugins.sse.SSE
import io.modelcontextprotocol.kotlin.sdk.client.mcpStreamableHttp
import kotlin.time.Duration.Companion.minutes

@OptIn(ExperimentalKaitApi::class)
suspend fun reportTools(url: String): List<Tool> {
    val http = HttpClient {
        install(SSE)
        kaitMcpTimeouts(longest = 5.minutes)
    }
    return mcpTools<Unit>(http.mcpStreamableHttp(url), readOnly = setOf("build_report"), callTimeout = 5.minutes)
}
```

It sets the client's request and socket timeouts to 15 seconds over `longest`. So `callTimeout` is what ends a call, and
a request to a server that hangs still ends. This is tested on the CIO engine. If the HTTP client ends a call first all
the same, the error says so and names `kaitMcpTimeouts`.

At any of Kait's limits the call ends at once, even when the server no longer answers, and the server is sent
`notifications/cancelled`. A server that dies in the middle of a call is not always noticed at once over HTTP: in a
trial on one machine, a server built on the Python MCP SDK and killed mid-call was noticed only when the SDK's 60
seconds ran out, where over stdio the call ended within a second.

### Let a person approve an imported write

`approval` returns, for each imported tool, how a person approves its calls, or null for a tool that needs no one:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/tools/ApprovedMcpTools.kt#approved-mcp-tools -->
```kotlin
import dev.ryvn.kait.Tool
import kotlin.time.Duration.Companion.minutes

@OptIn(ExperimentalKaitApi::class)
suspend fun approvedBookingTools(client: Client): List<Tool> = mcpTools<Staff>(
    client,
    readOnly = setOf("search_hotels"),
    approval = { toolName ->
        if (toolName != "create_booking") null else requireApproval(
            principal = { _, staff -> staff.user },
            tenant = { _, _ -> "acme" },
            domainVersion = { arguments, _ -> "hotel@${arguments["hotelId"]}" },
            approvers = { _, decidedBy -> decidedBy.startsWith("manager-") },
            expiresIn = 30.minutes,
        )
    },
) { name, _, _ -> if (name == "create_booking") ToolDecision.Allow else ToolDecision.Deny("not offered: $name") }
```

The functions of `requireApproval` read the call's arguments as a `JsonObject`, and that object is what the approver
sees. `allow` still decides first. Give the agent an `executionStore` and run its turns with `start` and `resume`, as for
[any tool a person approves](approval.md). An approval for a tool in `readOnly` is refused at import with `KAIT-E211`.
`externalTool` takes the same `approval` for a tool you register from a JSON schema yourself.

### Pin the descriptions you reviewed

A tool's description goes to the model, and the server can change it at any time. `pinnedMcpTools` imports only the tools
you name in `pins`, and only while the server describes each one with the text you reviewed:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/tools/PinnedMcpTools.kt#pinned-mcp-tools -->
```kotlin
import dev.ryvn.kait.mcp.pinnedMcpTools

@OptIn(ExperimentalKaitApi::class)
suspend fun reviewedBookingTools(client: Client): List<Tool> = pinnedMcpTools<Unit>(
    client,
    pins = mapOf(
        // "Search hotels by city and dates."
        "search_hotels" to "sha256:7b8c6e897d2080170a5659627bf8005077d9d2c127cd31c7fe5935a2452c1ed6",
        // "Book a room for the given guest and dates."
        "create_booking" to "sha256:4c674e23fdd7205faf405ca46dbcef23595ec20031d812b6f98ec69ab44869da",
    ),
    readOnly = setOf("search_hotels"),
) { name, _, _ -> ToolDecision.Deny("confirm first: $name") }
```

To make a pin:

1. Read the description the server sends. `client.listTools()` returns it. A tool without one shows the model its title,
   or else its name.
2. Decide that you accept it.
3. Put `sha256:` before the digits this command prints:

```sh
description='Search hotels by city and dates.'
printf %s "$description" | sha256sum   # macOS: shasum -a 256
```

Use `printf %s`, not `echo`. The text is compared byte for byte as UTF-8, so a line ending at the end is another
description, and so is a changed space or letter case. If one pinned tool is missing, listed twice or described
differently, the call throws KAIT-E229 and imports nothing. The message does not contain the new digest, so that a new
pin starts with reading the new text.

What a pin does not cover:

- the tool's input schema, including the descriptions inside it, which the model reads too
- what the server does when the tool is called, and what it returns
- a change the server makes after the import: tools already imported keep the description you reviewed, and the next
  `pinnedMcpTools` call checks again

A pin is not an approval either. A pinned tool outside `readOnly` is still a write tool gated by `allow`, denying by
default.
